package ru.ratnext.mobile.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import ru.ratnext.mobile.proto.CursorImage
import ru.ratnext.mobile.proto.CursorState
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Прозрачный слой поверх видео: рисует курсор удалённой машины и превращает
 * касания в события протокола (нормализованные координаты 0..65535).
 *
 * Режим [Mode.TOUCH] — касание в точке: тап — левый щелчок, удержание — правый,
 * два пальца — колесо (а когда картинка увеличена — панорама), три пальца — колесо.
 *
 * Масштаб: щипок двумя пальцами — 1..4× вокруг пальцев (как у Chrome Remote Desktop
 * и RDP-клиента Microsoft), кнопка «1×/2×» — вписать/удвоить. Видеослой повторяет
 * трансформацию через [onViewTransform].
 *
 * Режим [Mode.TOUCHPAD] — палец работает как тачпад: движение пальца сдвигает
 * курсор относительно (с [sensitivity]), тап — левый щелчок там, где курсор,
 * удержание — правый, двойной тап с удержанием — перетаскивание, два пальца — колесо.
 * На телефоне удалённый экран 1920×1080 сжат до ~2200 px по ширине, и попасть
 * пальцем в мелкую цель «в точку» трудно — тачпад точнее.
 *
 * Слой же принимает текст экранной клавиатуры ([TextListener]).
 */
@SuppressLint("ViewConstructor")
class SessionOverlay(context: Context) : View(context) {

    interface Listener {
        fun onMove(nx: Int, ny: Int)
        fun onButton(btn: Int, down: Boolean, nx: Int, ny: Int)
        fun onWheel(dy: Int, nx: Int, ny: Int)
    }

    /** Куда уходят символы и служебные клавиши от IME. */
    interface TextListener {
        /** Возвращает true, если текст обработан. */
        fun onCommitText(text: String): Boolean

        fun onBackspace(count: Int)

        /** Клавиша от IME (Enter, Backspace, стрелки). false — не обработана. */
        fun onImeKeyEvent(event: KeyEvent): Boolean
    }

    enum class Mode { TOUCH, TOUCHPAD }

    var listener: Listener? = null
    var textListener: TextListener? = null

    var mode: Mode = Mode.TOUCH
        set(value) {
            field = value
            resetGesture()
            invalidate()
        }

    /** Во сколько раз путь курсора в тачпад-режиме длиннее пути пальца. */
    var sensitivity = 1.3f

    var videoWidth = 0
        set(value) {
            field = value
            invalidate()
        }

    var videoHeight = 0
        set(value) {
            field = value
            invalidate()
        }

    /** Ширина кадра на стороне агента — масштаб картинки курсора. */
    var captureWidth = 0

    // ------------------------------------------------------ масштаб и панорама

    /** 1 — вписать в экран; больше — увеличение (щипок или кнопка «1×/2×»). */
    var zoom = 1f
        private set

    /** Применить трансформацию к видеослою: MainActivity масштабирует SurfaceView теми же числами. */
    var onViewTransform: ((zoom: Float, panX: Float, panY: Float) -> Unit)? = null

    /** Что закрыто сверху шторкой кнопок — чтобы курсор при авто-панораме не уходил под неё. */
    var topInsetPx = 0f

    private var panX = 0f
    private var panY = 0f
    /** Куда едет панорама при авто-следовании за курсором и едет ли она сейчас. */
    private var panTargetX = 0f
    private var panTargetY = 0f
    private var panAnimating = false

