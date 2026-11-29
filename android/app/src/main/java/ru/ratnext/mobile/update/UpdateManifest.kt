package ru.ratnext.mobile.update

import org.json.JSONObject

/**
 * Манифест обновления — маленький JSON, который приложение тянет с сервера.
 *
 * Подпись считается по «сырым» байтам файла манифеста (а не по полям после
 * разбора): приложение сначала проверяет ECDSA-подпись над телом ответа и только
 * потом разбирает JSON. Так подделать отдельное поле, не сломав подпись, нельзя.
 */
data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val notes: String,
    val channel: String,
    /** Процент устройств, которым предлагается версия: 0..100. */
    val rollout: Int,
    /** Версия ниже этой считается неподдерживаемой — обновление обязательно. */
    val minSupportedVersionCode: Int,
    val publishedAt: String,
) {
    val sizeText: String
        get() = when {
            size >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f МБ", size / 1024.0 / 1024.0)
            else -> "${(size + 1023) / 1024} КБ"
        }

    companion object {
        fun parse(text: String): UpdateManifest {
            val o = JSONObject(text)
            return UpdateManifest(
                versionCode = o.getInt("versionCode"),
                versionName = o.optString("versionName", o.getInt("versionCode").toString()),
                apkUrl = o.getString("apkUrl"),
                sha256 = o.optString("sha256", "").lowercase(),
                size = o.optLong("size", 0L),
                notes = o.optString("notes", ""),
                channel = o.optString("channel", "stable"),
                rollout = o.optInt("rollout", 100).coerceIn(0, 100),
                minSupportedVersionCode = o.optInt("minSupportedVersionCode", 0),
                publishedAt = o.optString("publishedAt", ""),
            )
        }
    }
}
