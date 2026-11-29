package ru.ratnext.mobile.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import ru.ratnext.mobile.R
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Foreground-сервис типа `mediaProjection`: держит захват экрана и агентский
 * транспорт, пока пользователь переключается на другие приложения.
 *
 * Порядок вызовов обязателен для targetSdk 34+ (docs/agent-mode-android.md §1):
 * согласие → startForegroundService → startForeground(type) →
 * getMediaProjection → registerCallback → createVirtualDisplay.
 */
class AgentService : Service(), AgentCapture.Listener, AgentServer.Listener {

    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    @Volatile
    private var capture: AgentCapture? = null

    @Volatile
    private var server: AgentServer? = null

    @Volatile
    private var input: AgentInput? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false
    private var captureW = 0
    private var captureH = 0
    private var stateLine = "подготовка"

    private var prevFrames = 0L
    private var prevBytes = 0L
    private var inputTotal = 0L
    private var fpsValue = 0f
    private var kbpsValue = 0f

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val stats = server?.snapshot()
            if (stats != null) {
                fpsValue = (stats.frames - prevFrames).toFloat()
                kbpsValue = (stats.bytes - prevBytes) * 8f / 1000f
                prevFrames = stats.frames
                prevBytes = stats.bytes
                inputTotal = stats.inputEvents
            }
            publish(statusText())
            keepAwake()
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession("трансляция остановлена")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (running) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
                if (resultData == null) {
                    Log.e(TAG, "нет данных согласия в интенте")
                    AgentState.publish("ошибка: нет согласия на захват", false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    startInForeground()
                    startSession(
                        resultCode,
                        resultData,
                        intent.getStringExtra(EXTRA_RELAY),
                        intent.getStringExtra(EXTRA_ID).orEmpty(),
                    )
                } catch (e: Exception) {
                    // После смерти процесса система пере-доставляет START без
                    // живого согласия на захват — это не должно ронять приложение.
                    fail("сервис: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            else -> {
                if (!running) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        if (running) stopSession("сервис уничтожен")
        super.onDestroy()
    }

    // ------------------------------------------------------------- запуск/остановка

    private fun startInForeground() {
        val notification = buildNotification("подготовка")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startSession(resultCode: Int, resultData: Intent, relay: String?, id: String) {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            fail("захват: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        if (mediaProjection == null) {
            fail("захват: согласие не выдано")
            return
        }
        mediaProjection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    // Чип «стоп» в шторке, блокировка экрана или другая трансляция.
                    stopSession("трансляция остановлена системой")
                }
            },
            main,
        )

        val transport = if (relay != null) {
            val parsed = parseAddress(relay)
            if (parsed == null) {
                fail("адрес relay: $relay")
                return
            }
            AgentServer.Transport.Relay(parsed.first, parsed.second, id, "Rat Next Android")
        } else {
            AgentServer.Transport.Direct(DIRECT_PORT)
        }

        projection = mediaProjection
        running = true
        stateLine = "подготовка"
        prevFrames = 0
        prevBytes = 0
        fpsValue = 0f
        kbpsValue = 0f
        main.post { ticker.run() }

        // Кодек и VirtualDisplay поднимаются медленно: на BlueStacks это заняло
        // больше 5 с, а старт с главного потока ещё и морозил UI (система
        // логировала «top resumed state loss timeout»). Поэтому запуск — в фоне.
        Thread({
            val capture = AgentCapture(this, mediaProjection, this)
            this.capture = capture
            if (!capture.start()) {
                main.post { stopSession("не удалось начать захват") }
                return@Thread
            }
            val server = AgentServer(transport, this)
            this.server = server
            // Ввод идёт через службу доступности; без неё события только пишутся в лог.
            val input = AgentInput { captureW to captureH }
            this.input = input
            server.onInput = { events -> input.handle(events) }
            server.start(captureW, captureH)
            Log.i(TAG, "агент запущен: $transport")
        }, "rat-agent-start").start()
    }

