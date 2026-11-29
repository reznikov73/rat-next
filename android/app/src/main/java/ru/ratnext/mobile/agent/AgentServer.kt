package ru.ratnext.mobile.agent

import android.util.Log
import ru.ratnext.mobile.proto.Channel
import ru.ratnext.mobile.proto.Envelope
import ru.ratnext.mobile.proto.EnvelopeCodec
import ru.ratnext.mobile.proto.InputCodec
import ru.ratnext.mobile.proto.InputEvent
import ru.ratnext.mobile.proto.Meta
import ru.ratnext.mobile.proto.MetaCodec
import ru.ratnext.mobile.proto.Monitor
import ru.ratnext.mobile.proto.MuxDecoder
import ru.ratnext.mobile.proto.MuxEncoder
import ru.ratnext.mobile.proto.MuxFlags
import ru.ratnext.mobile.proto.MuxFrame
import ru.ratnext.mobile.proto.SessionInfo
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Агентская сторона транспорта: регистрация на relay (`REG <id> <name>` →
 * `OK` → побайтово `PAIRED`) либо прямой TCP-листенер, затем mux-сессия.
 *
 * Повторяет `crates/session/link.rs` и `bins/rat/src/main.rs`:
 * после готовности канала одним пакетом уходят Hello, SessionInfo и Monitors,
 * дальше видео идёт каналом Video, на Ping вьюера отвечаем Pong с тем же
 * `request_id`/`nonce`. Своих Ping агент не шлёт.
 */
