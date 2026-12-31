package com.vray.vpn.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object NativeKeyVault {
    init {
        System.loadLibrary("secret_vault")
    }

    private external fun getDecryptionKeyBytes(apkSignatureHash: Int): ByteArray

    /** The APK signing certificate cannot change during the process
     *  lifetime, so the PackageManager IPC in getApkSigningCertHash
     *  only needs to run once (it was previously repeated on every
     *  sync attempt). */
    @Volatile
    private var cachedCertHash: Int? = null

    fun decryptApiEnvelope(context: Context, ivBase64: String, payloadBase64: String): String {
        val certHash = getApkSigningCertHash(context)
        val rawKey = getDecryptionKeyBytes(certHash)
        try {
            val iv = Base64.decode(ivBase64, Base64.DEFAULT)
            val cipherBytes = Base64.decode(payloadBase64, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(rawKey, "AES"), GCMParameterSpec(128, iv))
            return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } finally {
            rawKey.fill(0)
        }
    }

    @Suppress("DEPRECATION")
    private fun getApkSigningCertHash(context: Context): Int {
        cachedCertHash?.let { return it }
        val result = try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
            val sig = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.signingInfo?.apkContentsSigners?.firstOrNull()
            } else {
                pkgInfo.signatures?.firstOrNull()
            }
            sig?.hashCode() ?: 0
        } catch (_: Exception) {
            0
        }
        if (result != 0) cachedCertHash = result
        return result
    }
}