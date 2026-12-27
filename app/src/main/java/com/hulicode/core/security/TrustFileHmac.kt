package com.hulicode.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.hulicode.core.util.FileLogger
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 信任记录文件的 HMAC 信封：`{"v":2,"payload":"<原 JSON>","hmac":"<base64>"}`。
 *
 * 信任记录（MCP 项目信任、权限项目信任）决定「仓库自带的配置能否自动
 * 执行」，此前是无签名明文 JSON：迁移前放在容器绑定目录里，容器进程
 * 可直接改写给自己授权，迁入私有目录后仍被原样信任。现在写入一律
 * 用 Android Keystore 里的 HMAC 密钥签名，读取验签失败（含旧版无签名
 * 格式、迁移进来的存量记录）一律按「无信任」处理——旧信任作废，
 * 用户需在设置里重新确认一次，换取存量篡改不再生效。
 * Keystore 不可用时 [wrap] 返回 null，调用方不得退化写无签名文件
 * （信任不落盘，下次仍需确认，fail-closed）。
 */
object TrustFileHmac {
    private const val TAG = "TrustFileHmac"
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "hulicode_trust_hmac_v1"
    private const val ALGORITHM = "HmacSHA256"
    private const val VERSION = 2

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    /** 签名并封装 [payloadJson]；Keystore 不可用返回 null（禁止无签名落盘）。 */
    fun wrap(payloadJson: String): String? = runCatching {
        val mac = macWithKeystoreKey(payloadJson.toByteArray(Charsets.UTF_8))
        envelope(payloadJson, mac)
    }.onFailure {
        FileLogger.w(TAG, "信任记录签名失败，本次不落盘: ${it.message}")
    }.getOrNull()

    /** 验签并取出 payload；无签名/篡改/格式非法一律返回 null（按无信任处理）。 */
    fun unwrap(raw: String): String? {
        val parsed = parseEnvelope(raw) ?: return null
        val expected = runCatching {
            macWithKeystoreKey(parsed.first.toByteArray(Charsets.UTF_8))
        }.getOrNull() ?: return null
        return if (MessageDigest.isEqual(expected, parsed.second)) parsed.first else null
    }

    // ── 纯函数部分（单测以固定密钥覆盖信封与篡改判定） ──

    internal fun wrapWithKey(payloadJson: String, key: ByteArray): String =
        envelope(payloadJson, macWithRawKey(payloadJson.toByteArray(Charsets.UTF_8), key))

    internal fun unwrapWithKey(raw: String, key: ByteArray): String? {
        val parsed = parseEnvelope(raw) ?: return null
        val expected = macWithRawKey(parsed.first.toByteArray(Charsets.UTF_8), key)
        return if (MessageDigest.isEqual(expected, parsed.second)) parsed.first else null
    }

    private fun envelope(payloadJson: String, mac: ByteArray): String =
        JsonObject(
            mapOf(
                "v" to JsonPrimitive(VERSION),
                "payload" to JsonPrimitive(payloadJson),
                "hmac" to JsonPrimitive(Base64.getEncoder().encodeToString(mac))
            )
        ).toString()

    /** 解析信封返回 (payload, macBytes)；旧版无签名 JSON 在此被拒绝。 */
    private fun parseEnvelope(raw: String): Pair<String, ByteArray>? {
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }
            .getOrNull() ?: return null
        if (root["v"]?.jsonPrimitive?.intOrNull != VERSION) return null
        val payload = root["payload"]?.jsonPrimitive?.contentOrNull ?: return null
        val macText = root["hmac"]?.jsonPrimitive?.contentOrNull ?: return null
        val mac = runCatching { Base64.getDecoder().decode(macText) }.getOrNull()
            ?: return null
        if (mac.size != 32) return null
        return payload to mac
    }

    private fun macWithRawKey(data: ByteArray, key: ByteArray): ByteArray =
        Mac.getInstance(ALGORITHM).apply {
            init(SecretKeySpec(key, ALGORITHM))
        }.doFinal(data)

    private fun macWithKeystoreKey(data: ByteArray): ByteArray =
        Mac.getInstance(ALGORITHM).apply { init(secretKey()) }.doFinal(data)

    private fun secretKey(): SecretKey = synchronized(lock) {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: run {
            val generator = KeyGenerator.getInstance(ALGORITHM, PROVIDER)
            generator.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                ).build()
            )
            generator.generateKey()
        }
    }
}
