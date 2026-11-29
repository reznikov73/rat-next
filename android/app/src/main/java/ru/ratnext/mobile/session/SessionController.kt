package ru.ratnext.mobile.session

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import ru.ratnext.mobile.net.RelayClient
import ru.ratnext.mobile.proto.Channel
import ru.ratnext.mobile.proto.CursorImage
import ru.ratnext.mobile.proto.CursorState
import ru.ratnext.mobile.proto.Envelope
import ru.ratnext.mobile.proto.EnvelopeCodec
import ru.ratnext.mobile.proto.InputCodec
import ru.ratnext.mobile.proto.InputEvent
import ru.ratnext.mobile.proto.Meta
import ru.ratnext.mobile.proto.MetaCodec
import ru.ratnext.mobile.proto.Monitor
import ru.ratnext.mobile.proto.MuxEncoder
import ru.ratnext.mobile.proto.MuxFrame
import ru.ratnext.mobile.proto.SessionInfo
import ru.ratnext.mobile.video.H264Decoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Состояние одной сессии: relay → mux → (video | control | cursor) и обратно ввод.
 *
 * Повторяет поведение вьюера на Rust (`crates/session/viewer.rs`): отвечает
 * на Hello пингом, шлёт пачки ввода с коалессингом движений, рисует курсор
 * отдельным каналом.
 */
