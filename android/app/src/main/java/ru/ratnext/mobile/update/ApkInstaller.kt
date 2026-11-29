package ru.ratnext.mobile.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/**
 * Скачивание APK и установка через [PackageInstaller].
 *
 * Порядок намеренно параноидальный:
 * 1) sha256 файла совпадает с манифестом;
 * 2) сертификат скачанного APK совпадает с сертификатом установленного —
 *    иначе подмена APK на хостинге превращается в подмену приложения;
 * 3) только после этого — сессия установки.
 *
 * Молча поставить APK обычное приложение не может: система покажет свой экран
 * подтверждения. Без диалога установка идёт только у device owner/DPC.
 */
object ApkInstaller {

    class VerificationException(message: String) : IOException(message)

    /** Скачивает APK в кэш и проверяет контрольную сумму. */
    fun download(context: Context, manifest: UpdateManifest, onProgress: (Int) -> Unit): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Старые загрузки не нужны: кэш и так ограничен, а файл может быть битым.
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "rat-next-${manifest.versionCode}.apk")

        val connection = (java.net.URL(manifest.apkUrl).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val total = connection.contentLengthLong.coerceAtLeast(manifest.size)
            var copied = 0L
            var lastPercent = -1
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) {
                            val percent = (copied * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }

        val digest = sha256(target)
        if (manifest.sha256.isNotBlank() && digest != manifest.sha256.lowercase(Locale.US)) {
            target.delete()
            throw VerificationException("контрольная сумма не совпала")
        }
        return target
    }

    /** Установленный сертификат подписи приложения (SHA-256, hex). */
    fun installedCertificate(context: Context): String? {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            signingFlags(),
        )
        val signer = signingSigners(info)?.firstOrNull() ?: return null
        return sha256(signer.toByteArray())
    }

    /** Сертификат подписи APK-файла без установки. */
    fun fileCertificate(context: Context, apk: File): String? {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, signingFlags()) ?: return null
        val signer = signingSigners(info)?.firstOrNull() ?: return null
        return sha256(signer.toByteArray())
    }

    /** Открывает сессию установки; результат придёт в [InstallResultReceiver]. */
    fun install(context: Context, apk: File, targetVersionCode: Int) {
        // Запоминаем, что именно ставим: система убивает процесс при установке,
        // и финальный результат до получателя может не дойти — тогда об успехе
        // приложение узнает само по новому versionCode.
        context.getSharedPreferences(InstallResultReceiver.PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(InstallResultReceiver.KEY_PENDING_VERSION, targetVersionCode)
            .putLong(InstallResultReceiver.KEY_PENDING_AT, System.currentTimeMillis())
            .apply()

        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { input -> input.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(context, InstallResultReceiver::class.java)
                .setPackage(context.packageName)
                .putExtra(InstallResultReceiver.EXTRA_SESSION, sessionId)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pending.intentSender)
        }
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun signingSigners(info: android.content.pm.PackageInfo): Array<android.content.pm.Signature>? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
