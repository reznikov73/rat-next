package ru.ratnext.mobile.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import ru.ratnext.mobile.proto.FileStatus
import ru.ratnext.mobile.proto.RemoteEntry
import ru.ratnext.mobile.session.FilesClient
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * Файловый менеджер удалённой машины: панель поверх сессии.
 *
 * Повторяет настольный «Rat Next» в объёме канала Files: диски, каталоги,
 * mkdir/rename/delete, скачивание в папку приложения и загрузка через
 * системный выбор файла.
 */
class FilesPanel(
    private val activity: Activity,
    private val files: FilesClient,
) : LinearLayout(activity), FilesClient.Listener {

    private val pathView = TextView(activity)
    private val statusView = TextView(activity)
    private val listView = ListView(activity)
    private val emptyView = TextView(activity)
    private val adapter = EntryAdapter()

    private var path = ""
    private var entries: List<RemoteEntry> = emptyList()
    private var busy = false

    var onClose: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.parseColor("#0E1114"))
        isClickable = true
        addView(buildHeader(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        listView.adapter = adapter
        listView.divider = android.graphics.drawable.ColorDrawable(Color.parseColor("#161D26"))
        listView.dividerHeight = dp(1)
        listView.setPadding(0, dp(4), 0, dp(4))
        listView.setBackgroundColor(Color.parseColor("#0E1114"))
        addView(listView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        emptyView.setTextColor(Color.parseColor("#5F6B78"))
        emptyView.textSize = 13f
        emptyView.gravity = Gravity.CENTER
        emptyView.text = "Папка пуста"
        addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        listView.emptyView = emptyView
        statusView.setTextColor(Color.parseColor("#5F6B78"))
        statusView.textSize = 11f
        statusView.gravity = Gravity.CENTER_VERTICAL
        statusView.setPadding(dp(16), 0, dp(16), 0)
        statusView.setBackgroundColor(Color.parseColor("#0B0E11"))
        addView(statusView, LayoutParams(LayoutParams.MATCH_PARENT, dp(32)))
        statusView.text = "Файлы: выберите диск"
        files.listener = this
    }

    // ---------------------------------------------------------------- панель

    private fun buildHeader(): LinearLayout {
        val bar = LinearLayout(activity)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(Color.parseColor("#0E1114"))
        // Панель рисуется под строкой состояния — опускаем шапку под часы.
        bar.setPadding(dp(10), dp(26), dp(10), dp(8))

        bar.addView(chip("‹", compact = true) { goUp() })
        pathView.setTextColor(Color.parseColor("#E6EDF3"))
        pathView.textSize = 14f
        pathView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        pathView.setSingleLine(true)
        pathView.ellipsize = TextUtils.TruncateAt.START
        bar.addView(pathView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setPadding(dp(10), 0, dp(10), 0)
        })
        bar.addView(chip("Диски") { showDrives() })
        bar.addView(chip("⟳", compact = true) { if (path.isNotEmpty()) loadPath(path) })
        bar.addView(chip("＋", compact = true) { createFolder() })
        bar.addView(chip("⬆", compact = true) { pickUpload() })
        bar.addView(chip("✕", compact = true) {
            onClose?.invoke()
            visibility = GONE
        })
        return bar
    }

    /** Компактная кнопка-чип в стиле остальных экранов: тёмная плашка с обводкой. */
    private fun chip(label: String, compact: Boolean = false, action: () -> Unit): TextView {
        val view = TextView(activity)
        view.text = label
        view.textSize = if (compact) 15f else 13f
        view.gravity = Gravity.CENTER
        view.setTextColor(Color.parseColor("#C7D0D9"))
        view.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(Color.parseColor("#141A20"))
            setStroke(dp(1), Color.parseColor("#2A3540"))
        }
        view.isClickable = true
        view.isFocusable = true
        val pad = if (compact) dp(9) else dp(12)
        view.setPadding(pad, 0, pad, 0)
        view.setOnClickListener { action() }
        val params = LinearLayout.LayoutParams(
            if (compact) dp(38) else ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(36),
        )
        params.leftMargin = dp(6)
        view.layoutParams = params
        return view
    }

    // ---------------------------------------------------------------- навигация

    /** Открыть панель: продолжаем с прошлого каталога или начинаем с дисков. */
    fun open() {
        visibility = VISIBLE
        if (path.isEmpty()) {
            showDrives()
        } else {
            loadPath(path)
        }
    }

    /** Открыть панель сразу на каталоге (для тестов и будущих deep-link). */
    fun openPath(target: String) {
        visibility = VISIBLE
        loadPath(target)
    }

    private fun showDrives() {
        files.drives { drives ->
            activity.runOnUiThread {
                if (drives.isEmpty()) {
                    setStatus("Агент не вернул список дисков")
                    return@runOnUiThread
                }
                AlertDialog.Builder(activity)
                    .setTitle("Диски удалённой машины")
                    .setAdapter(driveAdapter(drives)) { _, which -> loadPath(drives[which]) }
                    .setNegativeButton("Отмена", null)
                    .show()
            }
        }
    }

    private fun loadPath(target: String) {
        if (busy) return
        busy = true
        setStatus("Чтение $target…")
        files.list(target) { status, list ->
            activity.runOnUiThread {
                busy = false
                if (status != FileStatus.OK) {
                    setStatus("$target — ${FileStatus.text(status)}")
                    return@runOnUiThread
                }
                path = target
                pathView.text = target
                entries = list.sortedWith(compareByDescending<RemoteEntry> { it.isDir }.thenBy { it.name.lowercase() })
                adapter.notifyDataSetChanged()
                setStatus(if (entries.isEmpty()) "Папка пуста" else "${entries.size} элементов")
            }
        }
    }

    /** Компактные строки выбора диска вместо высоких стандартных пунктов. */
    private fun driveAdapter(drives: List<String>): BaseAdapter = object : BaseAdapter() {
        override fun getCount(): Int = drives.size

        override fun getItem(position: Int): String = drives[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(12), dp(24), dp(12))
                addView(TextView(activity).apply { text = "💽"; textSize = 16f }, LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(
                    TextView(activity).apply {
                        id = 1
                        setTextColor(Color.parseColor("#E6EDF3"))
                        textSize = 16f
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            row.findViewById<TextView>(1).text = drives[position]
            return row
        }
    }

    private fun goUp() {
        val parent = parentPath(path)
        if (parent == null) showDrives() else loadPath(parent)
    }

    private fun createFolder() {
        if (path.isEmpty()) return
        val input = EditText(activity).apply {
            hint = "Имя папки"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6B7785"))
        }
        AlertDialog.Builder(activity)
            .setTitle("Новая папка в $path")
            .setView(input)
            .setPositiveButton("Создать") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                files.mkdir(joinPath(path, name)) { status, message ->
                    activity.runOnUiThread {
                        if (status != FileStatus.OK) toast("Не создано: ${FileStatus.text(status)} $message")
                        loadPath(path)
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun rename(entry: RemoteEntry) {
        val input = EditText(activity).apply {
            setText(entry.name)
            setTextColor(Color.WHITE)
            setSelection(entry.name.length)
        }
        AlertDialog.Builder(activity)
            .setTitle("Переименовать")
            .setView(input)
            .setPositiveButton("Ок") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty() || name == entry.name) return@setPositiveButton
                val oldPath = joinPath(path, entry.name)
                val newPath = joinPath(path, name)
                files.rename(oldPath, newPath) { status, message ->
                    activity.runOnUiThread {
                        if (status != FileStatus.OK) toast("Не переименовано: ${FileStatus.text(status)} $message")
                        loadPath(path)
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun delete(entry: RemoteEntry) {
        val remote = joinPath(path, entry.name)
        AlertDialog.Builder(activity)
            .setTitle("Удалить?")
            .setMessage(remote)
            .setPositiveButton("Удалить") { _, _ ->
                files.delete(remote) { status, message ->
                    activity.runOnUiThread {
                        if (status != FileStatus.OK) toast("Не удалено: ${FileStatus.text(status)} $message")
                        loadPath(path)
                    }
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ---------------------------------------------------------------- передача

    private fun download(entry: RemoteEntry) {
        val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(activity.filesDir, "downloads")
        if (!dir.exists() && !dir.mkdirs()) {
            toast("Не создать папку ${dir.absolutePath}")
            return
        }
        val target = File(dir, entry.name)
        setStatus("Скачивание ${entry.name}…")
        files.download(joinPath(path, entry.name), entry.name, target)
    }

    private fun pickUpload() {
        if (path.isEmpty()) {
            toast("Сначала выберите каталог")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            activity.startActivityForResult(intent, REQUEST_OPEN_UPLOAD)
        } catch (e: Exception) {
            toast("Нет системного выбора файла: ${e.message}")
        }
    }

    /** Вызывается из Activity после системного выбора файла. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST_OPEN_UPLOAD || resultCode != Activity.RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val resolver = activity.contentResolver
        var name = queryName(uri) ?: "upload.bin"
        var size = querySize(uri)
        var input: InputStream? = null
        var tempFile: File? = null
        try {
            input = resolver.openInputStream(uri)
        } catch (e: Exception) {
            toast("Не открыть файл: ${e.message}")
            return
        }
        if (input == null) {
            toast("Не открыть файл")
            return
        }
        // Если размер неизвестен, копируем во временный файл: протокол требует
        // объявить размер до передачи.
        if (size <= 0) {
            try {
                val tmp = File.createTempFile("rat-upload", ".bin", activity.cacheDir)
                input.use { source -> tmp.outputStream().use { sink -> source.copyTo(sink) } }
                tempFile = tmp
                size = tmp.length()
                input = tmp.inputStream()
            } catch (e: Exception) {
                toast("Не прочитать файл: ${e.message}")
                return
            }
        }
        val remotePath = joinPath(path, name)
        setStatus("Загрузка $name (${human(size)})…")
        lastWasUpload = true
        files.upload(name, size, input, remotePath)
    }

    /** Отправить локальный файл устройства в текущий каталог (тот же путь, что у SAF-выбора). */
    fun uploadLocal(file: java.io.File) {
        if (path.isEmpty()) {
            toast("Сначала выберите каталог")
            return
        }
        val input = try {
            file.inputStream()
        } catch (e: Exception) {
            toast("Не открыть файл: ${e.message}")
            return
        }
        setStatus("Загрузка ${file.name} (${human(file.length())})…")
        lastWasUpload = true
        files.upload(file.name, file.length(), input, joinPath(path, file.name))
    }

    // ---------------------------------------------------------------- колбэки файлов

    override fun onProgress(name: String, done: Long, total: Long) {
        activity.runOnUiThread {
            setStatus("$name: ${human(done)} из ${human(total)}")
        }
    }

    override fun onTransferred(name: String, ok: Boolean, message: String) {
        activity.runOnUiThread {
            if (ok) {
                val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                setStatus("Готово: $name")
                toast(
                    if (lastWasUpload) "Загружено: $name" else "Скачано: ${name} → ${dir?.absolutePath}",
                )
                if (lastWasUpload) loadPath(path)
            } else {
                setStatus("Ошибка: $name — $message")
                toast("Ошибка передачи: $message")
            }
        }
    }

    /** Чем закончилась последняя передача — чтобы понять, скачивание это или загрузка. */
    @Volatile
    private var lastWasUpload = false

    // ---------------------------------------------------------------- список

    private inner class EntryAdapter : BaseAdapter() {
        override fun getCount(): Int = entries.size

        override fun getItem(position: Int): RemoteEntry = entries[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(52),
                )
                setPadding(dp(16), 0, dp(16), 0)
                addView(
                    TextView(activity).apply {
                        id = 1
                        textSize = 18f
                        gravity = Gravity.CENTER
                    },
                    LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                addView(
                    TextView(activity).apply {
                        id = 2
                        setTextColor(Color.parseColor("#E6EDF3"))
                        textSize = 15f
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(4)
                    },
                )
                addView(TextView(activity).apply {
                    id = 3
                    setTextColor(Color.parseColor("#7A8694"))
                    textSize = 12f
                })
                // Отклик нажатия как у обычных списков, но без светлой подложки.
                val outValue = android.util.TypedValue()
                if (activity.theme.resolveAttribute(
                        android.R.attr.selectableItemBackground,
                        outValue,
                        true,
                    )
                ) {
                    setBackgroundResource(outValue.resourceId)
                }
            }
            val entry = entries[position]
            row.findViewById<TextView>(1).text = if (entry.isDir) "📁" else "📄"
            row.findViewById<TextView>(2).text = entry.name
            row.findViewById<TextView>(2).setTypeface(null, if (entry.isDir) Typeface.BOLD else Typeface.NORMAL)
            row.findViewById<TextView>(3).text = if (entry.isDir) "" else human(entry.size)
            row.setOnClickListener {
                if (entry.isDir) loadPath(joinPath(path, entry.name)) else confirmDownload(entry)
            }
            row.setOnLongClickListener {
                showEntryMenu(entry)
                true
            }
            return row
        }
    }

    private fun confirmDownload(entry: RemoteEntry) {
        AlertDialog.Builder(activity)
            .setTitle(entry.name)
            .setMessage("Скачать в папку приложения на телефоне?")
            .setPositiveButton("Скачать") { _, _ ->
                lastWasUpload = false
                download(entry)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showEntryMenu(entry: RemoteEntry) {
        val items = if (entry.isDir) {
            arrayOf("Открыть", "Переименовать", "Удалить")
        } else {
            arrayOf("Скачать", "Переименовать", "Удалить")
        }
        AlertDialog.Builder(activity)
            .setTitle(entry.name)
            .setItems(items) { _, which ->
                when (items[which]) {
                    "Открыть" -> loadPath(joinPath(path, entry.name))
                    "Скачать" -> {
                        lastWasUpload = false
                        download(entry)
                    }
                    "Переименовать" -> rename(entry)
                    "Удалить" -> delete(entry)
                }
            }
            .show()
    }

    // ---------------------------------------------------------------- служебное

    private fun setStatus(text: String) {
        statusView.text = text
    }

    private fun toast(text: String) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun human(bytes: Long): String {
        if (bytes < 1024) return "$bytes Б"
        val units = arrayOf("КиБ", "МиБ", "ГиБ", "ТиБ")
        var value = bytes.toDouble()
        var index = -1
        while (value >= 1024 && index < units.size - 1) {
            value /= 1024
            index++
        }
        return String.format(Locale.US, "%.1f %s", value, units[index])
    }

    private fun separatorFor(path: String): Char = if (path.contains('\\')) '\\' else '/'

    private fun joinPath(base: String, name: String): String {
        val sep = separatorFor(base)
        return if (base.endsWith(sep)) base + name else "$base$sep$name"
    }

    private fun parentPath(current: String): String? {
        val trimmed = current.trimEnd('\\', '/')
        if (trimmed.length <= 2 && trimmed.endsWith(':')) return null
        val index = trimmed.lastIndexOfAny(charArrayOf('\\', '/'))
        if (index < 0) return null
        val parent = trimmed.substring(0, index)
        return if (parent.length == 2 && parent.endsWith(':')) "$parent\\" else parent
    }

    private fun queryName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    private fun querySize(uri: Uri): Long = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    companion object {
        const val REQUEST_OPEN_UPLOAD = 4101
    }
}
