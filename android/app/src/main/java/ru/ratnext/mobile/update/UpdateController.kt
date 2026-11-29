package ru.ratnext.mobile.update

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import ru.ratnext.mobile.BuildConfig
import java.io.File

/**
 * Сценарий обновления целиком: проверка → диалог → скачивание → установка.
 *
 * Вся сеть и диск — в фоновом потоке, интерфейс трогаем только через
 * `runOnUiThread`. Ошибки при автоматической проверке глотаем: человек не
 * должен получать диалог «нет интернета» при каждом запуске приложения.
 */
object UpdateController {

    fun currentVersionName(): String = BuildConfig.VERSION_NAME

    fun currentVersionCode(context: Context): Long = try {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
    } catch (e: PackageManager.NameNotFoundException) {
        0L
    }

    /** Строка состояния под кнопкой обновления на экране подключения. */
    fun statusLine(context: Context): String {
        val prefs = context.getSharedPreferences(InstallResultReceiver.PREFS, Context.MODE_PRIVATE)

        // Установка могла пройти без нашего участия: система убивает процесс,
        // и финальный статус теряется. Тогда итог виден по versionCode.
        val pending = prefs.getInt(InstallResultReceiver.KEY_PENDING_VERSION, 0)
        if (pending > 0) {
            val now = currentVersionCode(context)
            if (now >= pending) {
                prefs.edit()
                    .putString(InstallResultReceiver.KEY_LAST_RESULT, "Обновление установлено")
                    .putLong(InstallResultReceiver.KEY_LAST_RESULT_AT, System.currentTimeMillis())
                    .remove(InstallResultReceiver.KEY_PENDING_VERSION)
                    .remove(InstallResultReceiver.KEY_PENDING_AT)
                    .apply()
                return "Обновление установлено"
            }
        }

        val lastResult = prefs.getString(InstallResultReceiver.KEY_LAST_RESULT, null)
        val at = prefs.getLong(InstallResultReceiver.KEY_LAST_RESULT_AT, 0L)
        if (lastResult != null && System.currentTimeMillis() - at < 24L * 60 * 60 * 1000) {
            return lastResult
        }
        val checker = UpdateChecker(context)
        val last = checker.lastCheckAt()
        if (last == 0L) return "Обновления ещё не проверялись"
        val minutes = (System.currentTimeMillis() - last) / 60_000
        return when {
            minutes < 2 -> "Проверено только что"
            minutes < 60 -> "Проверено $minutes мин назад"
            minutes < 48 * 60 -> "Проверено ${minutes / 60} ч назад"
            else -> "Проверено ${minutes / 60 / 24} дн назад"
        }
    }

    /** Автопроверка при запуске: не чаще раза в сутки, без навязчивых диалогов. */
    fun autoCheck(activity: Activity) {
        val checker = UpdateChecker(activity)
        if (!checker.shouldAutoCheck()) return
        Thread({
            val state = checker.check()
            checker.markChecked()
            when (state) {
                is UpdateState.Available -> {
                    val force = checker.isUnsupported(state.manifest, currentVersionCode(activity))
                    activity.runOnUiThread { showAvailable(activity, state.manifest, force) }
                }
                else -> Unit
            }
        }, "rat-update-check").start()
    }

    /** Ручная проверка по кнопке: показывает результат всегда, даже «нет обновлений». */
    fun check(activity: Activity) {
        val progress = AlertDialog.Builder(activity)
            .setTitle("Проверка обновлений")
            .setMessage("Соединяюсь с сервером…")
            .setCancelable(true)
            .create()
        progress.show()

        Thread({
            val checker = UpdateChecker(activity)
            val state = checker.check()
            checker.markChecked()
            activity.runOnUiThread {
                progress.dismiss()
                when (state) {
                    is UpdateState.UpToDate -> AlertDialog.Builder(activity)
                        .setTitle("Обновлений нет")
                        .setMessage("Установлена последняя версия ${currentVersionName()} (${currentVersionCode(activity)}).")
                        .setPositiveButton("Ок", null)
                        .show()

                    is UpdateState.Available -> {
                        val force = checker.isUnsupported(state.manifest, currentVersionCode(activity))
                        showAvailable(activity, state.manifest, force)
                    }

                    is UpdateState.Failed -> AlertDialog.Builder(activity)
                        .setTitle("Не удалось проверить")
                        .setMessage(state.reason)
                        .setPositiveButton("Ок", null)
                        .show()

                    else -> Unit
                }
            }
        }, "rat-update-check").start()
    }

    private fun showAvailable(activity: Activity, manifest: UpdateManifest, force: Boolean) {
        val notes = manifest.notes.ifBlank { "Без описания изменений" }
        val builder = AlertDialog.Builder(activity)
            .setTitle("Доступно обновление ${manifest.versionName}")
            .setMessage("$notes\n\nРазмер: ${manifest.sizeText}")
            .setPositiveButton("Обновить") { _, _ -> download(activity, manifest) }
        if (force) {
            builder.setCancelable(false)
            builder.setNegativeButton("Выход") { _, _ -> activity.finish() }
        } else {
            builder.setNegativeButton("Позже", null)
        }
        builder.show()
    }

    private fun download(activity: Activity, manifest: UpdateManifest) {
        val progress = AlertDialog.Builder(activity)
            .setTitle("Загрузка обновления")
            .setMessage("0 %")
            .setCancelable(false)
            .create()
        progress.show()

        Thread({
            try {
                val apk = ApkInstaller.download(activity, manifest) { percent ->
                    activity.runOnUiThread { progress.setMessage("$percent %") }
                }
                checkCertificate(activity, apk)
                activity.runOnUiThread {
                    progress.setMessage("Установка…")
                    ApkInstaller.install(activity, apk, manifest.versionCode)
                    progress.dismiss()
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    progress.dismiss()
                    AlertDialog.Builder(activity)
                        .setTitle("Обновление не установлено")
                        .setMessage(e.message ?: e.javaClass.simpleName)
                        .setPositiveButton("Ок", null)
                        .show()
                }
            }
        }, "rat-update-download").start()
    }

    /** Скачанный APK должен быть подписан тем же ключом, что и установленный. */
    private fun checkCertificate(context: Context, apk: File) {
        val installed = ApkInstaller.installedCertificate(context)
        val downloaded = ApkInstaller.fileCertificate(context, apk)
        if (installed == null || downloaded == null) {
            throw ApkInstaller.VerificationException("не удалось прочитать подпись пакета")
        }
        if (installed != downloaded) {
            apk.delete()
            throw ApkInstaller.VerificationException(
                "APK подписан другим ключом — обновление отменено",
            )
        }
    }

    fun toast(context: Context, text: String) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }
}
