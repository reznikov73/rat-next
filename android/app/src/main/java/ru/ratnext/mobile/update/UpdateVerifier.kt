package ru.ratnext.mobile.update

import android.util.Base64
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Проверка подписи манифеста обновления.
 *
 * Ключ — ECDSA P-256 (SHA256withECDSA): он есть на любом Android с API 26,
 * в отличие от Ed25519, и даёт компактную подпись. Публичная часть лежит
 * в BuildConfig.UPDATE_PUBKEY (файл `update-pubkey.txt` в корне android/),
 * закрытая — только на машине сборки, в репозиторий не попадает.
 */
object UpdateVerifier {

    fun verify(payload: ByteArray, signatureBase64: String, publicKeyBase64: String): Boolean {
        if (publicKeyBase64.isBlank() || signatureBase64.isBlank()) return false
        return try {
            val keyBytes = Base64.decode(publicKeyBase64, Base64.NO_WRAP)
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyBytes))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(payload)
            verifier.verify(Base64.decode(signatureBase64.trim(), Base64.NO_WRAP))
        } catch (e: Exception) {
            false
        }
    }
}
