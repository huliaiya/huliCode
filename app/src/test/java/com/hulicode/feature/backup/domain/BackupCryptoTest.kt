package com.hulicode.feature.backup.domain

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCryptoTest {

    private val password = "correct horse battery staple".toCharArray()
    private val magic = "HULICODEBK".toByteArray(Charsets.US_ASCII)

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun encrypt(plain: ByteArray, pw: CharArray = password): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCrypto.encryptStream(
            ByteArrayInputStream(plain),
            out,
            pw,
            totalBytes = plain.size.toLong(),
            plaintextSha256 = sha256(plain)
        )
        return out.toByteArray()
    }

    private fun decrypt(data: ByteArray, pw: CharArray = password): ByteArray {
        val out = ByteArrayOutputStream()
        BackupCrypto.decryptStream(ByteArrayInputStream(data), out, pw)
        return out.toByteArray()
    }

    private fun ByteArray.intAt(offset: Int): Int =
        ((this[offset].toInt() and 0xFF) shl 24) or
            ((this[offset + 1].toInt() and 0xFF) shl 16) or
            ((this[offset + 2].toInt() and 0xFF) shl 8) or
            (this[offset + 3].toInt() and 0xFF)

    private fun ByteArray.longAt(offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (this[offset + i].toLong() and 0xFF)
        return value
    }

    private fun writeInt(out: ByteArrayOutputStream, value: Int) {
        out.write(value ushr 24)
        out.write(value ushr 16)
        out.write(value ushr 8)
        out.write(value)
    }

    private fun writeLong(out: ByteArrayOutputStream, value: Long) {
        for (shift in 56 downTo 0 step 8) out.write((value ushr shift).toInt() and 0xFF)
    }

    private fun chunkNonce(nonceBase: ByteArray, index: Long): ByteArray {
        val nonce = nonceBase.copyOf(nonceBase.size + 4)
        nonce[nonceBase.size] = (index ushr 24).toByte()
        nonce[nonceBase.size + 1] = (index ushr 16).toByte()
        nonce[nonceBase.size + 2] = (index ushr 8).toByte()
        nonce[nonceBase.size + 3] = index.toByte()
        return nonce
    }

    private fun keyCheck(pw: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val key = BackupCrypto.deriveKey(pw, salt, iterations)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        return mac.doFinal("HULICODEBK-KEYCHECK-V3".toByteArray(Charsets.US_ASCII)).copyOf(16)
    }

    /** 测试辅助：按 v3 规格写入自定义迭代次数的加密文件，验证解密端读取文件头参数。 */
    private fun encryptV3WithIterations(
        plain: ByteArray,
        pw: CharArray,
        iterations: Int,
        salt: ByteArray = ByteArray(16) { (it + 3).toByte() },
        nonceBase: ByteArray = ByteArray(8) { (it + 7).toByte() }
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(magic)
        out.write(3)
        out.write(1)
        writeInt(out, iterations)
        out.write(salt.size)
        out.write(salt)
        out.write(nonceBase.size)
        out.write(nonceBase)
        writeLong(out, plain.size.toLong())
        out.write(sha256(plain))
        out.write(keyCheck(pw, salt, iterations))
        val key = BackupCrypto.deriveKey(pw, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val chunkSize = 256 * 1024
        var offset = 0
        var index = 0L
        while (true) {
            val end = minOf(offset + chunkSize, plain.size)
            val part = plain.copyOfRange(offset, end)
            val isLast = end >= plain.size
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, chunkNonce(nonceBase, index)))
            cipher.updateAAD(byteArrayOf(if (isLast) 1 else 0))
            val chunk = cipher.doFinal(part)
            out.write(if (isLast) 1 else 0)
            writeInt(out, chunk.size)
            out.write(chunk)
            if (isLast) break
            offset = end
            index++
        }
        return out.toByteArray()
    }

    /** 旧版 v2 格式：MAGIC + 版本 2 + salt(16) + nonce 基值(8) + 分块 GCM。 */
    private fun encryptV2(plain: ByteArray, pw: CharArray = password): ByteArray {
        val salt = ByteArray(BackupCrypto.SALT_LEN) { (it + 1).toByte() }
        val nonceBase = ByteArray(8) { (it + 11).toByte() }
        val out = ByteArrayOutputStream()
        out.write(magic)
        out.write(2)
        out.write(salt)
        out.write(nonceBase)
        val key = BackupCrypto.deriveKey(pw, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val chunkSize = 256 * 1024
        var offset = 0
        var index = 0L
        while (true) {
            val end = minOf(offset + chunkSize, plain.size)
            val part = plain.copyOfRange(offset, end)
            val isLast = end >= plain.size
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, chunkNonce(nonceBase, index)))
            cipher.updateAAD(byteArrayOf(if (isLast) 1 else 0))
            val chunk = cipher.doFinal(part)
            out.write(if (isLast) 1 else 0)
            writeInt(out, chunk.size)
            out.write(chunk)
            if (isLast) break
            offset = end
            index++
        }
        return out.toByteArray()
    }

    @Test
    fun encryptStream_and_decryptStream_roundTrip() {
        val plain = "HuliCode encrypted backup payload".toByteArray(Charsets.UTF_8)
        val encryptedBytes = encrypt(plain)

        assertTrue(encryptedBytes.size > BackupCrypto.SALT_LEN + BackupCrypto.IV_LEN)
        assertArrayEquals(plain, decrypt(encryptedBytes))
    }

    @Test
    fun encryptStream_writesSelfDescribingV3Header() {
        val plain = "payload-for-header".toByteArray(Charsets.UTF_8)
        val encryptedBytes = encrypt(plain)

        assertArrayEquals(magic, encryptedBytes.copyOfRange(0, magic.size))
        assertEquals(3, encryptedBytes[magic.size].toInt())
        assertEquals(1, encryptedBytes[magic.size + 1].toInt()) // PBKDF2WithHmacSHA256
        assertEquals(600_000, encryptedBytes.intAt(12))
        assertEquals(BackupCrypto.SALT_LEN, encryptedBytes[16].toInt())
        assertEquals(8, encryptedBytes[33].toInt())
        assertEquals(plain.size.toLong(), encryptedBytes.longAt(42))
        assertArrayEquals(sha256(plain), encryptedBytes.copyOfRange(50, 82))
        val salt = encryptedBytes.copyOfRange(17, 33)
        assertArrayEquals(keyCheck(password, salt, 600_000), encryptedBytes.copyOfRange(82, 98))
    }

    @Test
    fun decryptStream_usesIterationsFromHeader() {
        val plain = "custom iteration payload".toByteArray(Charsets.UTF_8)
        val pw = "iter-password".toCharArray()
        val encrypted = encryptV3WithIterations(plain, pw, iterations = 1_000)

        assertArrayEquals(plain, decrypt(encrypted, pw))
    }

    @Test
    fun decryptStream_excessiveHeaderIterations_rejectedBeforeKeyDerivation() {
        // 恶意文件头把 PBKDF2 迭代写到上限之上：必须在派生密钥前拒绝（防导入 DoS）。
        val encrypted = encrypt("payload".toByteArray(Charsets.UTF_8))
        val excessive = 1_000_001
        encrypted[12] = (excessive ushr 24).toByte()
        encrypted[13] = (excessive ushr 16).toByte()
        encrypted[14] = (excessive ushr 8).toByte()
        encrypted[15] = excessive.toByte()

        assertThrows(BackupCorruptedException::class.java) { decrypt(encrypted) }
    }

    @Test
    fun encryptStream_multiChunk_roundTrip() {
        val plain = ByteArray(700_000) { (it % 251).toByte() }

        val encryptedBytes = encrypt(plain)

        // 分块开销 = 每块 (last 1 + 长度 4 + tag 16)，远小于明文
        assertTrue(encryptedBytes.size > plain.size)
        assertTrue(encryptedBytes.size < plain.size + 1024)
        assertArrayEquals(plain, decrypt(encryptedBytes))
    }

    @Test
    fun encryptStream_emptyInput_roundTrip() {
        assertArrayEquals(ByteArray(0), decrypt(encrypt(ByteArray(0))))
    }

    @Test
    fun encryptStream_reportsProgressToCompletion() {
        val plain = ByteArray(700_000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val reports = mutableListOf<Int>()

        BackupCrypto.encryptStream(
            ByteArrayInputStream(plain),
            out,
            password,
            totalBytes = plain.size.toLong(),
            plaintextSha256 = sha256(plain),
            onProgress = { reports += it }
        )

        assertTrue(reports.isNotEmpty())
        assertEquals(100, reports.last())
        assertTrue(reports.all { it in 0..100 })
    }

    @Test
    fun decryptStream_wrongPassword_throwsWrongPasswordNotCorrupted() {
        val encryptedBytes = encrypt("encrypted payload".toByteArray(Charsets.UTF_8))

        val error = assertThrows(BackupWrongPasswordException::class.java) {
            decrypt(encryptedBytes, "wrong-password".toCharArray())
        }
        assertFalse(error.legacyAmbiguous)
    }

    @Test
    fun decryptStream_tamperedCiphertextOneByte_throwsCorrupted() {
        val encryptedBytes = encrypt("payload to be tampered".toByteArray(Charsets.UTF_8))
        val tampered = encryptedBytes.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()

        assertThrows(BackupCorruptedException::class.java) { decrypt(tampered) }
    }

    @Test
    fun decryptStream_tamperedChecksum_throwsCorrupted() {
        val encryptedBytes = encrypt("payload with checksum".toByteArray(Charsets.UTF_8))
        val tampered = encryptedBytes.copyOf()
        tampered[50] = (tampered[50].toInt() xor 0x01).toByte()

        assertThrows(BackupCorruptedException::class.java) { decrypt(tampered) }
    }

    @Test
    fun decryptStream_truncatedV3_throwsCorrupted() {
        val encryptedBytes = encrypt("payload".toByteArray(Charsets.UTF_8))
        val truncated = encryptedBytes.copyOf(encryptedBytes.size - 1)

        assertThrows(BackupCorruptedException::class.java) { decrypt(truncated) }
    }

    @Test
    fun decryptStream_unsupportedVersion_throwsUnsupported() {
        val encryptedBytes = encrypt("payload".toByteArray(Charsets.UTF_8))
        val future = encryptedBytes.copyOf()
        future[magic.size] = 4

        val error = assertThrows(BackupUnsupportedVersionException::class.java) { decrypt(future) }
        assertEquals(4, error.version)
    }

    @Test
    fun decryptStream_nonBackupData_throwsNotBackup() {
        assertThrows(BackupNotBackupException::class.java) {
            decrypt(byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun decryptStream_dataTooShortForHeader_throwsIllegalArgumentException() {
        val shortData = ByteArray(BackupCrypto.SALT_LEN + BackupCrypto.IV_LEN - 1)

        assertThrows(IllegalArgumentException::class.java) {
            decrypt(shortData)
        }
    }

    @Test
    fun decryptStream_v2Format_stillSupported() {
        val plain = "v2 encrypted payload".toByteArray(Charsets.UTF_8)
        val encrypted = encryptV2(plain, password)

        assertArrayEquals(plain, decrypt(encrypted, password))
    }

    @Test
    fun decryptStream_v2WrongPassword_throwsAmbiguousWrongPassword() {
        val encrypted = encryptV2("v2 payload".toByteArray(Charsets.UTF_8), password)

        val error = assertThrows(BackupWrongPasswordException::class.java) {
            decrypt(encrypted, "wrong-password".toCharArray())
        }
        assertTrue(error.legacyAmbiguous)
    }

    /** 旧版格式：salt + IV + 单次 GCM，应仍能解密。 */
    @Test
    fun decryptStream_legacyFormat_stillSupported() {
        val plain = "legacy encrypted payload".toByteArray(Charsets.UTF_8)
        val legacyPassword = "legacy-pw".toCharArray()
        val salt = ByteArray(BackupCrypto.SALT_LEN) { it.toByte() }
        val iv = ByteArray(BackupCrypto.IV_LEN) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            BackupCrypto.deriveKey(legacyPassword, salt),
            GCMParameterSpec(128, iv)
        )
        val legacy = salt + iv + cipher.doFinal(plain)

        assertArrayEquals(plain, decrypt(legacy, legacyPassword))
    }

    /** 旧版格式大文件：流式解密跨多个缓冲块仍正确（此前 JCE 全量缓冲会 OOM）。 */
    @Test
    fun decryptStream_legacyFormat_largePayload() {
        val plain = ByteArray(3 * 1024 * 1024 + 123) { (it % 251).toByte() }
        val legacyPassword = "legacy-pw".toCharArray()
        val salt = ByteArray(BackupCrypto.SALT_LEN) { it.toByte() }
        val iv = ByteArray(BackupCrypto.IV_LEN) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            BackupCrypto.deriveKey(legacyPassword, salt),
            GCMParameterSpec(128, iv)
        )
        val legacy = salt + iv + cipher.doFinal(plain)

        assertArrayEquals(plain, decrypt(legacy, legacyPassword))
    }

    @Test
    fun decryptStream_legacyFormat_wrongPassword_throwsAmbiguousWrongPassword() {
        val salt = ByteArray(BackupCrypto.SALT_LEN) { it.toByte() }
        val iv = ByteArray(BackupCrypto.IV_LEN) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            BackupCrypto.deriveKey("right-password".toCharArray(), salt),
            GCMParameterSpec(128, iv)
        )
        val legacy = salt + iv + cipher.doFinal("legacy payload".toByteArray(Charsets.UTF_8))

        val error = assertThrows(BackupWrongPasswordException::class.java) {
            decrypt(legacy, "wrong-password".toCharArray())
        }
        assertTrue(error.legacyAmbiguous)
    }

    @Test
    fun passwordNormalization_nfcAndNfdAreEquivalent() {
        val nfc = "caf\u00e9口令".toCharArray()
        val nfd = "cafe\u0301口令".toCharArray()

        assertArrayEquals(BackupCrypto.normalizePassword(nfc), BackupCrypto.normalizePassword(nfd))

        val plain = "normalized payload".toByteArray(Charsets.UTF_8)
        val encrypted = encrypt(plain, nfc)
        assertArrayEquals(plain, decrypt(encrypted, nfd))
    }

    @Test
    fun passwordNormalization_doesNotTrimSpaces() {
        val plain = "space payload".toByteArray(Charsets.UTF_8)
        val encrypted = encrypt(plain, " pass ".toCharArray())

        assertArrayEquals(plain, decrypt(encrypted, " pass ".toCharArray()))
        assertThrows(BackupWrongPasswordException::class.java) {
            decrypt(encrypted, "pass".toCharArray())
        }
    }

    @Test
    fun verifyEncryptedBackup_successAndFailureModes() {
        val plain = "verify-me".toByteArray(Charsets.UTF_8)
        val encrypted = encrypt(plain)
        val digest = sha256(plain)

        BackupCrypto.verifyEncryptedBackup(
            ByteArrayInputStream(encrypted), password, plain.size.toLong(), digest
        )

        assertThrows(BackupCorruptedException::class.java) {
            BackupCrypto.verifyEncryptedBackup(
                ByteArrayInputStream(encrypted), password, plain.size.toLong(),
                sha256("different".toByteArray())
            )
        }
        assertThrows(BackupCorruptedException::class.java) {
            BackupCrypto.verifyEncryptedBackup(
                ByteArrayInputStream(encrypted.copyOf(encrypted.size - 1)),
                password,
                plain.size.toLong(),
                digest
            )
        }
        assertThrows(BackupWrongPasswordException::class.java) {
            BackupCrypto.verifyEncryptedBackup(
                ByteArrayInputStream(encrypted), "wrong".toCharArray(), plain.size.toLong(), digest
            )
        }
    }
}
