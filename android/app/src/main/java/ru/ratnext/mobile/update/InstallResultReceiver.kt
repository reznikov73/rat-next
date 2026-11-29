package ru.ratnext.mobile.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/**
 * Результат установки из [ApkInstaller]. Система присылает его сюда:
 * подтвердил пользователь, отказался, ошибка упаковки — всё видно здесь.
 *
 * Статус кладём в SharedPreferences: экран подключения показывает последнюю
 * попытку, поэтому после перезапуска не приходится гадать, чем всё кончилось.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        val text = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "Обновление установлено"
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android просит подтвердить установку — показываем системный диалог.
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                }
                "Ожидает подтверждения"
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Установка отменена"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Установка заблокирована системой"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Конфликт версий"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Несовместимо с устройством"
            PackageInstaller.STATUS_FAILURE_INVALID -> "Пакет повреждён"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Не хватает места"
            else -> "Ошибка установки: $message"
        }

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_RESULT, text)
            .putLong(KEY_LAST_RESULT_AT, System.currentTimeMillis())
            .apply()
        // Успех или отказ закрывают отложенную установку; промежуточный
        // PENDING_USER_ACTION оставляет её — итог ещё не известен.
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_PENDING_VERSION)
                .remove(KEY_PENDING_AT)
                .apply()
        }

        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_SESSION = "session"
        const val PREFS = "updates"
        const val KEY_LAST_RESULT = "last_result"
        const val KEY_LAST_RESULT_AT = "last_result_at"
        const val KEY_PENDING_VERSION = "pending_version"
        const val KEY_PENDING_AT = "pending_at"
    }
}
