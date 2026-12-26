package com.hulicode.feature.credentials.domain.model

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Base64

/** 生成 RSA 密钥对并输出 PKCS#8 私钥 PEM 与 OpenSSH 公钥字符串。 */
object SshKeyGenerator {
    private const val KEY_SIZE = 3072
    private const val EXPONENT = 65537

    fun generate(): Pair<String, String> {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(RSAKeyGenParameterSpec(KEY_SIZE, BigInteger.valueOf(EXPONENT.toLong())))
        val pair = generator.generateKeyPair()
        val privatePem = buildString {
            appendLine("-----BEGIN PRIVATE KEY-----")
            val encoded = Base64.getEncoder().encodeToString(pair.private.encoded)
            encoded.chunked(64).forEach { appendLine(it) }
            append("-----END PRIVATE KEY-----")
        }
        val publicKey = pair.public as? RSAPublicKey
            ?: error("Unexpected public key type")
        val wire = ByteArrayOutputStreamCompat()
        writeString(wire, "ssh-rsa")
        writeMpint(wire, publicKey.publicExponent.toByteArray())
        writeMpint(wire, publicKey.modulus.toByteArray())
        val publicOpenSsh = "ssh-rsa " + Base64.getEncoder().encodeToString(wire.toByteArray())
        return privatePem to publicOpenSsh
    }

    private class ByteArrayOutputStreamCompat {
        private val out = java.io.ByteArrayOutputStream()
        fun write(bytes: ByteArray) = out.write(bytes)
        fun writeByte(b: Int) = out.write(b)
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private fun writeString(out: ByteArrayOutputStreamCompat, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        writeUint(out, bytes.size)
        out.write(bytes)
    }

    private fun writeMpint(out: ByteArrayOutputStreamCompat, raw: ByteArray) {
        var bytes = raw
        if (bytes.isNotEmpty() && bytes[0] == 0.toByte() && bytes.size > 1) bytes = bytes.copyOfRange(1, bytes.size)
        val needsPad = bytes.isNotEmpty() && (bytes[0].toInt() and 0x80) != 0
        writeUint(out, bytes.size + if (needsPad) 1 else 0)
        if (needsPad) out.writeByte(0)
        out.write(bytes)
    }

    private fun writeUint(out: ByteArrayOutputStreamCompat, value: Int) {
        out.writeByte((value ushr 24) and 0xff)
        out.writeByte((value ushr 16) and 0xff)
        out.writeByte((value ushr 8) and 0xff)
        out.writeByte(value and 0xff)
    }
}