class AgentServer(
    private val transport: Transport,
    private val listener: Listener,
) {
    interface Listener {
        /** Строка состояния для панели и уведомления. */
        fun onState(text: String)

        fun onViewer(connected: Boolean, reason: String)
    }

    sealed class Transport {
        data class Relay(
            val host: String,
            val port: Int,
            val id: String,
            val name: String,
        ) : Transport()

        data class Direct(val port: Int) : Transport()
    }

    /** Что накопилось с прошлого опроса — для строки статистики. */
    class Stats(
        val frames: Long,
        val bytes: Long,
        val inputEvents: Long,
        val viewerConnected: Boolean,
    )

    @Volatile
    var captureWidth: Int = 0

    @Volatile
    var captureHeight: Int = 0

    @Volatile
    private var running = false

    @Volatile
    private var active: Session? = null

    private var serverSocket: ServerSocket? = null
    private var loopThread: Thread? = null

    private val framesSent = AtomicLong()
    private val bytesSent = AtomicLong()
    private val inputCount = AtomicLong()

    fun start(width: Int, height: Int) {
        if (running) return
        captureWidth = width
        captureHeight = height
        running = true
        loopThread = Thread({ loop() }, "rat-agent").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        active?.close("агент остановлен")
        active = null
        loopThread?.join(1000)
        loopThread = null
    }

    /** Кадр энкодера; при отсутствии зрителя просто выбрасывается. */
    fun submitFrame(data: ByteArray, keyframe: Boolean, tsUs: Long) {
        val session = active ?: return
        if (!session.videoEnabled) return
        session.latestVideo.set(VideoFrame(data, keyframe, tsUs))
    }

    /** Новый размер после поворота: вьюер должен увидеть актуальный SessionInfo. */
    fun updateSize(width: Int, height: Int) {
        captureWidth = width
        captureHeight = height
        active?.queueControl(sessionInfoPayload())
    }

    fun snapshot(): Stats = Stats(
        frames = framesSent.get(),
        bytes = bytesSent.get(),
        inputEvents = inputCount.get(),
        viewerConnected = active != null,
    )

    // ------------------------------------------------------------- транспорт

    private fun loop() {
        while (running) {
            var socket: Socket? = null
            try {
                socket = openTransport()
            } catch (e: Exception) {
                if (running) {
                    listener.onState("сеть: ${e.message ?: e.javaClass.simpleName}")
                    sleepQuietly(RETRY_MS)
                }
                continue
            }
            if (socket == null) continue
            try {
                runSession(socket)
            } catch (e: Exception) {
                Log.w(TAG, "сессия завершилась: ${e.message}")
            } finally {
                closeQuietly(socket)
            }
            if (running) sleepQuietly(SESSION_GAP_MS)
        }
    }

    private fun openTransport(): Socket? =
        when (val t = transport) {
            is Transport.Relay -> openRelay(t)
            is Transport.Direct -> openDirect(t)
        }

    private fun openRelay(t: Transport.Relay): Socket {
        listener.onState("relay: подключение")
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(t.host, t.port), CONNECT_TIMEOUT_MS)
        val input = socket.getInputStream()
        val out = socket.getOutputStream()
        val name = t.name.replace('\n', ' ').replace('\r', ' ')
        out.write("REG ${t.id} $name\n".toByteArray(Charsets.UTF_8))
        out.flush()
        val answer = readLine(input, 256) ?: throw IOException("relay закрыл соединение")
        if (!answer.startsWith("OK")) throw IOException("relay: $answer")
        listener.onState("relay: ждём зрителя, ID ${t.id}")
        // PAIRED приходит только когда вьюер реально подключился, и читать его
        // надо побайтово: буферное чтение съело бы первые байты сессии.
        val paired = readLine(input, 64) ?: throw IOException("relay закрыл соединение")
        if (!paired.startsWith("PAIRED")) throw IOException("relay: $paired")
        return socket
    }

    private fun openDirect(t: Transport.Direct): Socket {
        listener.onState("ждём зрителя на порту ${t.port}")
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(t.port))
        serverSocket = server
        val socket = try {
            server.accept()
        } finally {
            try {
                server.close()
            } catch (_: IOException) {
            }
            serverSocket = null
        }
        socket.tcpNoDelay = true
        socket.keepAlive = true
        Log.i(TAG, "прямое подключение: ${socket.inetAddress?.hostAddress}")
        return socket
    }

    // ------------------------------------------------------------- сессия

    private fun runSession(socket: Socket) {
        val session = Session(socket)
        active = session
        session.sendStartup()
        listener.onState("зритель подключён")
        listener.onViewer(true, "")
        val writer = Thread({ session.writeLoop() }, "rat-agent-tx").apply {
            isDaemon = true
            start()
        }
        session.readLoop(socket.getInputStream())
        session.close("сессия завершена")
        try {
            writer.join(800)
        } catch (_: InterruptedException) {
        }
        if (active === session) active = null
        listener.onViewer(false, session.closeReason)
        listener.onState(session.closeReason.ifEmpty { "зритель отключился" })
    }

    private fun sessionInfoPayload(): ByteArray {
        val w = captureWidth
        val h = captureHeight
        return MetaCodec.sessionInfoPayload(
            SessionInfo(
                outX = 0,
                outY = 0,
                outW = w,
                outH = h,
                virtX = 0,
                virtY = 0,
                virtW = w,
                virtH = h,
                active = 0,
            ),
        )
    }

    private fun monitorsPayload(): ByteArray =
        MetaCodec.monitorsPayload(listOf(Monitor(0, captureWidth, captureHeight)))

    private inner class Session(private val socket: Socket) {
        private val encoder = MuxEncoder()
        private val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        private val control = LinkedBlockingQueue<ByteArray>(CONTROL_QUEUE)
        val latestVideo = AtomicReference<VideoFrame?>()

        /** Последняя точка мыши от зрителя: по ней он рисует удалённый курсор. */
        @Volatile
        private var cursorX = 0

        @Volatile
        private var cursorY = 0

        @Volatile
        private var cursorDirty = false

        /** Уже отправленная позиция (x shl 16 or y), чтобы не спамить одинаковыми пакетами. */
        private var cursorSent = -1

        @Volatile
        var videoEnabled = true

        /**
         * До первого IDR кадры этой сессии бесполезны: вьюер не может начать
         * декодирование с P-кадра и только копит ошибки ffmpeg. Ждём ключевой
         * кадр (он идёт с SPS/PPS, `prepend=true`) и только потом включаем поток.
         */
        private var waitingKeyframe = true

        @Volatile
        var closeReason: String = ""

        @Volatile
        private var closed = false

        private var frameId = 0L

        /**
         * Отсчёт ts_capture_us начинается с первого кадра этой сессии: вьюер
         * считает e2e как «своё время с подключения минус ts», поэтому захват,
         * начатый до подключения зрителя, иначе давал бы фиктивные секунды.
         */
        private var tsOffset = -1L

        fun sendStartup() {
            val hello = EnvelopeCodec.hello(AGENT_VERSION, CAPABILITIES)
            encoder.push(Channel.CONTROL, 0, hello)
            encoder.push(Channel.CONTROL, 0, sessionInfoPayload())
            encoder.push(Channel.CONTROL, 0, monitorsPayload())
            writeRaw(encoder.take())
        }

        fun queueControl(payload: ByteArray) {
            if (closed) return
            if (!control.offer(payload)) {
                control.poll()
                control.offer(payload)
            }
        }

        fun writeLoop() {
            while (!closed) {
                var wrote = false
                val controlPayload = try {
                    control.poll(VIDEO_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                }
                if (controlPayload != null) {
                    encoder.push(Channel.CONTROL, 0, controlPayload)
                    wrote = true
                }
                val frame = latestVideo.getAndSet(null)
                if (frame != null) {
                    pushVideo(frame)
                    wrote = true
                }
                if (cursorDirty) {
                    cursorDirty = false
                    val x = cursorX
                    val y = cursorY
                    val key = (x shl 16) or y
                    if (key != cursorSent) {
                        cursorSent = key
                        encoder.push(Channel.CURSOR, MuxFlags.DROPPABLE, cursorPayload(x, y))
                        wrote = true
                    }
                }
                if (!wrote) continue
                val bytes = encoder.take()
                if (!writeRaw(bytes)) return
                bytesSent.addAndGet(bytes.size.toLong())
            }
        }

        private fun pushVideo(frame: VideoFrame) {
            if (waitingKeyframe && !frame.keyframe) return
            if (frame.keyframe) waitingKeyframe = false
            if (tsOffset < 0 || frame.tsUs < tsOffset) tsOffset = frame.tsUs
            val payload = ByteArray(VIDEO_META_LEN + frame.data.size)
            writeU64(payload, 0, frameId++)
            writeU64(payload, 8, (frame.tsUs - tsOffset).coerceAtLeast(0))
            System.arraycopy(frame.data, 0, payload, VIDEO_META_LEN, frame.data.size)
            val flags = MuxFlags.DROPPABLE or (if (frame.keyframe) MuxFlags.KEYFRAME else 0)
            encoder.push(Channel.VIDEO, flags, payload)
            framesSent.incrementAndGet()
        }

        /** Cursor: `x u16 | y u16 | visible u8 | kind u8`, координаты нормированы 0..65535. */
        private fun cursorPayload(x: Int, y: Int): ByteArray = ByteArray(6).apply {
            this[0] = ((x ushr 8) and 0xFF).toByte()
            this[1] = (x and 0xFF).toByte()
            this[2] = ((y ushr 8) and 0xFF).toByte()
            this[3] = (y and 0xFF).toByte()
            this[4] = 1
            this[5] = 0
        }

        fun noteCursor(nx: Int, ny: Int) {
            cursorX = nx.coerceIn(0, 65535)
            cursorY = ny.coerceIn(0, 65535)
            cursorDirty = true
        }

        private fun writeRaw(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return true
            return try {
                out.write(bytes)
                out.flush()
                true
            } catch (e: IOException) {
                fail("запись: ${e.message ?: "ошибка сокета"}")
                false
            }
        }

        fun readLoop(input: InputStream) {
            val decoder = MuxDecoder()
            val buf = ByteArray(64 * 1024)
            while (!closed && running) {
                val n = try {
                    input.read(buf)
                } catch (e: IOException) {
                    fail("обрыв: ${e.message ?: "сокет закрыт"}")
                    return
                }
                if (n < 0) {
                    fail("зритель закрыл соединение")
                    return
                }
                decoder.feed(buf, 0, n)
                while (!closed) {
                    val frame = try {
                        decoder.poll()
                    } catch (e: Exception) {
                        fail("mux: ${e.message}")
                        return
                    } ?: break
                    handle(frame)
                }
            }
        }

        private fun handle(frame: MuxFrame) {
            when (frame.channel) {
                Channel.CONTROL -> handleControl(frame.payload)
                Channel.INPUT -> handleInput(frame.payload)
                else -> Unit
            }
        }

        private fun handleControl(payload: ByteArray) {
            if (MetaCodec.isMeta(payload)) {
                if (payload.size < 2) return
                when (payload[1].toInt() and 0xFF) {
                    Meta.SWITCH -> Log.i(TAG, "вьюер просит монитор — у телефона он один")
                    Meta.VIDEO_OFF -> {
                        videoEnabled = false
                        waitingKeyframe = true
                        Log.i(TAG, "вьюер выключил видео до конца сессии")
                    }
                    Meta.CLIP -> Unit
                }
                return
            }
            val envelope = EnvelopeCodec.decode(payload) ?: return
            when (envelope.kind) {
                Envelope.Kind.PING -> queueControl(EnvelopeCodec.pong(envelope.requestId, envelope.nonce))
                Envelope.Kind.HELLO -> Log.i(TAG, "зритель прислал Hello")
                else -> Unit
            }
        }

        private fun handleInput(payload: ByteArray) {
            val events = InputCodec.parse(payload) ?: run {
                Log.w(TAG, "пачка ввода отброшена: ${payload.size} байт")
                return
            }
            if (events.isEmpty()) return
            inputCount.addAndGet(events.size.toLong())
            Log.i(TAG, "ввод: ${describe(events)}")
            // Курсор вьюера — по последнему событию с координатами.
            for (event in events.asReversed()) {
                when (event) {
                    is InputEvent.Move -> { noteCursor(event.x, event.y); break }
                    is InputEvent.Button -> { noteCursor(event.x, event.y); break }
                    is InputEvent.Wheel -> { noteCursor(event.x, event.y); break }
                    is InputEvent.Key -> Unit
                }
            }
            onInput?.invoke(events)
        }

        private fun describe(events: List<InputEvent>): String {
            val first = events.first()
            val tail = when (first) {
                is InputEvent.Move -> "Move(${first.x},${first.y})"
                is InputEvent.Button -> "Button(${first.btn},down=${first.down},${first.x},${first.y})"
                is InputEvent.Wheel -> "Wheel(${first.dx},${first.dy},${first.x},${first.y})"
                is InputEvent.Key -> "Key(${first.vk},down=${first.down})"
            }
            return if (events.size > 1) "$tail +${events.size - 1}" else tail
        }

        fun close(reason: String) {
            if (closed) return
            closeReason = reason
            closed = true
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }

        private fun fail(reason: String) {
            if (!closed) closeReason = reason
            close(reason)
        }
    }

    /**
     * Сюда придёт разобранная пачка ввода — волна 2 подключит AccessibilityService.
     * Пока просто точка расширения, чтобы не менять протокол дважды.
     */
    var onInput: ((List<InputEvent>) -> Unit)? = null

    // ------------------------------------------------------------- утилиты

    private fun readLine(input: InputStream, max: Int): String? {
        val out = ByteArrayOutputStream(32)
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            out.write(b)
            if (out.size() > max) throw IOException("слишком длинная строка от relay")
        }
        return String(out.toByteArray(), Charsets.UTF_8).trimEnd('\r')
    }

    private fun writeU64(data: ByteArray, offset: Int, value: Long) {
        var v = value
        for (i in 7 downTo 0) {
            data[offset + i] = (v and 0xFF).toByte()
            v = v ushr 8
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    private class VideoFrame(val data: ByteArray, val keyframe: Boolean, val tsUs: Long)

    private companion object {
        const val TAG = "RatNext"
        const val CONNECT_TIMEOUT_MS = 6000
        const val RETRY_MS = 3000L
        const val SESSION_GAP_MS = 300L
        const val VIDEO_POLL_MS = 5L
        const val VIDEO_META_LEN = 16
        const val CONTROL_QUEUE = 32
        const val AGENT_VERSION = "rat-agent-android-0.2.0"
        val CAPABILITIES = listOf("video.h264", "mux.v1", "monitors.v0")
    }
}
