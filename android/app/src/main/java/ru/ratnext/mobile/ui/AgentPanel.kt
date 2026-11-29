package ru.ratnext.mobile.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import ru.ratnext.mobile.agent.RatAccessibilityService
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Random

/**
 * Панель «телефон как агент»: адрес relay, свой ID, кнопки старта/остановки
 * трансляции и строка состояния. Сам захват живёт в [ru.ratnext.mobile.agent.AgentService],
 * панель только запускает его и показывает статус.
 */
class AgentPanel(private val activity: Activity) : FrameLayout(activity) {

    /** Пользователь подтвердил параметры — activity запрашивает согласие на захват. */
    var onRequestStart: ((relay: String?, id: String) -> Unit)? = null

    var onRequestStop: (() -> Unit)? = null

    var onClose: (() -> Unit)? = null

    private val content = LinearLayout(activity)

    private val relayEdit = EditText(activity)
    private val idEdit = EditText(activity)
    private val statusView = TextView(activity)
    private val ipView = TextView(activity)
    private val startButton: TextView = actionButton("Начать трансляцию", primary = true) { requestStart() }
    private val stopButton: TextView = actionButton("Остановить трансляцию", primary = false) { onRequestStop?.invoke() }
    private val modeButton: TextView = actionButton("Подключение через relay", primary = false) { toggleMode() }
    private val accessView = TextView(activity)
    private val accessButton: TextView = actionButton("Включить управление", primary = false) {
        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private var directMode = false
    private var runningNow = false

    init {
        setBackgroundColor(Color.parseColor("#0E1114"))
        isClickable = true

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
        }
        content.orientation = LinearLayout.VERTICAL
        content.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        content.setPadding(dp(28), dp(36), dp(28), dp(24))
        scroll.addView(
            content,
            LayoutParams(LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(
            scroll,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        val title = TextView(activity).apply {
            text = "Телефон как агент"
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
        }
        content.addView(title, vertical(width = contentWidth()))

        val subtitle = TextView(activity).apply {
            text = "Экран этого телефона — на ПК или планшете"
            setTextColor(Color.parseColor("#9AA5B1"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        content.addView(subtitle, vertical(width = contentWidth(), top = dp(4)))

        content.addView(fieldLabel("РЕЖИМ"), vertical(width = contentWidth(), top = dp(24)))
        content.addView(modeButton, vertical(width = contentWidth(), top = dp(4), height = dp(44)))

        content.addView(fieldLabel("RELAY"), vertical(width = contentWidth(), top = dp(16)))
        relayEdit.apply {
            hint = "хост:порт"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7785"))
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 17f
            setSingleLine()
        }
        content.addView(relayEdit, vertical(width = contentWidth(), top = dp(2)))

        content.addView(fieldLabel("ID ЭТОГО ТЕЛЕФОНА"), vertical(width = contentWidth(), top = dp(14)))
        idEdit.apply {
            hint = "6 цифр"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7785"))
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 17f
            filters = arrayOf(InputFilter.LengthFilter(6))
            setSingleLine()
        }
        content.addView(idEdit, vertical(width = contentWidth(), top = dp(2)))

        ipView.apply {
            setTextColor(Color.parseColor("#7FE08A"))
            textSize = 12f
            gravity = Gravity.START
            visibility = View.GONE
        }
        content.addView(ipView, vertical(width = contentWidth(), top = dp(8)))

        content.addView(startButton, vertical(width = contentWidth(), top = dp(24), height = dp(52)))

        accessView.apply {
            textSize = 12f
            gravity = Gravity.START
        }
        content.addView(accessView, vertical(width = contentWidth(), top = dp(16)))

        content.addView(accessButton, vertical(width = contentWidth(), top = dp(8), height = dp(44)))

        stopButton.visibility = View.GONE
        content.addView(stopButton, vertical(width = contentWidth(), top = dp(10), height = dp(48)))

        statusView.apply {
            setTextColor(Color.parseColor("#C7D0D9"))
            textSize = 13f
            gravity = Gravity.START
        }
        content.addView(statusView, vertical(width = contentWidth(), top = dp(16)))

        // Коротко и по делу: что за диалог, почему он каждый раз и чего ждать после старта.
        val hint = TextView(activity).apply {
            text = "При старте Android спросит разрешение на захват экрана. Это системное " +
                "правило: согласие выдаётся на каждую трансляцию, обойти его нельзя.\n" +
                "Блокировка экрана трансляцию останавливает.\n" +
                "После старта приложение уходит в фон — своё окно оно зрителю не показывает."
            setTextColor(Color.parseColor("#5F6B78"))
            textSize = 12f
            gravity = Gravity.START
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        content.addView(hint, vertical(width = contentWidth(), top = dp(20)))

        val close = TextView(activity).apply {
            text = "← К подключению"
            setTextColor(Color.parseColor("#9AA5B1"))
            textSize = 14f
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { onClose?.invoke() }
        }
        content.addView(close, vertical(width = contentWidth(), top = dp(12)))
    }

    fun open(relay: String, agentId: String) {
        if (relayEdit.text.isNullOrBlank()) relayEdit.setText(relay)
        if (idEdit.text.isNullOrBlank()) idEdit.setText(agentId.ifEmpty { generateId() })
        visibility = View.VISIBLE
        renderMode()
        refreshAccessibility()
    }

    /**
     * Состояние службы доступности меняется только в системных настройках,
     * поэтому панель перечитывает его при каждом возвращении в активность.
     */
    fun refreshAccessibility() {
        val enabled = RatAccessibilityService.isEnabled()
        accessView.text = if (enabled) {
            "Управление: включено"
        } else {
            "Управление выключено — касания с ПК не доходят"
        }
        accessView.setTextColor(
            Color.parseColor(if (enabled) "#7FE08A" else "#E0A85C"),
        )
        accessButton.visibility = if (enabled) View.GONE else View.VISIBLE
    }

    fun close() {
        visibility = View.GONE
    }

    fun setState(text: String, running: Boolean) {
        runningNow = running
        statusView.text = text.ifEmpty { "не запущено" }
        startButton.isEnabled = !running
        startButton.text = if (running) "Идёт трансляция" else "Начать трансляцию"
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
        idEdit.isEnabled = !running
        relayEdit.isEnabled = !running && !directMode
        modeButton.isEnabled = !running
    }

    // ------------------------------------------------------------------ приватное

    private fun toggleMode() {
        if (runningNow) return
        directMode = !directMode
        renderMode()
    }

    private fun renderMode() {
        if (directMode) {
            modeButton.text = "Прямое подключение (TCP)"
            relayEdit.visibility = View.GONE
            idEdit.visibility = View.GONE
            val ips = localIps().joinToString(" · ")
            ipView.text = if (ips.isEmpty()) {
                "Вай-фай не подключён — порт 55140, IP смотрите в настройках сети"
            } else {
                "На ПК: $ips:55140"
            }
            ipView.visibility = View.VISIBLE
        } else {
            modeButton.text = "Подключение через relay"
            relayEdit.visibility = View.VISIBLE
            idEdit.visibility = View.VISIBLE
            ipView.visibility = View.GONE
        }
    }

    private fun requestStart() {
        if (runningNow) return
        if (directMode) {
            onRequestStart?.invoke(null, idEdit.text.toString().trim())
            return
        }
        val relay = relayEdit.text.toString().trim()
        if (relay.isEmpty()) {
            statusView.text = "Укажите адрес relay"
            return
        }
        var id = idEdit.text.toString().trim()
        if (id.length != 6 || id.any { !it.isDigit() }) {
            id = generateId()
            idEdit.setText(id)
        }
        onRequestStart?.invoke(relay, id)
    }

    private fun generateId(): String {
        val saved = activity
            .getSharedPreferences("rat-next", Activity.MODE_PRIVATE)
            .getString("agent_id", null)
        if (saved != null && saved.length == 6 && saved.all { it.isDigit() }) return saved
        val generated = Random().nextInt(900000) + 100000
        activity.getSharedPreferences("rat-next", Activity.MODE_PRIVATE)
            .edit().putString("agent_id", generated.toString()).apply()
        return generated.toString()
    }

    private fun localIps(): List<String> {
        val out = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                if (!network.isUp) continue
                val addresses = network.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        out.add(address.hostAddress ?: continue)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun fieldLabel(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Color.parseColor("#7A8694"))
        textSize = 11f
        letterSpacing = 0.08f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** Кнопка без Material-тинта: акцентная — заливка, второстепенная — контур. */
    private fun actionButton(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 15f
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

    /** Экран минус поля контента (28dp с каждой стороны), но не шире 400dp. */
    private fun contentWidth(): Int =
        minOf(dp(400), activity.resources.displayMetrics.widthPixels - dp(56))

    private fun vertical(
        width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        top: Int = 0,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
    ) =
        LinearLayout.LayoutParams(width, height).apply {
            topMargin = top
        }
}
