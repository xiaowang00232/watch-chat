// 共享模块：手机端与手表端共用
package com.watchchat.app.data.sync

import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 跨设备同步专用 AES-GCM 加解密。
 *
 * 与 ApiKeyCipher 不同：这里的密钥由固定种子派生，手机端与手表端内置相同密钥，
 * 因此两端可以互相加解密（Keystore 密钥设备私有，无法跨设备解密）。
 * 安全性依赖预共享密钥 + 载荷防重放（timestamp / nonce），见 SyncPayload。
 */
object AesCryptoUtil {

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    /** 预共享密钥种子：两端必须一致。 */
    private const val SYNC_KEY_SEED = "WatchChat::Sync::v1::2026"

    private val secretKey by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(SYNC_KEY_SEED.toByteArray(StandardCharsets.UTF_8))
        SecretKeySpec(digest, "AES")
    }

    fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    fun decrypt(stored: String): String? {
        return try {
            val parts = stored.split(":")
            if (parts.size != 2) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey,
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
