package ru.ratnext.mobile.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.pm.ActivityInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import ru.ratnext.mobile.BuildConfig
import ru.ratnext.mobile.agent.AgentService
import ru.ratnext.mobile.agent.AgentState
import ru.ratnext.mobile.proto.CursorImage
import ru.ratnext.mobile.proto.CursorState
import ru.ratnext.mobile.proto.Monitor
import ru.ratnext.mobile.session.KeyMap
import ru.ratnext.mobile.session.SessionController
import ru.ratnext.mobile.update.UpdateController
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Единственный экран клиента: подключение по ID через relay и сессия
 * «видео + ввод + курсор».
 */
class MainActivity : Activity(), SessionController.Listener, SessionOverlay.Listener,
    SessionOverlay.TextListener, SurfaceHolder.Callback {

    private lateinit var prefs: SharedPreferences
    private lateinit var controller: SessionController

    private lateinit var root: FrameLayout
    private lateinit var connectPanel: LinearLayout
    private lateinit var sessionRoot: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var overlay: SessionOverlay
    private lateinit var filesPanel: FilesPanel
    private lateinit var statsView: TextView
    private lateinit var stateView: TextView
    private lateinit var statusView: TextView
    private lateinit var updateRow: TextView
    private lateinit var relayEdit: EditText
    private lateinit var idEdit: EditText
    private lateinit var chipsRow: LinearLayout
    private lateinit var modeButton: TextView
    private lateinit var zoomButton: TextView
    private lateinit var agentPanel: AgentPanel

    /** Параметры агент-режима, подтверждённые до системного диалога согласия. */
    private var pendingAgentRelay: String? = null
    private var pendingAgentId: String = ""

    private var sessionActive = false
    private var pendingFilesPath: String? = null
    private var pendingUpload: String? = null

    // Последние цифры статистики: строку статуса перерисовываем и при смене масштаба.
    private var lastFps = 0f
    private var lastKbps = 0f
    private var lastRttMs = 0f
    /** Текст состояния без масштаба — масштаб дописывается суффиксом в [renderState]. */
    private var stateText = "в сети"

    // Backspace от Gboard приходит пачками в одном батче — удалённое поле с автосохранением
    // такие нажатия теряет. Разносим их по времени.
    private val paceHandler = Handler(Looper.getMainLooper())
    private var pendingBackspaces = 0
    private var backspacePacing = false
    private var lastBackspaceAt = 0L
    private val backspaceTick = object : Runnable {
        override fun run() {
            if (pendingBackspaces <= 0) {
                backspacePacing = false
                return
            }
            // Очередь опустела — следующее нажатие от Gboard пришло бы сразу
            // за предыдущим; держим минимальный интервал явно.
            val wait = lastBackspaceAt + BACKSPACE_INTERVAL_MS - SystemClock.uptimeMillis()
            if (wait > 0) {
                paceHandler.postDelayed(this, wait)
                return
            }
            pendingBackspaces--
            lastBackspaceAt = SystemClock.uptimeMillis()
            controller.sendKey(VK_BACK, true)
            controller.sendKey(VK_BACK, false)
            Log.v(TAG, "BACK @$lastBackspaceAt")
            if (pendingBackspaces > 0) {
                paceHandler.postDelayed(this, BACKSPACE_INTERVAL_MS)
            } else {
                backspacePacing = false
            }
        }
    }
    /** Что подключаем — чтобы после успеха записать в чипсы. */
    private var pendingRelay: String? = null
    private var pendingDeviceId: String? = null

    private val agentObserver = { text: String, running: Boolean ->
        if (::agentPanel.isInitialized && agentPanel.visibility == View.VISIBLE) {
            agentPanel.setState(text, running)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Оверлей — текстовый редактор, и при получении фокуса система сама
        // поднимала Gboard на старте сессии. Клавиатуру открываем только по «⌨».
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        prefs = getSharedPreferences("rat-next", MODE_PRIVATE)
        controller = SessionController(this)

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        connectPanel = buildConnectPanel()
        sessionRoot = buildSessionUi()
        sessionRoot.visibility = View.GONE

        // В ландшафте телефона панель выше экрана — без прокрутки терялись статус и подсказка.
        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(
                    connectPanel,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            sessionRoot,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        agentPanel = AgentPanel(this).apply {
            visibility = View.GONE
            onRequestStart = { relay, id -> startAgentSharing(relay, id) }
            onRequestStop = { AgentService.stop(this@MainActivity) }
            onClose = { visibility = View.GONE }
        }
        root.addView(
            agentPanel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)
        applyScreenshotPolicy()
        setSessionImmersive(false)

        relayEdit.setText(prefs.getString("relay", DEFAULT_RELAY))
        idEdit.setText(prefs.getString("device_id", ""))
        statusView.text = ""

        // Автоподключение для тестов и будущих deep-link: am start ... --es device_id 123456
        val extraRelay = intent?.getStringExtra("relay")
        val extraId = intent?.getStringExtra("device_id")
        pendingFilesPath = intent?.getStringExtra("files_path")
        pendingUpload = intent?.getStringExtra("upload_path")
        if (!extraRelay.isNullOrEmpty()) relayEdit.setText(extraRelay)
        if (!extraId.isNullOrEmpty()) {
            idEdit.setText(extraId)
            root.post { connectToDevice() }
        }
        // Тесты/автоматизация: am start ... --ez agent true
        if (intent?.getBooleanExtra("agent", false) == true) {
            root.post { openAgentPanel() }
        }

        // Обновления проверяем в фоне, не чаще раза в сутки и без диалогов,
        // если обновления нет или сеть недоступна.
        UpdateController.autoCheck(this)
    }

    private fun refreshUpdateRow() {
        if (!::updateRow.isInitialized) return
        updateRow.text = "Обновление ${BuildConfig.VERSION_NAME} · ${UpdateController.statusLine(this)}"
    }

    override fun onDestroy() {
        paceHandler.removeCallbacks(backspaceTick)
        pendingBackspaces = 0
        controller.disconnect()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        AgentState.observe(agentObserver)
        // Служба доступности включается в системных настройках — статус мог
        // измениться, пока активность была в фоне.
        if (::agentPanel.isInitialized && agentPanel.visibility == View.VISIBLE) {
            agentPanel.refreshAccessibility()
        }
        // Пока активность была в фоне, установка могла завершиться — обновляем строку.
        refreshUpdateRow()
    }

    override fun onPause() {
        AgentState.unobserve(agentObserver)
        super.onPause()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_AGENT_CAPTURE) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            if (resultCode == RESULT_OK && data != null) {
                AgentService.start(this, resultCode, data, pendingAgentRelay, pendingAgentId)
                // Своё окно система исключает из трансляции (зритель видел бы
                // чёрный экран), поэтому уходим в фон — тогда виден рабочий стол.
                root.postDelayed({ moveTaskToBack(true) }, AUTO_BACKGROUND_MS)
            } else {
                agentPanel.setState("разрешение на захват не выдано", false)
            }
            return
        }
        if (::filesPanel.isInitialized) {
            filesPanel.onActivityResult(requestCode, resultCode, data)
        }
    }

    // ------------------------------------------------------------- экран подключения

    private fun buildConnectPanel(): LinearLayout {
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        // По верху, а не по центру: иначе заголовок уезжает на треть экрана
        // и сверху остаётся пустая полоса.
        panel.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        panel.setPadding(dp(28), dp(48), dp(28), dp(24))
        panel.setBackgroundColor(Color.parseColor("#0E1114"))

        val title = TextView(this).apply {
            text = "Rat Next"
            setTextColor(Color.WHITE)
            textSize = 32f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        panel.addView(title, linearParams())

        val subtitle = TextView(this).apply {
            text = "Клиент оператора · Android"
            setTextColor(Color.parseColor("#9AA5B1"))
            textSize = 14f
            gravity = Gravity.CENTER
        }
        panel.addView(subtitle, linearParams(top = dp(4)))

        panel.addView(fieldLabel("RELAY"), linearParams(width = contentWidth(), top = dp(28)))
        relayEdit = EditText(this).apply {
            hint = DEFAULT_RELAY
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7785"))
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 17f
            setSingleLine()
        }
        panel.addView(relayEdit, linearParams(width = contentWidth(), top = dp(2)))

        panel.addView(fieldLabel("ID УСТРОЙСТВА"), linearParams(width = contentWidth(), top = dp(14)))
        idEdit = EditText(this).apply {
            hint = "6 цифр"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7785"))
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 17f
            filters = arrayOf(InputFilter.LengthFilter(6))
            setSingleLine()
        }
        panel.addView(idEdit, linearParams(width = contentWidth(), top = dp(2)))

        // Чипсы недавних подключений: тап — подключиться, долгий тап — убрать из списка.
        chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        panel.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(chipsRow)
            },
            linearParams(width = contentWidth(), top = dp(12)),
        )
        renderChips()

        val connect = actionButton("Подключиться", primary = true) { connectToDevice() }
        panel.addView(connect, linearParams(width = contentWidth(), top = dp(20), height = dp(52)))

        val share = actionButton("Отдать экран этого телефона", primary = false) { openAgentPanel() }
        panel.addView(share, linearParams(width = contentWidth(), top = dp(10), height = dp(52)))

        statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#C7D0D9"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        panel.addView(statusView, linearParams(top = dp(14)))

        // Подсказка по управлению нужна один раз, а не семь строк по центру.
        val hint = TextView(this).apply {
            text = "Тап — щелчок, удержание — правый, два пальца — прокрутка.\n" +
                "Щипок — масштаб 1–4×, при увеличении два пальца — панорама."
            setTextColor(Color.parseColor("#5F6B78"))
            textSize = 12f
            gravity = Gravity.START
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        panel.addView(hint, linearParams(width = contentWidth(), top = dp(18)))

        val version = TextView(this).apply {
            text = if (BuildConfig.ALLOW_SCREENSHOTS) {
                "${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_TYPE} · снимки экрана разрешены"
            } else {
                "${BuildConfig.VERSION_NAME} · ${BuildConfig.BUILD_TYPE}"
            }
            setTextColor(Color.parseColor("#3F4852"))
            textSize = 11f
            gravity = Gravity.START
        }
        panel.addView(version, linearParams(width = contentWidth(), top = dp(6)))

        // Обновление: одна строка со статусом последней проверки/установки.
        // Сама проверка, загрузка и установка живут в UpdateController.
        updateRow = TextView(this).apply {
            setTextColor(Color.parseColor("#2E6BFF"))
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(10), 0, dp(2))
            isClickable = true
            isFocusable = true
            setOnClickListener { UpdateController.check(this@MainActivity) }
        }
        refreshUpdateRow()
        panel.addView(updateRow, linearParams(width = contentWidth(), top = 0))

        return panel
    }

    private fun fieldLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#7A8694"))
        textSize = 11f
        letterSpacing = 0.08f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** Кнопка без Material-тинта: акцентная — заливка, второстепенная — контур. */
    private fun actionButton(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setTextColor(if (primary) Color.WHITE else Color.parseColor("#C7D0D9"))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                if (primary) {
                    setColor(Color.parseColor("#2E6BFF"))
                } else {
                    setColor(Color.parseColor("#141A20"))
                    setStroke(dp(1), Color.parseColor("#3A4A5C"))
                }
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------------------------ чипсы подключений

    /** История: `relay\u0001id` через `\n`, свежие сверху, не больше [HISTORY_MAX]. */
    private fun loadHistory(): List<Pair<String, String>> =
        prefs.getString("history", "").orEmpty().split('\n')
            .filter { it.contains('\u0001') }
            .map { val parts = it.split('\u0001'); parts[0] to parts[1] }

    private fun saveHistory(items: List<Pair<String, String>>) {
        prefs.edit()
            .putString("history", items.take(HISTORY_MAX).joinToString("\n") { "${it.first}\u0001${it.second}" })
            .apply()
        renderChips()
    }

    private fun rememberConnection(relay: String, deviceId: String) {
        val items = loadHistory().filterNot { it.first == relay && it.second == deviceId }.toMutableList()
        items.add(0, relay to deviceId)
        saveHistory(items)
    }

    private fun renderChips() {
        if (!::chipsRow.isInitialized) return
        chipsRow.removeAllViews()
        for ((relay, deviceId) in loadHistory()) {
            val label = if (relay == DEFAULT_RELAY) deviceId else "$deviceId · ${relay.substringBefore(':')}"
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Color.parseColor("#1F2A36"))
                    setStroke(dp(1), Color.parseColor("#3A4A5C"))
                }
                setOnClickListener {
                    relayEdit.setText(relay)
                    idEdit.setText(deviceId)
                    connectToDevice()
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage("Убрать $label из списка?")
                        .setPositiveButton("Убрать") { _, _ ->
                            saveHistory(loadHistory().filterNot { it.first == relay && it.second == deviceId })
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                    true
                }
            }
            chipsRow.addView(
                chip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(8) },
            )
        }
    }

    // ------------------------------------------------------------- экран сессии

    private fun buildSessionUi(): FrameLayout {
        val frame = FrameLayout(this)
        frame.setBackgroundColor(Color.BLACK)

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        frame.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )

        overlay = SessionOverlay(this)
        overlay.listener = this
        overlay.textListener = this
        overlay.mode = if (prefs.getString("pointer_mode", "touch") == "pad") {
            SessionOverlay.Mode.TOUCHPAD
        } else {
            SessionOverlay.Mode.TOUCH
        }
        overlay.sensitivity = prefs.getFloat("pointer_sens", 1.3f)
        overlay.onViewTransform = ::applyVideoTransform
        frame.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(0xB30E1114.toInt())
        bar.setPadding(dp(6), dp(4), dp(6), dp(4))
        // Чтобы при авто-панораме в тачпад-режиме курсор не уходил под шторку.
        bar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> overlay.topInsetPx = v.height.toFloat() }

        // «✕» закреплена, остальные кнопки — в прокручиваемой ленте: на телефоне
        // в ландшафте десять кнопок в строку не влезали и обрезались вместе с
        // индикаторами (видно на shot_zoom4.png: «ТАЧ» вместо «ТАЧПАД»).
        bar.addView(smallButton("✕") { disconnect() })
        val buttonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(buttonsRow)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        buttonsRow.addView(smallButton("⌨") { toggleKeyboard() })
        modeButton = smallButton("") { togglePointerMode() }
        modeButton.setOnLongClickListener { showSensitivityDialog(); true }
        updateModeButton()
        buttonsRow.addView(modeButton)
        zoomButton = smallButton("1×") { if (overlay.zoom > 1.01f) overlay.zoomTo(1f) else overlay.zoomTo(2f) }
        zoomButton.setOnLongClickListener { cycleZoomPreset(); true }
        buttonsRow.addView(zoomButton)
        buttonsRow.addView(smallButton("Текст") { showTextDialog() })
        buttonsRow.addView(smallButton("Ctrl+Alt+Del") { controller.sendCtrlAltDel() })
        buttonsRow.addView(smallButton("Монитор") { showMonitors() })
        buttonsRow.addView(smallButton("Вставка") { pasteClipboard() })
        buttonsRow.addView(smallButton("Файлы") { toggleFiles() })

        // Состояние и цифры закреплены справа и не уезжают при прокрутке кнопок:
        // текущий масштаб виден в статусе, даже если кнопка «1×/2×» прокручена.
        val status = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(8), 0, dp(2), 0)
        }
        stateView = TextView(this).apply {
            setTextColor(Color.parseColor("#7FE08A"))
            textSize = 11f
            text = "в сети"
            isSingleLine = true
            gravity = Gravity.END
            ellipsize = TextUtils.TruncateAt.END
        }
        status.addView(
            stateView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        statsView = TextView(this).apply {
            setTextColor(Color.parseColor("#C7D0D9"))
            textSize = 11f
            isSingleLine = true
            gravity = Gravity.END
            ellipsize = TextUtils.TruncateAt.END
        }
        status.addView(
            statsView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        bar.addView(
            status,
            // Ширина задана числом: при WRAP_CONTENT LinearLayout выбирал её по
            // короткой строке «в сети» и вторая строка обрезалась в «25 fp...».
            LinearLayout.LayoutParams(dp(STATUS_WIDTH_DP), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        frame.addView(
            bar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        filesPanel = FilesPanel(this, controller.files)
        filesPanel.visibility = View.GONE
        filesPanel.onClose = { filesPanel.visibility = View.GONE }
        frame.addView(
            filesPanel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        return frame
    }

    private fun toggleFiles() {
        if (filesPanel.visibility == View.VISIBLE) {
            filesPanel.visibility = View.GONE
        } else {
            filesPanel.open()
        }
    }

    // ------------------------------------------------------------------ мышь и клавиатура

    private fun updateModeButton() {
        if (!::modeButton.isInitialized) return
        modeButton.text = if (overlay.mode == SessionOverlay.Mode.TOUCHPAD) {
            String.format(Locale.US, "Тачпад %.1f", overlay.sensitivity)
        } else {
            "Тач"
        }
    }

    /**
     * Видеослой повторяет трансформацию оверлея: SurfaceView разложен по вписанному
     * прямоугольнику, pivot (0,0) + scale + translation дают ровно [SessionOverlay.videoRect].
     */
    private fun applyVideoTransform(zoom: Float, panX: Float, panY: Float) {
        if (::surfaceView.isInitialized) {
            surfaceView.pivotX = 0f
            surfaceView.pivotY = 0f
            surfaceView.scaleX = zoom
            surfaceView.scaleY = zoom
            surfaceView.translationX = panX
            surfaceView.translationY = panY
        }
        if (::zoomButton.isInitialized) zoomButton.text = zoomLabel(zoom)
        renderState()
    }

    private fun zoomLabel(zoom: Float): String = when {
        abs(zoom - 1f) < 0.05f -> "1×"
        abs(zoom - round(zoom)) < 0.05f -> "${round(zoom).toInt()}×"
        else -> String.format(Locale.US, "%.1f×", zoom)
    }

    /** Долгий тап по «1×/2×» — шаги 1,5× → 2× → 3× → 4× → 1×. */
    private fun cycleZoomPreset() {
        val steps = floatArrayOf(1.5f, 2f, 3f, 4f)
        val next = steps.firstOrNull { it > overlay.zoom + 0.01f } ?: 1f
        overlay.zoomTo(next)
    }

    private fun togglePointerMode() {
        overlay.mode = if (overlay.mode == SessionOverlay.Mode.TOUCHPAD) {
            SessionOverlay.Mode.TOUCH
        } else {
            SessionOverlay.Mode.TOUCHPAD
        }
        prefs.edit().putString("pointer_mode", if (overlay.mode == SessionOverlay.Mode.TOUCHPAD) "pad" else "touch").apply()
        updateModeButton()
        toast(
            if (overlay.mode == SessionOverlay.Mode.TOUCHPAD) {
                "Тачпад: палец двигает курсор, тап — щелчок, двойной тап с удержанием — перетаскивание"
            } else {
                "Тач: касание — щелчок в этой точке"
            },
        )
    }

    /** Долгий тап по «Тачпад» — ползунок чувствительности 0,5…3,0 (prefs `pointer_sens`). */
    private fun showSensitivityDialog() {
        val saved = overlay.sensitivity
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val label = TextView(this).apply {
            text = String.format(Locale.US, "×%.1f", saved)
            textSize = 17f
            setTextColor(Color.WHITE)
        }
        container.addView(label)
        val seek = SeekBar(this).apply {
            max = SENS_MAX_STEP
            progress = sensToStep(saved)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val value = stepToSens(progress)
                    // Действует сразу: можно щупать, не закрывая диалог.
                    // `overlay` здесь — свойство View, поэтому получатель указан явно.
                    this@MainActivity.overlay.sensitivity = value
                    label.text = String.format(Locale.US, "×%.1f", value)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) = Unit

                override fun onStopTrackingTouch(bar: SeekBar?) = Unit
            })
        }
        container.addView(
            seek,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )
        val hint = TextView(this).apply {
            text = "0.5 — точнее и медленнее, 3.0 — быстрее."
            textSize = 12f
            setTextColor(Color.parseColor("#9AA5B1"))
        }
        container.addView(
            hint,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )
        AlertDialog.Builder(this)
            .setTitle("Чувствительность тачпада")
            .setView(container)
            .setPositiveButton("Готово") { _, _ ->
                prefs.edit().putFloat("pointer_sens", overlay.sensitivity).apply()
                updateModeButton()
                toast(String.format(Locale.US, "Чувствительность ×%.1f", overlay.sensitivity))
            }
            .setNegativeButton("Отмена") { _, _ ->
                overlay.sensitivity = saved
                updateModeButton()
            }
            .show()
    }

    private fun stepToSens(step: Int): Float = (step + SENS_MIN_STEP) / 10f

    private fun sensToStep(value: Float): Int =
        (value * 10f - SENS_MIN_STEP).toInt().coerceIn(0, SENS_MAX_STEP)

    /** Видима ли клавиатура: `isAcceptingText` для этого не годится — он true, пока есть подключение ввода. */
    private fun isKeyboardVisible(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return root.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        }
        return (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).isAcceptingText
    }

    private fun toggleKeyboard() {
        if (isKeyboardVisible()) hideKeyboard() else showKeyboard()
    }

    private fun showKeyboard() {
        overlay.requestFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.ime())
        } else {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(overlay, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.hide(WindowInsets.Type.ime())
        } else {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(overlay.windowToken, 0)
        }
    }

    /** Символ → нажатие VK (с Shift для заглавных и знаков). */
    private fun typeChar(ch: Char) {
        if (ch == '\n') {
            controller.sendKey(0x0D, true)
            controller.sendKey(0x0D, false)
            return
        }
        val mapped = KeyMap.charToVk(ch) ?: return
        if (mapped.second) controller.sendKey(KeyMap.VK_SHIFT, true)
        controller.sendKey(mapped.first, true)
        controller.sendKey(mapped.first, false)
        if (mapped.second) controller.sendKey(KeyMap.VK_SHIFT, false)
    }

    override fun onCommitText(text: String): Boolean {
        if (text.isEmpty()) return false
        val plain = text.all { it.code in 0x20..0x7E || it == '\n' || it == '\t' }
        if (plain) {
            // ASCII — нажатиями клавиш: быстрее и не трогает буфер обмена.
            for (ch in text) typeChar(ch)
        } else {
            // Кириллица и прочее — через буфер обмена и Ctrl+V.
            controller.pasteText(text)
        }
        return true
    }

    override fun onBackspace(count: Int) {
        enqueueBackspace(count)
    }

    /** Все пути Backspace от IME идут через одну очередь: см. [backspaceTick]. */
    private fun enqueueBackspace(count: Int) {
        if (count <= 0) return
        pendingBackspaces = (pendingBackspaces + count).coerceAtMost(MAX_PENDING_BACKSPACE)
        if (!backspacePacing) {
            backspacePacing = true
            paceHandler.post(backspaceTick)
        }
    }

    override fun onImeKeyEvent(event: KeyEvent): Boolean {
        val vk = KeyMap.vkOf(event.keyCode) ?: return false
        // Gboard шлёт часть удалений не через deleteSurroundingText, а как
        // sendKeyEvent(KEYCODE_DEL) — без этой ветки они уходили пачкой.
        if (vk == VK_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) enqueueBackspace(1)
            return true
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) controller.sendKey(vk, true)
            KeyEvent.ACTION_UP -> controller.sendKey(vk, false)
        }
        return true
    }

    private fun smallButton(label: String, action: () -> Unit): TextView {
        // Плашка поверх видео, а не Material-кнопка: серый стандартный фон
        // на кадре читался как «выключено» и спорил с тёмной панелью.
        val compact = label.length <= 2
        val view = TextView(this)
        view.text = label
        view.textSize = 12f
        // Никогда не переносим подпись: «Тачпад 1,0» ломалось на «Тачпа/д»,
        // когда лента кнопок упиралась в индикаторы справа.
        view.maxLines = 1
        view.setHorizontallyScrolling(true)
        view.gravity = Gravity.CENTER
        view.setTextColor(Color.parseColor("#E6EDF3"))
        view.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        view.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xCC141A20.toInt())
            setStroke(dp(1), 0x33FFFFFF)
        }
        view.isClickable = true
        view.isFocusable = true
        val pad = if (compact) dp(9) else dp(12)
        view.setPadding(pad, 0, pad, 0)
        view.setOnClickListener { action() }
        view.layoutParams = LinearLayout.LayoutParams(
            if (compact) dp(38) else ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(36),
        ).apply { rightMargin = dp(6) }
        return view
    }

    // ------------------------------------------------------------- подключение

    private fun connectToDevice() {
        val relay = relayEdit.text.toString().trim().ifEmpty { DEFAULT_RELAY }
        val deviceId = idEdit.text.toString().trim()
        if (deviceId.length != 6 || !deviceId.all { it.isDigit() }) {
            statusView.text = "ID устройства — ровно 6 цифр"
            return
        }
        val address = parseRelay(relay)
        if (address == null) {
            statusView.text = "Адрес relay в виде host:port"
            return
        }
        prefs.edit().putString("relay", relay).putString("device_id", deviceId).apply()
        pendingRelay = relay
        pendingDeviceId = deviceId
        statusView.text = "Подключение к $relay…"
        sessionActive = true
        connectPanel.visibility = View.GONE
        sessionRoot.visibility = View.VISIBLE
        // Первый экран — портретный, сессия — горизонтальная.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        // Экран ПК в сессии не защищаем: защита — только у экрана подключения.
        applyScreenshotPolicy(false)
        setSessionImmersive(true)
        overlay.requestFocus()
        controller.connect(address.first, address.second, deviceId)
    }

    // ------------------------------------------------------------- агент-режим

    private fun openAgentPanel() {
        agentPanel.open(prefs.getString("relay", DEFAULT_RELAY) ?: DEFAULT_RELAY, "")
    }

    /**
     * Согласие на захват спрашивается до старта FGS — так требует
     * документация MediaProjection для targetSdk 34+.
     */
    private fun startAgentSharing(relay: String?, id: String) {
        pendingAgentRelay = relay
        pendingAgentId = id
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val consent = if (Build.VERSION.SDK_INT >= 34) {
            // Только весь экран: выбор «одного приложения» не годится —
            // вьюер должен видеть телефон целиком.
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        // Диалог согласия — активность SystemUI и наследует ориентацию экрана.
        // В ландшафте на телефоне (792×354 dp) он выше экрана и кнопка
        // «Транслировать» оказывается за нижней границей — нажать нечего.
        // Показываем диалог в портрете, после ответа возвращаем ландшафт.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        root.postDelayed(
            { startActivityForResult(consent, REQUEST_AGENT_CAPTURE) },
            ORIENTATION_SETTLE_MS,
        )
    }

    /**
     * В сессии системные бары прячем (телефон с «дыркой» перекрывал статус).
     * На экране подключения контент снова раскладывается под барами.
     */
    private fun setSessionImmersive(on: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(!on)
            val controller = window.insetsController ?: return
            if (on) {
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            } else {
                controller.show(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            val flags = if (on) {
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            } else {
                0
            }
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
    }

    private fun disconnect() {
        controller.disconnect()
        sessionActive = false
        pendingBackspaces = 0
        backspacePacing = false
        paceHandler.removeCallbacks(backspaceTick)
        hideKeyboard()
        filesPanel.visibility = View.GONE
        sessionRoot.visibility = View.GONE
        connectPanel.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        applyScreenshotPolicy()
        setSessionImmersive(false)
        statusView.text = "Отключено: сессия завершена"
        overlay.resetZoom()
        surfaceView.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER,
        )
    }

    private fun parseRelay(value: String): Pair<String, Int>? {
        val index = value.lastIndexOf(':')
        if (index <= 0) return null
        val host = value.substring(0, index).trim()
        val port = value.substring(index + 1).trim().toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }

    override fun onBackPressed() {
        if (sessionActive) {
            disconnect()
            statusView.text = "Отключено"
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ------------------------------------------------------------- клавиатура

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (sessionActive && event.keyCode != KeyEvent.KEYCODE_BACK) {
            val vk = KeyMap.vkOf(event.keyCode)
            if (vk != null) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) controller.sendKey(vk, true)
                    KeyEvent.ACTION_UP -> controller.sendKey(vk, false)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------- диалоги

    private fun showTextDialog() {
        val input = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7785"))
            hint = "Текст уйдёт через буфер обмена и Ctrl+V"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        AlertDialog.Builder(this)
            .setTitle("Текст на удалённую машину")
            .setView(container)
            .setPositiveButton("Вставить") { _, _ ->
                val text = input.text.toString()
                if (text.isNotEmpty()) controller.pasteText(text)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showMonitors() {
        val list = controller.monitors
        if (list.isEmpty()) {
            toast("Агент ещё не прислал список мониторов")
            return
        }
        val labels = list.map { "Монитор ${it.index + 1} — ${it.width}×${it.height}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Источник экрана")
            .setItems(labels) { _, which -> controller.switchMonitor(list[which].index) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun pasteClipboard() {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = manager.primaryClip
        if (clip == null || clip.itemCount == 0) {
            toast("Буфер обмена пуст")
            return
        }
        val text = clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) {
            toast("В буфере обмена нет текста")
            return
        }
        controller.pasteText(text)
    }

    // ------------------------------------------------------------- колбэки сессии

    override fun onConnected() {
        statusView.text = "Подключено"
        stateText = "в сети"
        renderState()
        stateView.setTextColor(Color.parseColor("#7FE08A"))
        val relay = pendingRelay
        val deviceId = pendingDeviceId
        if (relay != null && deviceId != null) rememberConnection(relay, deviceId)
        val path = pendingFilesPath
        if (!path.isNullOrEmpty()) {
            pendingFilesPath = null
            filesPanel.openPath(path)
            val upload = pendingUpload
            if (!upload.isNullOrEmpty()) {
                pendingUpload = null
                filesPanel.postDelayed({ filesPanel.uploadLocal(java.io.File(upload)) }, 1500)
            }
        }
    }

    override fun onReconnecting(attempt: Int, delayMs: Long) {
        // Экран сессии остаётся на месте: последний кадр «замерзает», пока идёт повтор.
        stateText = if (attempt <= 6) {
            "переподключение #$attempt через ${delayMs / 1000} с"
        } else {
            "нет связи · попытка #$attempt"
        }
        renderState()
        stateView.setTextColor(Color.parseColor("#F2B33D"))
    }

    override fun onDisconnected(reason: String) {
        sessionActive = false
        hideKeyboard()
        sessionRoot.visibility = View.GONE
        connectPanel.visibility = View.VISIBLE
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        applyScreenshotPolicy()
        setSessionImmersive(false)
        statusView.text = "Отключено: $reason"
    }

    override fun onVideoSize(videoWidth: Int, videoHeight: Int, captureWidth: Int) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        overlay.videoWidth = videoWidth
        overlay.videoHeight = videoHeight
        overlay.captureWidth = captureWidth
        overlay.resetZoom()
        resizeSurface(videoWidth, videoHeight)
    }

    private fun resizeSurface(videoWidth: Int, videoHeight: Int) {
        val containerWidth = sessionRoot.width
        val containerHeight = sessionRoot.height
        if (containerWidth == 0 || containerHeight == 0) {
            sessionRoot.post { resizeSurface(videoWidth, videoHeight) }
            return
        }
        val scale = minOf(
            containerWidth.toFloat() / videoWidth,
            containerHeight.toFloat() / videoHeight,
        )
        val width = (videoWidth * scale).toInt().coerceAtLeast(1)
        val height = (videoHeight * scale).toInt().coerceAtLeast(1)
        surfaceView.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        surfaceView.requestLayout()
    }

    override fun onCursor(state: CursorState, image: CursorImage?, imageVersion: Long) {
        overlay.updateCursor(state, image, imageVersion)
    }

    override fun onMonitors(list: List<Monitor>) = Unit

    override fun onClip(text: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("Rat Next", text))
        toast("Скопировано с удалённой машины")
    }

    override fun onStats(fps: Float, kbps: Float, rttMs: Float) {
        lastFps = fps
        lastKbps = kbps
        lastRttMs = rttMs
        renderStats()
    }

    /** Цифры сессии + текущий масштаб: строка одна, поэтому масштаб — суффиксом. */
    private fun renderStats() {
        if (!::statsView.isInitialized) return
        val rate = if (lastKbps >= 1000f) {
            String.format(Locale.US, "%.1f Мбит/с", lastKbps / 1000f)
        } else {
            String.format(Locale.US, "%.0f кбит/с", lastKbps)
        }
        val base = String.format(
            Locale.US,
            "%.0f fps · %s · RTT %.0f мс",
            lastFps,
            rate,
            lastRttMs,
        )
        statsView.text = base
    }

    /** Строка состояния + текущий масштаб: суффикс к цифрам не влезал в 168 dp. */
    private fun renderState() {
        if (!::stateView.isInitialized) return
        stateView.text = if (overlay.zoom > 1.01f) "$stateText · ${zoomLabel(overlay.zoom)}" else stateText
    }

    override fun onError(text: String) {
        toast(text)
    }

    // ------------------------------------------------------------- ввод с экрана

    override fun onMove(nx: Int, ny: Int) = controller.sendMove(nx, ny)

    override fun onButton(btn: Int, down: Boolean, nx: Int, ny: Int) =
        controller.sendButton(btn, down, nx, ny)

    override fun onWheel(dy: Int, nx: Int, ny: Int) = controller.sendWheel(dy, nx, ny)

    // ------------------------------------------------------------- SurfaceView

    override fun surfaceCreated(holder: SurfaceHolder) {
        controller.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        controller.detachSurface()
    }

    // ------------------------------------------------------------- служебное

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Первый экран (relay + ID) запрещено фотографировать: FLAG_SECURE убирает окно
     * из скриншотов, записи экрана и трансляции. На время разработки (debug-сборка
     * с `ALLOW_SCREENSHOTS=true`) защита выключена, чтобы снимать экран для проверки.
     */
    private fun applyScreenshotPolicy(secure: Boolean = !BuildConfig.ALLOW_SCREENSHOTS) {
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** Ширина формы: экран минус поля панели (28dp с каждой стороны). */
    private fun contentWidth(): Int =
        minOf(dp(400), resources.displayMetrics.widthPixels - dp(56))

    private fun linearParams(
        width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        top: Int = 0,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        width,
        height,
    ).apply {
        topMargin = top
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "RatNext"
        const val DEFAULT_RELAY = "193.7.203.222:8889"
        const val HISTORY_MAX = 8
        const val VK_BACK = 0x08
        /** Запрос системного диалога согласия на захват экрана. */
        const val REQUEST_AGENT_CAPTURE = 4242
        /** Пауза на поворот в портрет перед показом диалога согласия. */
        const val ORIENTATION_SETTLE_MS = 350L
        /** Через сколько после старта трансляции уйти в фон (кадр на «идёт»). */
        const val AUTO_BACKGROUND_MS = 2000L
        /** Интервал между одиночными VK_BACK: Gboard шлёт пачки, автосохранение их теряло. */
        const val BACKSPACE_INTERVAL_MS = 30L
        const val MAX_PENDING_BACKSPACE = 128
        const val SENS_MIN_STEP = 5
        const val SENS_MAX_STEP = 25
        const val STATUS_WIDTH_DP = 168
    }
}
