package ru.ratnext.mobile.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import ru.ratnext.mobile.proto.InputEvent

/**
 * Ввод с ПК → касания на телефоне.
 *
 * Канал Input даёт поток событий Windows-мыши (нормированные координаты
 * 0..65535, `crates/session/input.rs`). Android не умеет «нажать сейчас»:
 * `dispatchGesture` принимает готовый жест целиком, поэтому события
 * накапливаются — down открывает жест, move достраивает путь, up закрывает
 * и отправляет. Длительность жеста = реальное время удержания, так что
 * долгое нажатие само превращается в long press, а путь — в перетаскивание.
 *
 * Свободных клавиш у `AccessibilityService` нет (§4.3), есть только
 * глобальные действия — им и соответствуют несколько VK.
 */
class AgentInput(private val size: () -> Pair<Int, Int>) {

    private val thread = HandlerThread("rat-agent-input").apply { start() }
    private val handler = Handler(thread.looper)

    private var pressed = false
    private var downAt = 0L
    private var path = Path()

    /** Когда закончится уже отправленный жест — новый поверх отменил бы его. */
    private var busyUntil = 0L

    private var lastWarnAt = 0L

    fun handle(events: List<InputEvent>) {
        val service = RatAccessibilityService.instance
        if (service == null) {
            warnNoService()
            return
        }
        for (event in events) {
            when (event) {
                is InputEvent.Move -> onMove(event)
                is InputEvent.Button -> onButton(service, event)
                is InputEvent.Wheel -> onWheel(service, event)
                is InputEvent.Key -> onKey(service, event)
            }
        }
    }

    /** Без службы доступности события терялись молча — предупреждаем раз в 5 с. */
    private fun warnNoService() {
        val now = SystemClock.uptimeMillis()
        if (now - lastWarnAt < WARN_INTERVAL_MS) return
        lastWarnAt = now
        Log.w(TAG, "ввод отброшен: служба доступности выключена")
    }

    fun shutdown() {
        thread.quitSafely()
    }

    // ------------------------------------------------------------------ мышь

    private fun onMove(event: InputEvent.Move) {
        if (pressed) {
            val (px, py) = toPixels(event.x, event.y)
            path.lineTo(px, py)
        }
    }

    private fun onButton(service: RatAccessibilityService, event: InputEvent.Button) {
        when {
            event.btn == LEFT && event.down -> beginGesture(event)
            event.btn == LEFT && pressed -> endGesture(service)
            // Правой кнопки на телефоне нет — ближайший аналог это long press.
            event.btn == RIGHT && event.down -> {
                val (px, py) = toPixels(event.x, event.y)
                val tap = Path().apply { moveTo(px, py) }
                dispatch(service, tap, LONG_PRESS_MS)
            }
        }
    }

    private fun beginGesture(event: InputEvent.Button) {
        val (px, py) = toPixels(event.x, event.y)
        pressed = true
        downAt = SystemClock.uptimeMillis()
        path = Path().apply { moveTo(px, py) }
    }

    private fun endGesture(service: RatAccessibilityService) {
        pressed = false
        val held = SystemClock.uptimeMillis() - downAt
        dispatch(service, path, held.coerceIn(MIN_GESTURE_MS, MAX_GESTURE_MS))
    }

    private fun onWheel(service: RatAccessibilityService, event: InputEvent.Wheel) {
        if (event.dy == 0) return
        val (px, py) = toPixels(event.x, event.y)
        // Windows: dy>0 — колесо от себя, содержимое идёт вверх (к началу),
        // значит палец должен ехать вниз, к концу списка.
        val shift = (event.dy / WHEEL_UNIT.toFloat()) * WHEEL_STEP_PX
        val end = (py + shift).coerceIn(0f, height().toFloat() - 1f)
        val swipe = Path().apply {
            moveTo(px, py)
            lineTo(px, end)
        }
        dispatch(service, swipe, WHEEL_GESTURE_MS)
    }

    // ------------------------------------------------------------------ клавиши

    private fun onKey(service: RatAccessibilityService, event: InputEvent.Key) {
        if (!event.down) return
        when (event.vk) {
            VK_BACK, VK_ESCAPE -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            VK_LWIN -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            VK_APPS -> service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            else -> Log.d(TAG, "клавиша ${event.vk} без действия на Android")
        }
    }

    // ------------------------------------------------------------------ отправка

    private fun dispatch(service: RatAccessibilityService, path: Path, durationMs: Long) {
        val start = SystemClock.uptimeMillis()
        val delay = (busyUntil - start).coerceAtLeast(0)
        val duration = durationMs.coerceAtLeast(MIN_GESTURE_MS)
        busyUntil = start + delay + duration
        val run = Runnable {
            val stroke = GestureDescription.StrokeDescription(path, 0, duration)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = try {
                service.dispatchGesture(gesture, null, handler)
            } catch (e: Exception) {
                Log.w(TAG, "жест не принят: ${e.message}")
                false
            }
            if (!ok) Log.w(TAG, "dispatchGesture вернул false")
        }
        if (delay > 0) handler.postDelayed(run, delay) else handler.post(run)
    }

    private fun toPixels(nx: Int, ny: Int): Pair<Float, Float> {
        val (width, height) = screenSize()
        val px = nx.coerceIn(0, 65535) / 65535f * width
        val py = ny.coerceIn(0, 65535) / 65535f * height
        return px to py
    }

    /**
     * Координаты жеста — пиксели реального экрана, а не кадра: кадр бывает
     * уменьшен (848×1920 вместо 1240×2772), и тап уезжал бы в чужую точку.
     */
    private fun screenSize(): Pair<Int, Int> {
        val service = RatAccessibilityService.instance ?: return fallback()
        val manager = service.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            ?: return fallback()
        val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return fallback()
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return fallback()
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun fallback(): Pair<Int, Int> = size().let { (w, h) ->
        if (w > 0 && h > 0) w to h else 1080 to 1920
    }

    private fun height(): Int = screenSize().second

    private companion object {
        const val TAG = "RatNext"
        const val LEFT = 0
        const val RIGHT = 1
        const val MIN_GESTURE_MS = 40L
        const val MAX_GESTURE_MS = 60_000L
        const val LONG_PRESS_MS = 600L
        const val WHEEL_GESTURE_MS = 120L
        /** Один «щелчок» колеса Windows — 120 единиц. */
        const val WHEEL_UNIT = 120
        const val WHEEL_STEP_PX = 240f
        const val WARN_INTERVAL_MS = 5_000L
        const val VK_BACK = 0x08
        const val VK_ESCAPE = 0x1B
        const val VK_LWIN = 0x5B
        const val VK_APPS = 0x5D
    }
}