class SessionController(private val listener: Listener) {

    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onReconnecting(attempt: Int, delayMs: Long)
        fun onVideoSize(videoWidth: Int, videoHeight: Int, captureWidth: Int)
        fun onCursor(state: CursorState, image: CursorImage?, imageVersion: Long)
        fun onMonitors(list: List<Monitor>)
        fun onClip(text: String)
        fun onStats(fps: Float, kbps: Float, rttMs: Float)
        fun onError(text: String)
    }

    var monitors: List<Monitor> = emptyList()
        private set

    /** Канал «Файлы»: тот же mux, только канал [Channel.FILES]. */
    val files = FilesClient { payload -> sendChannel(Channel.FILES, payload) }

    private val main = Handler(Looper.getMainLooper())

    /**
     * Очередь видео на несколько кадров: кодеки мобильника не всегда успевают
     * за 30 fps, а один слот (AtomicReference) терял все кадры, пришедшие
     * за время декодирования — отсюда битые блоки на резкой смене картинки.
     */
    private val videoQueue = ArrayBlockingQueue<MuxFrame>(VIDEO_QUEUE_DEPTH)

    /**
     * После потерянного кадра ссылки декодера недействительны: показывать
     * P-кадры бессмысленно (блоки), ждём ближайший IDR.
     */
    @Volatile
    private var awaitKeyframe = false
    private var gateAt = 0L
    /**
     * Пока идёт пауза после неудачного ожидания IDR, новый гейт не ставим:
     * иначе на слабом декодере картинка замирает каждые 0.7 с.
     */
    private var gateCooldownUntil = 0L
    private var videoDrops = 0L
    private var skippedAfterDrop = 0L

    private var host = ""
    private var port = 0
    private var deviceId = ""
    private var supervisorThread: HandlerThread? = null
    private var supervisor: Handler? = null
    private var attempt = 0
    private var lastRenderedRaw = 0L
    private var renderedTotal = 0L
    private var renderedReported = 0L

    private val pendingInput = ArrayList<InputEvent>()
    private val pendingLock = Any()
    private val pendingPings = HashMap<Long, Long>()
    private val decoderLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var sessionInfo: SessionInfo? = null

    private var decoder: H264Decoder? = null
    private var client: RelayClient? = null
    private var cursorImage: CursorImage? = null
    private var cursorImageVersion = 0L
    private var inputThread: HandlerThread? = null
    private var inputHandler: Handler? = null
    private var decodeThread: Thread? = null
    private var pingId = 1L
    private var rttMs = 0f
    private var bytesWindow = 0L
    private var framesWindow = 0
    private var feeds = 0

    fun connect(host: String, port: Int, deviceId: String) {
        disconnect()
        this.host = host
        this.port = port
        this.deviceId = deviceId
        running = true
        attempt = 0
        resetSessionState()
        startLoops()
        openRelay()
    }

    private fun resetSessionState() {
        sessionInfo = null
        monitors = emptyList()
        cursorImage = null
        cursorImageVersion = 0
        rttMs = 0f
        bytesWindow = 0
        framesWindow = 0
        videoQueue.clear()
        awaitKeyframe = false
        gateCooldownUntil = 0
        videoDrops = 0
        skippedAfterDrop = 0
        renderedTotal = 0
        lastRenderedRaw = 0
        renderedReported = 0
        synchronized(pendingLock) { pendingInput.clear() }
        synchronized(pendingPings) { pendingPings.clear() }
    }

    private fun openRelay() {
        val relay = RelayClient(host, port, deviceId, relayEvents)
        client = relay
        relay.start()
    }

    fun disconnect() {
        running = false
        supervisor?.removeCallbacksAndMessages(null)
        files.cancelAll()
        client?.close()
        client = null
        stopLoops()
    }

    fun attachSurface(surface: Surface) {
        val previous = decoder
        val created = H264Decoder(
            surface,
            onSize = { w, h -> post { listener.onVideoSize(w, h, sessionInfo?.outW ?: w) } },
            onError = { message -> post { listener.onError(message) } },
        )
        sessionInfo?.let { created.setSizeHint(it.outW, it.outH) }
        synchronized(decoderLock) { decoder = created }
        previous?.release()
        Log.i(TAG, "Surface привязан к декодеру")
    }

    fun detachSurface() {
        val previous = synchronized(decoderLock) {
            val old = decoder
            decoder = null
            old
        }
        previous?.release()
    }

    // ------------------------------------------------------------- ввод

    fun sendMove(nx: Int, ny: Int) = queueInput(InputEvent.Move(nx, ny))

    fun sendButton(btn: Int, down: Boolean, nx: Int, ny: Int) =
        queueInput(InputEvent.Button(btn, down, nx, ny))

    fun sendWheel(dy: Int, nx: Int, ny: Int) = queueInput(InputEvent.Wheel(0, dy, nx, ny))

    fun sendKey(vk: Int, down: Boolean) = queueInput(InputEvent.Key(vk, down))

    fun sendCtrlAltDel() {
        val keys = intArrayOf(0x11, 0x12, 0x2E)
        keys.forEach { queueInput(InputEvent.Key(it, true)) }
        keys.reversed().forEach { queueInput(InputEvent.Key(it, false)) }
    }

    fun sendCtrlV() {
        queueInput(InputEvent.Key(0x11, true))
        queueInput(InputEvent.Key(0x56, true))
        queueInput(InputEvent.Key(0x56, false))
        queueInput(InputEvent.Key(0x11, false))
    }

    /** Текст в буфер обмена удалённой машины + Ctrl+V. Работает и с кириллицей. */
    fun pasteText(text: String) {
        if (text.isEmpty()) return
        val encoder = MuxEncoder()
        encoder.push(Channel.CONTROL, 0, MetaCodec.clipPayload(text))
        client?.send(encoder.take())
        inputHandler?.postDelayed({ sendCtrlV() }, PASTE_DELAY_MS)
    }

    /** Латинские символы и цифры — прямыми VK-событиями (без буфера обмена). */
    fun typeText(text: String) {
        for (ch in text) {
            val mapped = KeyMap.charToVk(ch) ?: continue
            if (mapped.second) queueInput(InputEvent.Key(KeyMap.VK_SHIFT, true))
            queueInput(InputEvent.Key(mapped.first, true))
            queueInput(InputEvent.Key(mapped.first, false))
            if (mapped.second) queueInput(InputEvent.Key(KeyMap.VK_SHIFT, false))
        }
    }

    fun switchMonitor(index: Int) {
        val encoder = MuxEncoder()
        encoder.push(Channel.CONTROL, 0, MetaCodec.switchPayload(index))
        client?.send(encoder.take())
    }

    fun pingNow() = sendPing()

    private fun queueInput(event: InputEvent) {
        synchronized(pendingLock) {
            if (pendingInput.size < 1024) pendingInput.add(event)
        }
    }

    private fun sendChannel(channel: Channel, payload: ByteArray) {
        val encoder = MuxEncoder()
        encoder.push(channel, 0, payload)
        client?.send(encoder.take())
    }

    private fun flushInput() {
        var batch: List<InputEvent> = emptyList()
        synchronized(pendingLock) {
            if (pendingInput.isNotEmpty()) {
                batch = ArrayList(pendingInput)
                pendingInput.clear()
            }
        }
        if (batch.isEmpty()) return
        val events = InputCodec.coalesce(batch)
        val encoder = MuxEncoder()
        encoder.push(Channel.INPUT, 0, InputCodec.pack(events))
        client?.send(encoder.take())
    }

    // ------------------------------------------------------------- приём

    private val relayEvents = object : RelayClient.Events {
        override fun onConnected() {
            attempt = 0
            Log.i(TAG, "relay: подключено")
            post { listener.onConnected() }
        }

        override fun onFrame(frame: MuxFrame) {
            handleFrame(frame)
        }

        override fun onClosed(reason: String) {
            if (!running) return
            // Поток агента после переподключения начинается заново: старые
            // опорные кадры больше не годятся, кодеки надо поднять заново.
            synchronized(decoderLock) { decoder?.reset() }
            videoQueue.clear()
            awaitKeyframe = false
            gateCooldownUntil = 0
            attempt++
            val delay = retryDelay(attempt)
            val wait = if (isTransient(reason)) minOf(delay, OFFLINE_RETRY_MS) else delay
            Log.w(TAG, "обрыв ($reason), переподключение #$attempt через $wait мс")
            post { listener.onReconnecting(attempt, wait) }
            supervisor?.postDelayed({ if (running) openRelay() }, wait)
        }

        override fun onBytesReceived(count: Int) {
            bytesWindow += count
        }
    }

    private fun handleFrame(frame: MuxFrame) {
        when (frame.channel) {
            Channel.CONTROL -> handleControl(frame.payload)
            Channel.VIDEO -> {
                framesWindow++
                if (!videoQueue.offer(frame)) {
                    videoQueue.poll()
                    videoQueue.offer(frame)
                    videoDrops++
                    armGate()
                }
            }
            Channel.CURSOR -> {
                val state = MetaCodec.parseCursor(frame.payload) ?: return
                val image = cursorImage
                val version = cursorImageVersion
                post { listener.onCursor(state, image, version) }
            }
            Channel.FILES -> files.handleFrame(frame.payload)
            else -> Unit
        }
    }

    private fun handleControl(payload: ByteArray) {
        if (MetaCodec.isMeta(payload)) {
            if (payload.size < 2) return
            when (payload[1].toInt() and 0xFF) {
                Meta.SESSION_INFO -> {
                    val info = MetaCodec.parseSessionInfo(payload) ?: return
                    sessionInfo = info
                    synchronized(decoderLock) { decoder?.setSizeHint(info.outW, info.outH) }
                    post { listener.onVideoSize(info.outW, info.outH, info.outW) }
                }
                Meta.MONITORS -> {
                    val list = MetaCodec.parseMonitors(payload) ?: return
                    monitors = list
                    post { listener.onMonitors(list) }
                }
                Meta.CLIP -> {
                    val text = MetaCodec.parseClip(payload) ?: return
                    post { listener.onClip(text) }
                }
                Meta.CURSOR_IMG -> {
                    val image = MetaCodec.parseCursorImage(payload) ?: return
                    cursorImage = image
                    cursorImageVersion++
                }
            }
            return
        }
        val envelope = EnvelopeCodec.decode(payload) ?: return
        when (envelope.kind) {
            Envelope.Kind.HELLO -> sendPing()
            Envelope.Kind.PONG -> {
                val sentAt = synchronized(pendingPings) { pendingPings.remove(envelope.requestId) } ?: return
                rttMs = (SystemClock.elapsedRealtime() - sentAt).toFloat()
            }
            else -> Unit
        }
    }

    private fun sendPing() {
        val id = pingId++
        val now = SystemClock.elapsedRealtime()
        synchronized(pendingPings) {
            if (pendingPings.size > 8) pendingPings.clear()
            pendingPings[id] = now
        }
        val encoder = MuxEncoder()
        encoder.push(Channel.CONTROL, 0, EnvelopeCodec.ping(id))
        client?.send(encoder.take())
    }

    // ------------------------------------------------------------- циклы

    private fun startLoops() {
        supervisorThread?.quitSafely()
        supervisorThread = HandlerThread("rat-supervisor").apply { start() }
        supervisor = Handler(supervisorThread!!.looper)

        decodeThread = Thread({ decodeLoop() }, "rat-decode").apply {
            isDaemon = true
            start()
        }
        val thread = HandlerThread("rat-input").apply { start() }
        inputThread = thread
        val handler = Handler(thread.looper)
        inputHandler = handler

        val inputTick = object : Runnable {
            override fun run() {
                if (!running) return
                flushInput()
                handler.postDelayed(this, INPUT_TICK_MS)
            }
        }
        handler.post(inputTick)

        val statsTick = object : Runnable {
            override fun run() {
                if (!running) return
                // fps — это кадры, реально дошедшие до экрана, а не принятые из сети
                // (раньше счётчик врал на отставания декодера).
                val raw = synchronized(decoderLock) { decoder?.framesRendered ?: 0L }
                if (raw >= lastRenderedRaw) {
                    renderedTotal += raw - lastRenderedRaw
                } else {
                    renderedTotal += raw
                }
                lastRenderedRaw = raw
                val frames = renderedTotal - renderedReported
                renderedReported = renderedTotal
                val bytes = bytesWindow
                bytesWindow = 0
                framesWindow = 0
                val currentRtt = rttMs
                post { listener.onStats(frames.toFloat(), bytes * 8f / 1000f, currentRtt) }
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(statsTick, 1000)

        val pingTick = object : Runnable {
            override fun run() {
                if (!running) return
                sendPing()
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(pingTick, 1000)
    }

    private fun stopLoops() {
        inputThread?.quitSafely()
        inputThread = null
        inputHandler = null
        decodeThread?.interrupt()
        decodeThread = null
        supervisor?.removeCallbacksAndMessages(null)
        supervisorThread?.quitSafely()
        supervisorThread = null
        supervisor = null
        videoQueue.clear()
        synchronized(pendingLock) { pendingInput.clear() }
    }

    /** 1, 2, 3, 5, 8 с, дальше раз в 15 с — вечно, пока сессия не закрыта. */
    private fun retryDelay(attempt: Int): Long = when {
        attempt <= 1 -> 1_000L
        attempt == 2 -> 2_000L
        attempt == 3 -> 3_000L
        attempt == 4 -> 5_000L
        attempt == 5 -> 8_000L
        else -> 15_000L
    }

    /**
     * Агент/relay ещё держат старую сессию или сети нет: ждать 15 с нет смысла,
     * устройство обычно перерегистрируется за считанные секунды.
     */
    private fun isTransient(reason: String): Boolean =
        reason.contains("не в сети") ||
            reason.contains("ENETUNREACH") ||
            reason.contains("Network is unreachable") ||
            reason.contains("failed to connect")

    private fun decodeLoop() {
        while (running) {
            val frame = try {
                videoQueue.poll(VIDEO_POLL_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            } ?: continue
            if (frame.payload.size <= VIDEO_META_LEN) continue
            val payloadLength = frame.payload.size - VIDEO_META_LEN
            // Флаг агента ненадёжен (см. H264Decoder.containsIdr), поэтому
            // опорный кадр определяем по самому потоку.
            val isIdr = frame.isKeyframe ||
                H264Decoder.containsIdr(frame.payload, VIDEO_META_LEN, payloadLength)
            if (awaitKeyframe) {
                val gatedFor = SystemClock.elapsedRealtime() - gateAt
                if (!isIdr && gatedFor < MAX_FREEZE_MS) {
                    skippedAfterDrop++
                    continue
                }
                if (!isIdr) {
                    // Декодер не успевает (эмулятор/слабый SoC): заморозка хуже артефактов.
                    Log.w(TAG, "IDR не пришёл за ${gatedFor} мс — показываем как есть")
                    gateCooldownUntil = SystemClock.elapsedRealtime() + GATE_COOLDOWN_MS
                }
                awaitKeyframe = false
                skippedAfterDrop = 0
            }
            if (feeds == 0) Log.i(TAG, "первый видеокадр: ${frame.payload.size} байт, key=$isIdr")
            feeds++
            val pts = readU64(frame.payload, 8)
            val result = synchronized(decoderLock) {
                decoder?.feed(
                    frame.payload,
                    VIDEO_META_LEN,
                    payloadLength,
                    pts,
                    isIdr,
                ) ?: H264Decoder.FEED_NEED_CSD
            }
            if (result == H264Decoder.FEED_DROPPED) {
                // Кадр не влез в декодер — ссылки потеряны, ждём IDR, иначе блоки.
                videoDrops++
                armGate()
            }
        }
    }

    private fun armGate() {
        val now = SystemClock.elapsedRealtime()
        if (now < gateCooldownUntil) return
        awaitKeyframe = true
        gateAt = now
    }

    private fun readU64(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value
    }

    private fun post(block: () -> Unit) {
        main.post { block() }
    }

    private companion object {
        const val TAG = "RatNext"
        const val INPUT_TICK_MS = 8L
        const val PASTE_DELAY_MS = 40L
        const val VIDEO_META_LEN = 16
        const val VIDEO_QUEUE_DEPTH = 3
        const val VIDEO_POLL_MS = 50L
        /** Сколько максимум ждём IDR, прежде чем показать как есть. */
        const val MAX_FREEZE_MS = 700L
        /** Пауза без новых ожиданий IDR после неудачного ожидания. */
        const val GATE_COOLDOWN_MS = 3000L
        /** Верхняя граница паузы, когда агент/relay ещё не готовы. */
        const val OFFLINE_RETRY_MS = 4_000L
    }
}
