package com.hulicode.feature.execution.domain
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** SSH 主机指纹的持久化存储，key 为 `host:port`。 */
interface SshHostKeyStore {
    fun get(host: String, port: Int): String?
    fun save(host: String, port: Int, fingerprint: String)
    fun remove(host: String, port: Int)
    fun entries(): Map<String, String>
}

private const val PREFS_NAME = "ssh_host_keys"

/** 基于应用私有 SharedPreferences 的实现。 */
@Singleton
class SharedPrefsSshHostKeyStore @Inject constructor(
    @ApplicationContext context: Context
) : SshHostKeyStore {
    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun key(host: String, port: Int): String = "${host.trim().lowercase().removeSurrounding("[", "]")}:$port"

    override fun get(host: String, port: Int): String? = preferences.getString(key(host, port), null)

    override fun save(host: String, port: Int, fingerprint: String) {
        preferences.edit().putString(key(host, port), fingerprint).commit()
    }

    override fun remove(host: String, port: Int) {
        preferences.edit().remove(key(host, port)).commit()
    }

    override fun entries(): Map<String, String> = preferences.all.mapNotNull { (key, value) ->
        (value as? String)?.let { key to it }
    }.toMap()
}

/**
 * 计算主机公钥的 SHA-256 指纹，形如 `SHA256:<base64>`。
 * 哈希对象是 OpenSSH wire blob（与 ssh-keygen -lf / known_hosts 一致），
 * 不是 X.509 SubjectPublicKeyInfo：此前哈希 key.encoded，用户拿
 * ssh-keygen 对照永远对不上、无法核实指纹。无法编码的类型回退旧算法。
 */
fun sshHostKeyFingerprint(key: PublicKey): String {
    val blob = openSshKeyBlob(key) ?: key.encoded
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** 旧版（X.509）指纹，仅用于存量已保存指纹的兼容升级。 */
fun legacySshHostKeyFingerprint(key: PublicKey): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(key.encoded)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

private fun openSshKeyBlob(key: PublicKey): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    fun writeString(bytes: ByteArray) {
        out.write(byteArrayOf(
            (bytes.size ushr 24).toByte(), (bytes.size ushr 16).toByte(),
            (bytes.size ushr 8).toByte(), bytes.size.toByte()
        ))
        out.write(bytes)
    }
    fun writeMpint(value: java.math.BigInteger) {
        // OpenSSH mpint：大端补码，0 编码为空串；BigInteger.toByteArray
        // 已含符号位补零，与 mpint 一致（正数最高位为 1 时自动补 0）。
        writeString(if (value.signum() == 0) ByteArray(0) else value.toByteArray())
    }
    return runCatching {
        when (key) {
            is java.security.interfaces.RSAPublicKey -> {
                writeString("ssh-rsa".toByteArray(Charsets.US_ASCII))
                writeMpint(key.publicExponent)
                writeMpint(key.modulus)
            }
            is java.security.interfaces.ECPublicKey -> {
                val fieldSize = key.params.curve.field.fieldSize
                val curveName = when (fieldSize) {
                    256 -> "nistp256"
                    384 -> "nistp384"
                    521 -> "nistp521"
                    else -> return null
                }
                writeString("ecdsa-sha2-$curveName".toByteArray(Charsets.US_ASCII))
                writeString(curveName.toByteArray(Charsets.US_ASCII))
                val coordLen = (fieldSize + 7) / 8
                fun coord(value: java.math.BigInteger): ByteArray {
                    val raw = value.toByteArray()
                    val unsigned = if (raw.size > 1 && raw[0].toInt() == 0) {
                        raw.copyOfRange(1, raw.size)
                    } else {
                        raw
                    }
                    return ByteArray(coordLen - unsigned.size) + unsigned
                }
                writeString(byteArrayOf(4) + coord(key.w.affineX) + coord(key.w.affineY))
            }
            is java.security.interfaces.DSAPublicKey -> {
                writeString("ssh-dss".toByteArray(Charsets.US_ASCII))
                writeMpint(key.params.p)
                writeMpint(key.params.q)
                writeMpint(key.params.g)
                writeMpint(key.y)
            }
            else -> {
                // Ed25519：X.509 编码尾部即 32 字节原始公钥。
                if (key.algorithm.equals("Ed25519", ignoreCase = true) &&
                    key.encoded != null && key.encoded.size >= 32
                ) {
                    writeString("ssh-ed25519".toByteArray(Charsets.US_ASCII))
                    writeString(key.encoded.copyOfRange(key.encoded.size - 32, key.encoded.size))
                } else {
                    return null
                }
            }
        }
        out.toByteArray()
    }.getOrNull()
}

/** 主机密钥需要用户确认（首次连接或已保存指纹变化）。changed=false 首次，true 指纹变化。 */
class SshHostKeyPendingException(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String,
    val changed: Boolean
) : Exception("SSH 主机密钥需要确认: $host:$port")

class SshHostKeyVerifier @Inject constructor(
    private val store: SshHostKeyStore
) : net.schmizz.sshj.transport.verification.HostKeyVerifier {
    /** 最近一次校验失败（待确认）详情；sshj 会把 verify 抛出的异常包装成 TransportException，
     *  连接层无法按异常类型捕获，故通过此字段传递。consumePending 读取后清空。 */
    private val pendingByHost = java.util.concurrent.ConcurrentHashMap<String, SshHostKeyPendingException>()
    @Volatile private var lastPendingKey: String? = null
    private fun pkey(host: String, port: Int) = "${host.trim().lowercase()}:$port"
    fun consumePending(): SshHostKeyPendingException? {
        val k = lastPendingKey ?: return null
        return pendingByHost.remove(k)
    }
    fun consumePending(host: String, port: Int): SshHostKeyPendingException? = pendingByHost.remove(pkey(host, port))
    fun peekPending(): SshHostKeyPendingException? = lastPendingKey?.let { pendingByHost[it] }
    fun peekPending(host: String, port: Int): SshHostKeyPendingException? = pendingByHost[pkey(host, port)]

    override fun findExistingAlgorithms(hostname: String, port: Int): MutableList<String> = mutableListOf()

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val fingerprint = sshHostKeyFingerprint(key)
        val saved = store.get(hostname, port)
        if (saved == null) {
            val e = SshHostKeyPendingException(hostname, port, key.algorithm, fingerprint, changed = false)
            pendingByHost[pkey(hostname, port)] = e; lastPendingKey = pkey(hostname, port)
            throw e
        }
        if (saved == legacySshHostKeyFingerprint(key) && saved != fingerprint) {
            // 存量旧算法指纹命中同一把钥匙：静默升级为 OpenSSH 指纹，
            // 不逼老用户重新确认同一台服务器。
            store.save(hostname, port, fingerprint)
            return true
        }
        if (saved != fingerprint) {
            val e = SshHostKeyPendingException(hostname, port, key.algorithm, fingerprint, changed = true)
            pendingByHost[pkey(hostname, port)] = e; lastPendingKey = pkey(hostname, port)
            throw e
        }
        return true
    }
}