    private fun stopSession(reason: String) {
        if (!running) return
        running = false
        main.removeCallbacks(ticker)
        try {
            capture?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "остановка захвата: ${e.message}")
        }
        capture = null
        try {
            server?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "остановка сервера: ${e.message}")
        }
        server = null
        try {
            input?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "остановка ввода: ${e.message}")
        }
        input = null
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null
        releaseWakeLock()
        Log.i(TAG, "агент остановлен: $reason")
        AgentState.publish(reason, false)
        stopForeground(true)
        notificationManager().cancel(NOTIF_ID)
    }

    private fun fail(text: String) {
        Log.e(TAG, text)
        AgentState.publish(text, false)
        stopForeground(true)
        stopSelf()
    }

    // ------------------------------------------------------------- AgentCapture.Listener

    override fun onFrame(data: ByteArray, keyframe: Boolean, tsUs: Long) {
        server?.submitFrame(data, keyframe, tsUs)
    }

    override fun onCaptureSize(width: Int, height: Int) {
        captureW = width
        captureH = height
        server?.updateSize(width, height)
        publish(statusText())
    }

    override fun onCaptureError(text: String) {
        publish("захват: $text")
    }

    // ------------------------------------------------------------- AgentServer.Listener

    override fun onState(text: String) {
        if (!running) return
        stateLine = text
        publish(statusText())
    }

    override fun onViewer(connected: Boolean, reason: String) {
        if (!running) return
        // Поток до подключения зрителя шёл в никуда: просим IDR, чтобы вьюер
        // сразу вошёл в поток, и повторяем — request-sync срабатывает не мгновенно.
        if (connected) {
            main.post { capture?.requestKeyframe() }
            main.postDelayed({ capture?.requestKeyframe() }, 500)
        }
        publish(statusText())
    }

    // ------------------------------------------------------------- статус

    private fun statusText(): String {
        val size = if (captureW > 0) " · ${captureW}×${captureH}" else ""
        val connected = server?.snapshot()?.viewerConnected == true
        // Состояние транспорта уже говорит «ждём зрителя» — не дублируем.
        val viewer = if (!connected && !stateLine.contains("зрител")) " · ждём зрителя" else ""
        val rate = buildString {
            if (fpsValue > 0f || kbpsValue > 0f) {
                append(String.format(Locale.US, " · %.0f fps", fpsValue))
                if (kbpsValue >= 1000f) {
                    append(String.format(Locale.US, " · %.1f Мбит/с", kbpsValue / 1000f))
                } else {
                    append(String.format(Locale.US, " · %.0f кбит/с", kbpsValue))
                }
            }
            if (inputTotal > 0) append(" · ввод: $inputTotal")
        }
        return stateLine + size + viewer + rate
    }

    // ------------------------------------------------------------- экран

    /**
     * Пока трансляция включена, экран не должен гаснуть: при выключенном
     * дисплее композитор не отдаёт кадров вообще (проверено — 0 кадров
     * в сессии), а на Android 15+ блокировка экрана вообще останавливает
     * MediaProjection — и сессия кончается без нового согласия.
     * Поэтому держим экран с момента старта, а не только при зрителе.
     * `SCREEN_BRIGHT_WAKE_LOCK` устарел, но другого способа не гаснуть
     * из фона у приложения без видимого окна нет.
     */
    @Suppress("DEPRECATION")
    private fun keepAwake() {
        if (!running) return
        val manager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = wakeLock ?: manager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "ratnext:agent",
        ).apply {
            setReferenceCounted(false)
            wakeLock = this
        }
        // acquire() с таймаутом продлевает удержание, пока идёт сессия.
        if (!lock.isHeld) Log.i(TAG, "экран удерживается включённым")
        lock.acquire(WAKE_LOCK_MS)
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        try {
            if (lock.isHeld) lock.release()
        } catch (e: Exception) {
            Log.w(TAG, "снятие wake lock: ${e.message}")
        }
    }

    private fun publish(text: String) {
        AgentState.publish(text, running)
        if (running) {
            try {
                notificationManager().notify(NOTIF_ID, buildNotification(text))
            } catch (_: SecurityException) {
                // Нет POST_NOTIFICATIONS — FGS работает, уведомления не видно.
            }
        }
    }

    // ------------------------------------------------------------- уведомление

    private fun notificationManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Rat Next — экран телефона отдаётся")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_agent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action(0, "Остановить", stopIntent))
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Трансляция экрана",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = "Индикатор агент-режима Rat Next" }
        notificationManager().createNotificationChannel(channel)
    }

    private fun parseAddress(value: String): Pair<String, Int>? {
        val index = value.lastIndexOf(':')
        if (index <= 0) return null
        val host = value.substring(0, index).trim()
        val port = value.substring(index + 1).trim().toIntOrNull() ?: return null
        if (host.isEmpty() || port <= 0 || port > 65535) return null
        return host to port
    }

    companion object {
        const val ACTION_START = "ru.ratnext.mobile.agent.START"
        const val ACTION_STOP = "ru.ratnext.mobile.agent.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_RELAY = "relay"
        const val EXTRA_ID = "id"
        private const val TAG = "RatNext"
        private const val CHANNEL_ID = "rat-agent"
        private const val NOTIF_ID = 4242
        const val DIRECT_PORT = 55140
        /** Удержание экрана продлевается каждую секунду — запас на минуту. */
        const val WAKE_LOCK_MS = 60_000L

        fun start(context: Context, resultCode: Int, resultData: Intent, relay: String?, id: String) {
            val intent = Intent(context, AgentService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                if (relay != null) putExtra(EXTRA_RELAY, relay)
                putExtra(EXTRA_ID, id)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, AgentService::class.java).apply { action = ACTION_STOP },
            )
        }
    }
}

/**
 * Состояние агент-режима, видимое из активности: сервис живёт своей жизнью,
 * а панель должна показывать статус и до его запуска, и после остановки.
 */
object AgentState {
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    var text: String = ""
        private set

    @Volatile
    var running: Boolean = false
        private set

    private val observers = CopyOnWriteArrayList<(String, Boolean) -> Unit>()

    fun observe(observer: (String, Boolean) -> Unit) {
        observers.add(observer)
        // Наблюдатель вызывается сразу — только с главного потока (View).
        if (Looper.myLooper() == Looper.getMainLooper()) {
            observer(text, running)
        } else {
            main.post { observer(text, running) }
        }
    }

    fun unobserve(observer: (String, Boolean) -> Unit) {
        observers.remove(observer)
    }

    /** Публикация приходит из потоков сервиса/энкодера — колбэки только в UI-поток. */
    fun publish(text: String, running: Boolean) {
        this.text = text
        this.running = running
        val snapshot = observers.toList()
        main.post {
            for (observer in snapshot) observer(text, running)
        }
    }
}
