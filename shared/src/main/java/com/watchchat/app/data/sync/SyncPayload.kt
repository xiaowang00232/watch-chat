// 共享模块：手机端与手表端共用
package com.watchchat.app.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.math.abs

/**
 * 同步载荷信封：AES 加密前/解密后必须是该 JSON 结构。
 * 携带 timestamp 与 nonce 用于防重放：接收端校验时间戳在有效期内（默认 60 秒）。
 */
@Serializable
data class SyncEnvelope(
    val apiKey: String,
    val timestamp: Long,
    val nonce: String
)

/** UDP 广播消息（明文，仅含发现信息，不含 API Key）。 */
@Serializable
data class SyncBroadcast(
    val ip: String,
    val port: Int,
    val timestamp: Long,
    val nonce: String
)

object SyncPayload {

    /**
     * 载荷有效期。放宽到 60 秒：手表的时钟偏差 + 广播重播窗口都要容得下；
     * 重放风险由「nonce 一次性 + 服务端 60 秒生命周期」约束。
     */
    const val MAX_AGE_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }

    fun randomNonce(): String = UUID.randomUUID().toString().replace("-", "")

    /** 生成新载荷并加密（用于蓝牙直传等无 pre-nonce 的场景）。 */
    fun encrypt(apiKey: String): String = encryptWith(apiKey, randomNonce())

    /** 用指定 nonce 生成载荷并加密（用于 HTTP 拉取，与广播 nonce 对齐）。 */
    fun encryptWith(apiKey: String, nonce: String): String =
        AesCryptoUtil.encrypt(
            json.encodeToString(
                SyncEnvelope(apiKey = apiKey, timestamp = System.currentTimeMillis(), nonce = nonce)
            )
        )

    /**
     * 解密并校验：
     * 1. AES 解密；2. JSON 格式校验；3. timestamp 在有效期内；4. nonce 匹配（可选）；5. apiKey 非空。
     */
    fun decryptAndValidate(cipher: String, expectedNonce: String? = null): Result<String> = runCatching {
        val plain = AesCryptoUtil.decrypt(cipher)
            ?: error("解密失败")
        val env = json.decodeFromString<SyncEnvelope>(plain)
        val age = abs(System.currentTimeMillis() - env.timestamp)
        check(age <= MAX_AGE_MS) { "载荷已过期（${age}ms）" }
        check(env.apiKey.isNotBlank()) { "载荷缺少 apiKey" }
        if (expectedNonce != null) {
            check(env.nonce == expectedNonce) { "nonce 不匹配，可能为重放" }
        }
        env.apiKey
    }
}
