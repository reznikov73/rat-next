package ru.ratnext.mobile.update

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import ru.ratnext.mobile.BuildConfig
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Состояние проверки обновления: то, что показывает интерфейс. */
sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    object UpToDate : UpdateState()
    data class Available(val manifest: UpdateManifest) : UpdateState()
    data class Failed(val reason: String) : UpdateState()
}

/**
 * Проверка обновлений: скачать подписанный манифест, проверить подпись,
 * сравнить versionCode, отфильтровать поэтапную раскатку.
 *
 * Сеть — только HttpURLConnection, без сторонних библиотек: приложение
 * принципиально живёт на платформенном API.
 */
class UpdateChecker(private val context: Context) {

    private val prefs: SharedPreferences
        get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Уникальный (для устройства) номер корзины раскатки: 0..99. */
    private fun rolloutBucket(): Int {
        val id = prefs.getString(KEY_INSTALL_ID, null) ?: run {
            val generated = java.util.UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL_ID, generated).apply()
            generated
        }
        return (id.hashCode() and 0x7FFFFFFF) % 100
    }

    fun check(): UpdateState {
        val url = BuildConfig.UPDATE_MANIFEST_URL
        if (url.isBlank()) return UpdateState.Failed("адрес манифеста не задан")
        if (BuildConfig.UPDATE_PUBKEY.isBlank()) return UpdateState.Failed("ключ проверки не вшит в сборку")

        return try {
            val body = httpGet(url)
            val signature = String(httpGet(url + ".sig"), Charsets.UTF_8)
            if (!UpdateVerifier.verify(body, signature, BuildConfig.UPDATE_PUBKEY)) {
                return UpdateState.Failed("подпись манифеста неверна")
            }
            val manifest = UpdateManifest.parse(String(body, Charsets.UTF_8))
            val current = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

            when {
                manifest.versionCode <= current -> UpdateState.UpToDate
                manifest.rollout < 100 && rolloutBucket() >= manifest.rollout ->
                    UpdateState.Failed("новая версия пока не для этого устройства")
                else -> UpdateState.Available(manifest)
            }
        } catch (e: IOException) {
            UpdateState.Failed(e.message ?: "сеть недоступна")
        } catch (e: Exception) {
            UpdateState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Версия ниже минимальной — работать нельзя, только обновляться. */
    fun isUnsupported(manifest: UpdateManifest, currentVersionCode: Long): Boolean =
        manifest.minSupportedVersionCode > currentVersionCode

    fun deviceLabel(): String = (Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "")
        .takeLast(4)

    fun markChecked() {
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
    }

    fun lastCheckAt(): Long = prefs.getLong(KEY_LAST_CHECK, 0L)

    fun shouldAutoCheck(): Boolean {
        val since = System.currentTimeMillis() - lastCheckAt()
        return since > AUTO_CHECK_PERIOD_MS
    }

    private fun httpGet(address: String): ByteArray {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "*/*")
            // Кэш обходим: манифест маленький, а «свежая версия» важнее экономии.
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val PREFS = "updates"
        private const val KEY_INSTALL_ID = "install_id"
        private const val KEY_LAST_CHECK = "last_check"
        private const val AUTO_CHECK_PERIOD_MS = 24L * 60 * 60 * 1000
    }
}