    private val clickHandler = Handler(Looper.getMainLooper())
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val arrowFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val arrowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = Color.BLACK
    }

    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    /** Допуск для «второй тап — тот же»: ~30 dp, как системный double-tap slop. */
    private val doubleTapSlopPx = 30f * resources.displayMetrics.density
    private val doubleTapTimeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong()

    private var cursor: CursorState? = null
    private var cursorImage: CursorImage? = null
    private var cursorBitmap: Bitmap? = null
    private var imageVersion = -1L
    private var longPressRunnable: Runnable? = null
    private var longPressFired = false
    private var scrolling = false
    private var lastScrollY = 0f
    private var downX = 0
    private var downY = 0
    private var lastNormX = 0
    private var lastNormY = 0

    // Состояние тачпад-режима: курсор «предсказываем» локально, пока палец на экране.
    private var tracking = false
    private var localX = 0
    private var localY = 0
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var moved = false
    private var dragging = false
    private var lastTapUpMs = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    // Жест двумя и более пальцами: щипок (масштаб), панорама (когда увеличено) или колесо.
    private var multi = false
    private var gesture = 0 // G_NONE / G_ZOOM / G_MOVE / G_DONE
    private var panning = false // G_MOVE: true — панорама, false — колесо
    private var startSpan = 0f
    private var startMidX = 0f
    private var startMidY = 0f
    private var zoomAtStart = 1f
    private var lastPanX = 0f
    private var lastPanY = 0f

    init {
        isClickable = true
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun updateCursor(state: CursorState, image: CursorImage?, version: Long) {
        cursor = state
        cursorImage = image
        if (version != imageVersion || image == null) {
            imageVersion = version
            cursorBitmap = image?.let { buildBitmap(it) }
        }
        // Пока палец ведёт курсор, реальные координаты агента приходят с задержкой и
        // «дёргали» бы картинку назад; подтягиваемся к агенту, когда палец отпущен.
        if (!(mode == Mode.TOUCHPAD && tracking)) {
            localX = state.x
            localY = state.y
        }
        followCursor()
        invalidate()
    }

    /**
     * Плавное доведение панорамы до цели: без него при авто-следовании за курсором
     * картинка прыгала на десятки пикселей за каждый шаг курсора.
     */
    private val panTicker = object : Runnable {
        override fun run() {
            val dx = panTargetX - panX
            val dy = panTargetY - panY
            if (abs(dx) < PAN_EPSILON && abs(dy) < PAN_EPSILON) {
                panX = panTargetX
                panY = panTargetY
                panAnimating = false
                applyTransform()
                return
            }
            panX += dx * PAN_SMOOTHING
            panY += dy * PAN_SMOOTHING
            applyTransform()
            postOnAnimation(this)
        }
    }

    private fun cancelPanAnimation() {
        panAnimating = false
        removeCallbacks(panTicker)
    }

    private fun buildBitmap(image: CursorImage): Bitmap? = runCatching {
        Bitmap.createBitmap(image.w, image.h, Bitmap.Config.ARGB_8888).also { bitmap ->
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(image.rgba))
        }
    }.getOrNull()

    /** Вписанный в экран прямоугольник видео (масштаб 1, по центру) — так же раскладывается SurfaceView. */
    fun fitRect(): RectF? {
        if (videoWidth <= 0 || videoHeight <= 0) return null
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return null
        val scale = minOf(viewWidth / videoWidth, viewHeight / videoHeight)
        val w = videoWidth * scale
        val h = videoHeight * scale
        val left = (viewWidth - w) / 2f
        val top = (viewHeight - h) / 2f
        return RectF(left, top, left + w, top + h)
    }

    /** Где на экране сейчас лежит видео: вписанный прямоугольник × [zoom] + панорама. */
    fun videoRect(): RectF? {
        val fit = fitRect() ?: return null
        val w = fit.width() * zoom
        val h = fit.height() * zoom
        val left = fit.left + panX
        val top = fit.top + panY
        return RectF(left, top, left + w, top + h)
    }

    /** Вписать в экран: сброс масштаба и панорамы. */
    fun resetZoom() {
        cancelPanAnimation()
        zoom = 1f
        panX = 0f
        panY = 0f
        applyTransform()
    }

    /**
     * Увеличить до [target] (1..[MAX_ZOOM]) так, чтобы точка под (fx, fy) осталась на месте;
     * без фокуса — вокруг центра экрана.
     */
    fun zoomTo(target: Float, fx: Float = width / 2f, fy: Float = height / 2f) {
        cancelPanAnimation()
        val fit = fitRect() ?: return
        val rect = videoRect() ?: return
        val relX = (fx - rect.left) / rect.width()
        val relY = (fy - rect.top) / rect.height()
        zoom = target.coerceIn(1f, MAX_ZOOM)
        panX = fx - relX * fit.width() * zoom - fit.left
        panY = fy - relY * fit.height() * zoom - fit.top
        applyTransform()
    }

    private fun applyTransform() {
        fitRect()?.let { fit ->
            panX = clampPan(panX, fit.width() * zoom, width.toFloat(), fit.left)
            panY = clampPan(panY, fit.height() * zoom, height.toFloat(), fit.top)
        }
        onViewTransform?.invoke(zoom, panX, panY)
        invalidate()
    }

    /** Панорама не должна открывать пустоту за краями: сдвиг — только пока картинка закрывает экран. */
    private fun clampPan(t: Float, content: Float, view: Float, fitStart: Float): Float {
        val min = view - content - fitStart
        val max = -fitStart
        return if (min <= max) t.coerceIn(min, max) else (view - content) / 2f - fitStart
    }

    /** Тачпад + увеличение: картинка следует за курсором, чтобы он не ушёл за край. */
    private fun followCursor() {
        if (zoom <= 1f || mode != Mode.TOUCHPAD) return
        val rect = videoRect() ?: return
        val px = rect.left + localX / 65535f * rect.width()
        val py = rect.top + localY / 65535f * rect.height()
        val marginX = width * 0.2f
        val top = topInsetPx + height * 0.1f
        val bottom = height * 0.9f
        var dx = 0f
        var dy = 0f
        if (px < marginX) dx = marginX - px else if (px > width - marginX) dx = width - marginX - px
        if (py < top) dy = top - py else if (py > bottom) dy = bottom - py
        if (dx != 0f || dy != 0f) {
            // Считаем от текущей ЦЕЛИ, а не от текущего сдвига: пока анимация идёт,
            // иначе коррекции складывались бы и картинка проскакивала мимо курсора.
            val baseX = if (panAnimating) panTargetX else panX
            val baseY = if (panAnimating) panTargetY else panY
            animatePanTo(baseX + dx, baseY + dy)
        }
    }

    private fun animatePanTo(targetX: Float, targetY: Float) {
        val fit = fitRect() ?: return
        panTargetX = clampPan(targetX, fit.width() * zoom, width.toFloat(), fit.left)
        panTargetY = clampPan(targetY, fit.height() * zoom, height.toFloat(), fit.top)
        if (!panAnimating) {
            panAnimating = true
            postOnAnimation(panTicker)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = videoRect() ?: return
        val state = cursor ?: return
        if (!state.visible) return
        val cx = if (mode == Mode.TOUCHPAD && tracking) localX else state.x
        val cy = if (mode == Mode.TOUCHPAD && tracking) localY else state.y
        val px = rect.left + cx / 65535f * rect.width()
        val py = rect.top + cy / 65535f * rect.height()
        val bitmap = cursorBitmap
        if (bitmap != null && !bitmap.isRecycled) {
            val scale = if (captureWidth > 0) (rect.width() / captureWidth).coerceIn(0.2f, 8f) else 1f
            val hotX = cursorImage?.hotX ?: 0
            val hotY = cursorImage?.hotY ?: 0
            val dst = RectF(
                px - hotX * scale,
                py - hotY * scale,
                px + (bitmap.width - hotX) * scale,
                py + (bitmap.height - hotY) * scale,
            )
            canvas.drawBitmap(bitmap, null, dst, cursorPaint)
        } else {
            drawArrow(canvas, px, py)
        }
    }

    private fun drawArrow(canvas: Canvas, x: Float, y: Float) {
        val path = Path()
        path.moveTo(x, y)
        path.lineTo(x, y + 18f)
        path.lineTo(x + 4.5f, y + 13.5f)
        path.lineTo(x + 8f, y + 21f)
        path.lineTo(x + 11f, y + 19.5f)
        path.lineTo(x + 7.5f, y + 12f)
        path.lineTo(x + 13f, y + 12f)
        path.close()
        canvas.drawPath(path, arrowFill)
        canvas.drawPath(path, arrowStroke)
    }

    // ------------------------------------------------------------------ касания

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (videoRect() == null) return false
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            beginMulti(event)
            return true
        }
        if (multi) {
            if (action == MotionEvent.ACTION_DOWN) {
                multi = false // предыдущий жест оборвался без ACTION_UP — начинаем заново
            } else {
                handleMulti(event)
                return true
            }
        }
        return if (mode == Mode.TOUCH) touchEvent(event) else touchpadEvent(event)
    }

    // ------------------------------------------------------ жесты двумя пальцами
    //
    // Разделить «щипок» и «сдвиг двумя пальцами» заранее нельзя — любой жест начинается
    // с двух пальцев на экране. Поэтому жест копится, а классифицируется ([classify])
    // по первому заметному движению: сильнее меняется расстояние между пальцами —
    // масштаб; сильнее сдвигается midpoint — панорама (если увеличено) или колесо.

    /** Второй палец: одиночный жест (щелчок, удержание, перетаскивание) отменяем. */
    private fun beginMulti(event: MotionEvent) {
        cancelLongPressTimer()
        longPressFired = true
        scrolling = false
        panning = false
        tracking = false
        if (dragging) releaseDrag()
        multi = true
        gesture = G_NONE
        startSpan = spanOf(event)
        startMidX = midX(event)
        startMidY = midY(event)
        zoomAtStart = zoom
    }

    private fun handleMulti(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount < 2 || gesture == G_DONE || startSpan <= 0f) return
                if (gesture == G_NONE) gesture = classify(event)
                when (gesture) {
                    G_ZOOM -> zoomTo(zoomAtStart * spanOf(event) / startSpan, midX(event), midY(event))
                    G_MOVE -> if (panning) panBy(event) else scrollBy(event) { wheelAt(it) }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // Из трёх и более пальцев остаётся меньше — жест доводить не пытаемся.
                // При двух пальцах оставшийся палец просто ждёт ACTION_UP (MOVE игнорируется).
                if (event.pointerCount > 2) gesture = G_DONE
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                multi = false
                gesture = G_NONE
                panning = false
                resetGesture()
                invalidate()
            }
        }
    }

    /** Щипок или сдвиг? Смотрим, что изменилось сильнее с момента второго касания. */
    private fun classify(event: MotionEvent): Int {
        val moved = hypot(midX(event) - startMidX, midY(event) - startMidY)
        val spanDev = if (startSpan > 0f) abs(spanOf(event) / startSpan - 1f) else 0f
        val threePlus = event.pointerCount >= 3
        val result = when {
            threePlus -> G_MOVE
            spanDev >= 0.04f && spanDev * 250f > moved -> G_ZOOM
            moved >= touchSlopPx * 2f -> G_MOVE
            else -> G_NONE
        }
        if (result == G_MOVE) {
            // Колесо — по умолчанию; панорама — только в режиме тача, когда картинка увеличена.
            panning = !threePlus && mode == Mode.TOUCH && zoom > 1.01f
            lastScrollY = midY(event)
            lastPanX = midX(event)
            lastPanY = midY(event)
        }
        return result
    }

    private fun panBy(event: MotionEvent) {
        cancelPanAnimation()
        val x = midX(event)
        val y = midY(event)
        panX += x - lastPanX
        panY += y - lastPanY
        lastPanX = x
        lastPanY = y
        applyTransform()
    }

    /** Где крутить колесо: в тачпад-режиме — у курсора, в режиме тача — между пальцами. */
    private fun wheelAt(event: MotionEvent): IntArray =
        if (mode == Mode.TOUCHPAD) intArrayOf(localX, localY)
        else normAt(midX(event), midY(event)) ?: intArrayOf(lastNormX, lastNormY)

    private fun spanOf(event: MotionEvent): Float =
        if (event.pointerCount >= 2) hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1)) else 0f

    private fun midX(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getX(i)
        return sum / event.pointerCount
    }

    private fun midY(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getY(i)
        return sum / event.pointerCount
    }

    override fun performClick(): Boolean = super.performClick()

    /** Режим «касание в точке». Многопальцевые жесты перехватывает [onTouchEvent]. */
    private fun touchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressFired = false
                scrolling = false
                val norm = normAt(event.x, event.y) ?: return false
                downX = norm[0]
                downY = norm[1]
                lastNormX = norm[0]
                lastNormY = norm[1]
                scheduleLongPress()
                listener?.onMove(norm[0], norm[1])
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val norm = normAt(event.x, event.y) ?: return true
                if (norm[0] != lastNormX || norm[1] != lastNormY) {
                    lastNormX = norm[0]
                    lastNormY = norm[1]
                    listener?.onMove(norm[0], norm[1])
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                cancelLongPressTimer()
                if (!longPressFired && !scrolling) {
                    val norm = normAt(event.x, event.y) ?: intArrayOf(lastNormX, lastNormY)
                    listener?.onButton(BUTTON_LEFT, true, norm[0], norm[1])
                    listener?.onButton(BUTTON_LEFT, false, norm[0], norm[1])
                    performClick()
                }
                scrolling = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTimer()
                scrolling = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Режим «палец — тачпад»: курсор двигается относительно, щелчок — где курсор. */
    private fun touchpadEvent(event: MotionEvent): Boolean {
        val rect = videoRect() ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressFired = false
                scrolling = false
                moved = false
                tracking = true
                // Стартуем от реального курсора агента, а не от пальца.
                cursor?.let { localX = it.x; localY = it.y }
                downTouchX = event.x
                downTouchY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                val isDoubleTap = event.eventTime - lastTapUpMs <= doubleTapTimeoutMs &&
                    hypot(event.x - lastTapX, event.y - lastTapY) <= doubleTapSlopPx
                if (isDoubleTap) {
                    // Второй тап с удержанием — перетаскивание: левая кнопка зажата до отпускания.
                    dragging = true
                    listener?.onButton(BUTTON_LEFT, true, localX, localY)
                } else {
                    scheduleLongPress()
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y
                if (!moved && hypot(event.x - downTouchX, event.y - downTouchY) > touchSlopPx) {
                    moved = true
                    cancelLongPressTimer()
                }
                if (dx != 0f || dy != 0f) {
                    localX = (localX + dx / rect.width() * 65535f * sensitivity).toInt().coerceIn(0, 65535)
                    localY = (localY + dy / rect.height() * 65535f * sensitivity).toInt().coerceIn(0, 65535)
                    listener?.onMove(localX, localY)
                    followCursor()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                cancelLongPressTimer()
                tracking = false
                if (dragging) {
                    releaseDrag()
                } else if (!longPressFired && !scrolling && !moved) {
                    listener?.onButton(BUTTON_LEFT, true, localX, localY)
                    listener?.onButton(BUTTON_LEFT, false, localX, localY)
                    lastTapUpMs = event.eventTime
                    lastTapX = event.x
                    lastTapY = event.y
                    performClick()
                }
                scrolling = false
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTimer()
                if (dragging) releaseDrag()
                tracking = false
                scrolling = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun releaseDrag() {
        dragging = false
        listener?.onButton(BUTTON_LEFT, false, localX, localY)
    }

    /** Два пальца вертикально — колесо; шаг — [SCROLL_STEP_PX] px. */
    private inline fun scrollBy(event: MotionEvent, position: (MotionEvent) -> IntArray) {
        val y = midY(event)
        val delta = lastScrollY - y
        if (abs(delta) >= SCROLL_STEP_PX) {
            val steps = (delta / SCROLL_STEP_PX).toInt()
            lastScrollY -= steps * SCROLL_STEP_PX
            val norm = position(event)
            listener?.onWheel(steps * WHEEL_UNIT, norm[0], norm[1])
        }
    }

    private fun resetGesture() {
        cancelLongPressTimer()
        scrolling = false
        tracking = false
        dragging = false
        longPressFired = false
        multi = false
        gesture = G_NONE
        panning = false
    }

    private fun scheduleLongPress() {
        val runnable = Runnable {
            if (!isAttachedToWindow) return@Runnable
            longPressFired = true
            val (x, y) = if (mode == Mode.TOUCHPAD) localX to localY else downX to downY
            listener?.onButton(BUTTON_RIGHT, true, x, y)
            listener?.onButton(BUTTON_RIGHT, false, x, y)
        }
        longPressRunnable = runnable
        clickHandler.postDelayed(runnable, LONG_PRESS_MS)
    }

    private fun cancelLongPressTimer() {
        longPressRunnable?.let { clickHandler.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun normAt(x: Float, y: Float): IntArray? {
        val rect = videoRect() ?: return null
        if (x < rect.left || x > rect.right || y < rect.top || y > rect.bottom) return null
        val nx = ((x - rect.left) / rect.width() * 65535f).toInt().coerceIn(0, 65535)
        val ny = ((y - rect.top) / rect.height() * 65535f).toInt().coerceIn(0, 65535)
        return intArrayOf(nx, ny)
    }

    // ------------------------------------------------------- экранная клавиатура

    override fun onCheckIsTextEditor(): Boolean = true

    /**
     * Подключение IME: Gboard присылает готовый текст через [commitText]
     * (так проходит и кириллица), служебные клавиши — через [sendKeyEvent].
     * Без `IME_FLAG_NO_FULLSCREEN` клавиатура в ландшафте открывалась на весь экран.
     */
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_ENTER_ACTION
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val value = text?.toString() ?: return false
                return textListener?.onCommitText(value) ?: false
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val sink = textListener ?: return false
                if (beforeLength > 0) sink.onBackspace(beforeLength)
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                val sink = textListener ?: return false
                return sink.onImeKeyEvent(event) || super.sendKeyEvent(event)
            }
        }
    }

    override fun onDetachedFromWindow() {
        cancelPanAnimation()
        cancelLongPressTimer()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val BUTTON_LEFT = 0
        const val BUTTON_RIGHT = 1
        const val LONG_PRESS_MS = 500L
        const val SCROLL_STEP_PX = 40f
        const val WHEEL_UNIT = 120
        const val MAX_ZOOM = 4f
        /** Доля оставшегося расстояния за кадр — около 100 мс до цели при 60 Гц. */
        const val PAN_SMOOTHING = 0.35f
        const val PAN_EPSILON = 0.5f
        const val G_NONE = 0
        const val G_ZOOM = 1
        const val G_MOVE = 2
        const val G_DONE = 3
    }
}
