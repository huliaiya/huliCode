package com.hulicode.feature.backup.domain

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 备份解密/格式校验异常基类。 */
open class BackupDecryptionException(
    message: String? = null,
    cause: Throwable? = null
) : IllegalArgumentException(message ?: "备份解密失败", cause)

/** 口令不正确（v3 由 key-check 判定）。[legacyAmbiguous] 表示旧格式无法区分口令错误与文件损坏。 */
open class BackupWrongPasswordException(
    val legacyAmbiguous: Boolean = false,
    cause: Throwable? = null,
    message: String? = null
) : BackupDecryptionException(
    message ?: if (legacyAmbiguous) "备份口令不正确，或文件已损坏（旧版备份格式无法区分）"
    else "备份口令不正确",
    cause
)

/** 加密备份未提供口令：与口令错误同走重试入口，但提示须区分。 */
class BackupPasswordRequiredException :
    BackupWrongPasswordException(message = "这是加密备份，请输入导出口令")

/** 文件损坏：key-check 通过后块解密失败、明文校验和/长度不符、或文件被截断。 */
class BackupCorruptedException(cause: Throwable? = null) :
    BackupDecryptionException("备份文件已损坏", cause)

/** 加密备份格式版本或 KDF/数据库结构版本高于当前支持。 */
class BackupUnsupportedVersionException(
    val version: Int,
    val reason: String = "version",
    cause: Throwable? = null
) : BackupDecryptionException("不支持的备份文件版本 v$version（$reason）", cause)

/** 不是有效的 HuliCode 备份文件。 */
class BackupNotBackupException(cause: Throwable? = null) :
    BackupDecryptionException("不是有效的 HuliCode 备份文件", cause)

/** 已映射为用户可读提示的导入异常，ViewModel 直接展示 message。 */
class BackupImportException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

/** 导出自检失败：加密备份回读校验不通过，调用方不得写出文件。 */
class BackupExportSelfCheckException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * 备份文件的对称加密：PBKDF2WithHmacSHA256 派生密钥 + 分块 AES/GCM/NoPadding。
 *
 * Android 的 AES/GCM（Conscrypt 的 OpenSSLAeadCipher）不支持流式输出：`Cipher.update` 恒返回空数组、
 * 把喂进去的数据全量攒进内部缓冲，直到 `doFinal` 才一次性产出。所以无法靠「多次 update」写出大文件——
 * 整个明文都会堆在 cipher 里。这里改为把明文切成固定大小的块，每块各自做一次独立的 AES-GCM（STREAM 结构）：
 *
 * - 整个文件只派生一把密钥（随机 salt），每块 nonce = 随机 8 字节基值 || 块序号（4 字节），保证同密钥不重用 nonce；
 * - 每块把「是否末块」写进 AAD，读端必须读到末块，防止密文被截断；块序号由 nonce 绑定，重排/换块会 tag 校验失败；
 * - 每块 doFinal 的产出有界，内存峰值与备份总大小无关。
 *
 * v3 文件头（大端）自描述参数，长度随 salt 字段变化：
 * ```
 * [0..9]   MAGIC "HULICODEBK"（ASCII，10 字节）
 * [10]     格式版本 = 3（1 字节）
 * [11]     KDF 算法标识 = 1 表示 PBKDF2WithHmacSHA256（1 字节）
 * [12..15] PBKDF2 迭代次数（4 字节无符号大端）
 * [16]     salt 长度 N（1 字节）
 * [17..]   salt（N 字节，当前写入 16）
 * [:1]     nonce 基值长度 M（1 字节，当前固定 8）
 * [...]    nonce 基值（M 字节）
 * [8]      明文长度（8 字节有符号大端，非负）
 * [32]     明文 SHA-256（32 字节）
 * [16]     key-check：HMAC-SHA256(派生密钥, 固定串 "HULICODEBK-KEYCHECK-V3") 前 16 字节
 * ```
 * v2 文件头为 [MAGIC] + 版本 2 + salt(16) + nonce 基值(8)，按旧固定迭代次数兼容；
 * 开头不带 MAGIC 的文件按更旧版「salt + IV + 单次 GCM」格式解密（[decryptLegacy]）。
 *
 * 口令统一经 [normalizePassword]（UTF-8 字符串 + Unicode NFC，不做 trim）后再派生密钥，
 * 导出与导入走同一函数。口令不落盘、不记忆。
 */
object BackupCrypto {
    /**
     * 新备份 PBKDF2 迭代次数：文件头可被离线爆破确认口令（key-check），
     * 210k 对现代 GPU 太低，提升到 OWASP 建议的 600k。v3 文件头自描述
     * 迭代次数，旧版 App（上限 1,000,000）仍可解密新备份。
     */
    internal const val DEFAULT_ITERATIONS = 600_000

    /** v2/旧格式文件头不带迭代次数，固定按导出时的 210k 兼容解密，不得随新备份提升。 */
    private const val LEGACY_ITERATIONS = 210_000
    private const val KEY_LEN_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val TAG_BYTES = GCM_TAG_BITS / 8

    /** 每块明文大小；每块独立做一次 GCM，单次 doFinal 产出有界。 */
    private const val CHUNK_SIZE = 256 * 1024

    private val MAGIC = "HULICODEBK".toByteArray(Charsets.US_ASCII)

    /** 上游 AiCode 加密备份文件头（v2 分块格式，参数与本应用 v2 相同，仅 MAGIC 与口令规范化不同）。 */
    private val UPSTREAM_MAGIC = "AICODEBK".toByteArray(Charsets.US_ASCII)
    internal const val FORMAT_VERSION = 3
    internal const val FORMAT_VERSION_V2 = 2
    private const val KDF_PBKDF2_HMAC_SHA256 = 1
    private const val NONCE_BASE_LEN = 8
    private const val SALT_MAX_LEN = 64
    private const val PLAINTEXT_HASH_LEN = 32
    private const val KEY_CHECK_LEN = 16
    private const val MIN_ITERATIONS = 100_000

    /**
     * 文件头迭代次数上限：导出固定 600k，上限留余量给未来提升；
     * 再高则恶意备份光靠文件头就能让导入端在 PBKDF2 上烧数分钟（DoS）。
     */
    private const val MAX_ITERATIONS = 1_000_000
    private val KEY_CHECK_LABEL = "HULICODEBK-KEYCHECK-V3".toByteArray(Charsets.US_ASCII)

    const val SALT_LEN = 16

    /** 旧格式的单次 GCM IV 长度；仅 [decryptLegacy] 使用。 */
    const val IV_LEN = 12

    private val random = SecureRandom()

    /** 口令规范化：统一 UTF-8 字符串 + Unicode NFC，不做 trim（避免吞掉有意输入的空格）。 */
    fun normalizePassword(password: CharArray): CharArray =
        Normalizer.normalize(String(password), Normalizer.Form.NFC).toCharArray()

    internal fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        iterations: Int = LEGACY_ITERATIONS,
        normalize: Boolean = true
    ): SecretKey {
        // 上游 AiCode 不做 NFC 规范化，兼容解密时须按原文派生，否则非 ASCII 口令对不上。
        val normalized = if (normalize) normalizePassword(password) else password.copyOf()
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val spec = PBEKeySpec(normalized, salt, iterations, KEY_LEN_BITS)
            val tmp = factory.generateSecret(spec)
            spec.clearPassword()
            return SecretKeySpec(tmp.encoded, "AES")
        } finally {
            normalized.fill('\u0000')
        }
    }

    private fun computeKeyCheck(key: SecretKey): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        return mac.doFinal(KEY_CHECK_LABEL).copyOf(KEY_CHECK_LEN)
    }

    /** 分块 nonce：随机基值（8 字节）+ 大端块序号（4 字节），共 96 位。 */
    private fun chunkNonce(nonceBase: ByteArray, index: Long): ByteArray {
        val nonce = ByteArray(nonceBase.size + 4)
        System.arraycopy(nonceBase, 0, nonce, 0, nonceBase.size)
        val o = nonceBase.size
        nonce[o] = (index ushr 24).toByte()
        nonce[o + 1] = (index ushr 16).toByte()
        nonce[o + 2] = (index ushr 8).toByte()
        nonce[o + 3] = index.toByte()
        return nonce
    }

    private fun aad(isLast: Boolean): ByteArray = byteArrayOf((if (isLast) 1 else 0).toByte())

    /**
     * 流式加密：写 v3 文件头，再把 [input] 分块加密写入 [output]。
     * 导出流程在写 tar.gz 临时文件时边写边算，传入 [totalBytes] 与 [plaintextSha256]；
     * 未提供时（如小数据直接调用）会先读完全部明文再写入同等内容，不要用于大流。
     */
    fun encryptStream(
        input: InputStream,
        output: OutputStream,
        password: CharArray,
        totalBytes: Long? = null,
        plaintextSha256: ByteArray? = null,
        onProgress: (Int) -> Unit = {}
    ) {
        val source: InputStream
        val length: Long
        val sha256: ByteArray
        if (totalBytes != null && plaintextSha256 != null) {
            source = input
            length = totalBytes
            sha256 = plaintextSha256
        } else {
            val bytes = input.readBytes()
            source = ByteArrayInputStream(bytes)
            length = bytes.size.toLong()
            val digest = MessageDigest.getInstance("SHA-256")
            sha256 = digest.digest(bytes)
        }
        require(length >= 0) { "明文长度不能为负" }
        require(sha256.size == PLAINTEXT_HASH_LEN) { "明文校验和长度必须为 $PLAINTEXT_HASH_LEN 字节" }

        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val nonceBase = ByteArray(NONCE_BASE_LEN).also { random.nextBytes(it) }
        val key = deriveKey(password, salt, DEFAULT_ITERATIONS)
        val keyCheck = computeKeyCheck(key)

        output.write(MAGIC)
        output.write(FORMAT_VERSION)
        output.write(KDF_PBKDF2_HMAC_SHA256)
        writeInt(output, DEFAULT_ITERATIONS)
        output.write(salt.size)
        output.write(salt)
        output.write(nonceBase.size)
        output.write(nonceBase)
        writeLong(output, length)
        output.write(sha256)
        output.write(keyCheck)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val buffer = ByteArray(CHUNK_SIZE)
        var pending = -1
        var index = 0L
        var processed = 0L
        while (true) {
            var n = 0
            if (pending >= 0) {
                buffer[0] = pending.toByte()
                pending = -1
                n = 1
            }
            n += readUpTo(source, buffer, n, CHUNK_SIZE - n)

            // 读满一整块时需预读 1 字节才能判断是否末块，多出的字节留到下一块开头
            val isLast: Boolean
            if (n < CHUNK_SIZE) {
                isLast = true
            } else {
                val b = source.read()
                if (b < 0) isLast = true else { pending = b; isLast = false }
            }

            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, chunkNonce(nonceBase, index)))
            cipher.updateAAD(aad(isLast))
            val chunk = cipher.doFinal(buffer, 0, n)
            output.write(if (isLast) 1 else 0)
            writeInt(output, chunk.size)
            output.write(chunk)
            processed += n
            if (length > 0) {
                onProgress(((processed.toDouble() / length) * 100).toInt().coerceIn(0, 99))
            }

            if (isLast) break
            index++
            check(index <= 0xFFFFFFFFL) { "备份文件过大，超出加密格式支持范围" }
        }
        check(processed == length) { "明文长度与声明不一致：声明 $length，实际 $processed" }
        onProgress(100)
        output.flush()
    }

    /** 文件头分类：明文 gzip / 带 MAGIC 的加密备份（本应用或上游）/ 未知（旧格式加密或非备份）。 */
    enum class HeaderKind { PLAIN_GZIP, ENCRYPTED, UNKNOWN }

    fun sniffHeader(prefix: ByteArray): HeaderKind {
        if (prefix.size >= 2 &&
            prefix[0] == 0x1F.toByte() && prefix[1] == 0x8B.toByte()
        ) return HeaderKind.PLAIN_GZIP
        if (startsWith(prefix, MAGIC) || startsWith(prefix, UPSTREAM_MAGIC)) {
            return HeaderKind.ENCRYPTED
        }
        return HeaderKind.UNKNOWN
    }

    private fun startsWith(prefix: ByteArray, magic: ByteArray): Boolean {
        if (prefix.size < magic.size) return false
        for (i in magic.indices) if (prefix[i] != magic[i]) return false
        return true
    }

    /** 流式解密：v3/v2 文件按文件头参数解密，其余按旧格式（单次 GCM）兼容解密。 */
    fun decryptStream(input: InputStream, output: OutputStream, password: CharArray) {
        val prefix = ByteArray(MAGIC.size + 1)
        val read = readUpTo(input, prefix, 0, prefix.size)
        if (read < prefix.size) {
            throw BackupNotBackupException()
        }
        if (startsWith(prefix, UPSTREAM_MAGIC)) {
            // 上游 v2：MAGIC(8) + 版本(1) + salt(16) + nonce 基值(8)；
            // prefix 已读 11 字节，其中末 2 字节是 salt 开头，传给 decryptV2 拼回。
            val version = prefix[UPSTREAM_MAGIC.size].toInt() and 0xFF
            if (version != FORMAT_VERSION_V2) {
                throw BackupUnsupportedVersionException(version)
            }
            val saltPrefix = prefix.copyOfRange(UPSTREAM_MAGIC.size + 1, prefix.size)
            decryptV2(input, output, password, saltPrefix = saltPrefix, normalize = false)
            return
        }
        for (i in MAGIC.indices) {
            if (prefix[i] != MAGIC[i]) {
                decryptLegacy(input, output, password, prefix)
                return
            }
        }
        when (val version = prefix[MAGIC.size].toInt() and 0xFF) {
            FORMAT_VERSION -> decryptV3(input, output, password)
            FORMAT_VERSION_V2 -> decryptV2(input, output, password)
            else -> throw BackupUnsupportedVersionException(version)
        }
    }

    private fun decryptV3(input: InputStream, output: OutputStream, password: CharArray) {
        val kdfId = readByteOrCorrupt(input)
        if (kdfId != KDF_PBKDF2_HMAC_SHA256) {
            throw BackupUnsupportedVersionException(FORMAT_VERSION, reason = "kdf:$kdfId")
        }
        val iterations = readIntOrCorrupt(input)
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw BackupCorruptedException()
        val saltLen = readByteOrCorrupt(input)
        if (saltLen !in 16..SALT_MAX_LEN) throw BackupCorruptedException()
        val salt = readBytesOrCorrupt(input, saltLen)
        val nonceBaseLen = readByteOrCorrupt(input)
        if (nonceBaseLen != NONCE_BASE_LEN) throw BackupCorruptedException()
        val nonceBase = readBytesOrCorrupt(input, nonceBaseLen)
        val plaintextLength = readLongOrCorrupt(input)
        if (plaintextLength < 0) throw BackupCorruptedException()
        val expectedSha256 = readBytesOrCorrupt(input, PLAINTEXT_HASH_LEN)
        val expectedKeyCheck = readBytesOrCorrupt(input, KEY_CHECK_LEN)

        val key = deriveKey(password, salt, iterations)
        if (!MessageDigest.isEqual(computeKeyCheck(key), expectedKeyCheck)) {
            throw BackupWrongPasswordException(legacyAmbiguous = false)
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val digest = MessageDigest.getInstance("SHA-256")
        var index = 0L
        var total = 0L
        while (true) {
            val flag = input.read()
            if (flag < 0) throw BackupCorruptedException()
            if (flag != 0 && flag != 1) throw BackupCorruptedException()
            val len = readIntOrCorrupt(input)
            if (len < TAG_BYTES || len > CHUNK_SIZE + TAG_BYTES) throw BackupCorruptedException()
            val chunk = readBytesOrCorrupt(input, len)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, chunkNonce(nonceBase, index)))
            cipher.updateAAD(aad(flag == 1))
            val plain = try {
                cipher.doFinal(chunk)
            } catch (e: GeneralSecurityException) {
                throw BackupCorruptedException(e)
            }
            total += plain.size
            if (total > plaintextLength) throw BackupCorruptedException()
            digest.update(plain)
            output.write(plain)
            if (flag == 1) break
            index++
            if (index > 0xFFFFFFFFL) throw BackupCorruptedException()
        }
        if (total != plaintextLength) throw BackupCorruptedException()
        if (!MessageDigest.isEqual(digest.digest(), expectedSha256)) throw BackupCorruptedException()
        if (input.read() >= 0) throw BackupCorruptedException()
        output.flush()
    }

    private fun decryptV2(
        input: InputStream,
        output: OutputStream,
        password: CharArray,
        saltPrefix: ByteArray = ByteArray(0),
        normalize: Boolean = true
    ) {
        val salt = saltPrefix + readBytesOrCorrupt(input, SALT_LEN - saltPrefix.size)
        val nonceBase = readBytesOrCorrupt(input, NONCE_BASE_LEN)
        val key = deriveKey(password, salt, LEGACY_ITERATIONS, normalize = normalize)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        var index = 0L
        while (true) {
            val flag = input.read()
            if (flag < 0) throw BackupCorruptedException()
            if (flag != 0 && flag != 1) throw BackupCorruptedException()
            val len = readIntOrCorrupt(input)
            if (len < TAG_BYTES || len > CHUNK_SIZE + TAG_BYTES) throw BackupCorruptedException()
            val chunk = readBytesOrCorrupt(input, len)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, chunkNonce(nonceBase, index)))
            cipher.updateAAD(aad(flag == 1))
            val plain = try {
                cipher.doFinal(chunk)
            } catch (e: GeneralSecurityException) {
                // v2 无 key-check：解 GCM 失败无法区分口令错误与密文损坏，给兼容文案。
                throw BackupWrongPasswordException(legacyAmbiguous = true, cause = e)
            }
            output.write(plain)
            if (flag == 1) break
            index++
            if (index > 0xFFFFFFFFL) throw BackupCorruptedException()
        }
        output.flush()
    }

    /**
     * 旧格式：salt + IV + 单次 AES-GCM。仅用于兼容旧版导出的加密备份。
     *
     * 不能走 JCE `Cipher.update`：Android 的 AES/GCM 把全部输入攒在内部缓冲、
     * doFinal 一次性产出，大备份直接 OOM。改用 BouncyCastle 的 GCMBlockCipher
     * 真流式解密，内存峰值与文件大小无关；tag 在 doFinal 校验，失败抛错，
     * 调用方丢弃已写的临时文件。
     */
    private fun decryptLegacy(input: InputStream, output: OutputStream, password: CharArray, header: ByteArray) {
        val salt = ByteArray(SALT_LEN)
        val fromHeader = minOf(header.size, SALT_LEN)
        System.arraycopy(header, 0, salt, 0, fromHeader)
        if (fromHeader < SALT_LEN) readIntoOrCorrupt(input, salt, fromHeader, SALT_LEN - fromHeader)
        val iv = readBytesOrCorrupt(input, IV_LEN)
        val key = deriveKey(password, salt)
        val cipher = org.bouncycastle.crypto.modes.GCMBlockCipher.newInstance(
            org.bouncycastle.crypto.engines.AESEngine.newInstance()
        )
        cipher.init(
            false,
            org.bouncycastle.crypto.params.AEADParameters(
                org.bouncycastle.crypto.params.KeyParameter(key.encoded),
                GCM_TAG_BITS,
                iv
            )
        )
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        try {
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > BackupSecurity.MAX_PREPARED_BYTES + TAG_BYTES) {
                    throw BackupCorruptedException()
                }
                val out = ByteArray(cipher.getOutputSize(n))
                val written = cipher.processBytes(buffer, 0, n, out, 0)
                if (written > 0) output.write(out, 0, written)
            }
            val tail = ByteArray(cipher.getOutputSize(0))
            val written = cipher.doFinal(tail, 0)
            if (written > 0) output.write(tail, 0, written)
        } catch (e: BackupCorruptedException) {
            throw e
        } catch (e: Exception) {
            // BC 的 InvalidCipherTextException 等：旧格式无法区分口令错误与损坏。
            throw BackupWrongPasswordException(legacyAmbiguous = true, cause = e)
        }
        output.flush()
    }

    /**
     * 导出自检：用同一口令完整解密 [encryptedInput] 并核对明文长度与 SHA-256。
     * 校验不通过抛 [BackupCorruptedException]，口令不匹配抛 [BackupWrongPasswordException]。
     */
    fun verifyEncryptedBackup(
        encryptedInput: InputStream,
        password: CharArray,
        expectedPlaintextLength: Long,
        expectedPlaintextSha256: ByteArray
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val sink = object : OutputStream() {
            override fun write(b: Int) {
                digest.update(b.toByte())
                total++
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                digest.update(b, off, len)
                total += len
            }
        }
        decryptStream(encryptedInput, sink, password)
        if (total != expectedPlaintextLength || !MessageDigest.isEqual(digest.digest(), expectedPlaintextSha256)) {
            throw BackupCorruptedException()
        }
    }

    private fun writeInt(output: OutputStream, value: Int) {
        output.write(value ushr 24)
        output.write(value ushr 16)
        output.write(value ushr 8)
        output.write(value)
    }

    private fun writeLong(output: OutputStream, value: Long) {
        for (shift in 56 downTo 0 step 8) {
            output.write((value ushr shift).toInt() and 0xFF)
        }
    }

    private fun readByteOrCorrupt(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw BackupCorruptedException()
        return b
    }

    private fun readIntOrCorrupt(input: InputStream): Int {
        val b0 = input.read()
        val b1 = input.read()
        val b2 = input.read()
        val b3 = input.read()
        if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) throw BackupCorruptedException()
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun readLongOrCorrupt(input: InputStream): Long {
        var value = 0L
        repeat(8) {
            val b = input.read()
            if (b < 0) throw BackupCorruptedException()
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    private fun readBytesOrCorrupt(input: InputStream, len: Int): ByteArray {
        val result = ByteArray(len)
        readIntoOrCorrupt(input, result, 0, len)
        return result
    }

    private fun readIntoOrCorrupt(input: InputStream, buffer: ByteArray, offset: Int, len: Int) {
        var read = 0
        while (read < len) {
            val n = input.read(buffer, offset + read, len - read)
            if (n < 0) throw BackupCorruptedException()
            read += n
        }
    }

    /** 尽量读满 [len] 字节，只有流结束时才会少于 [len]。 */
    private fun readUpTo(input: InputStream, buffer: ByteArray, offset: Int, len: Int): Int {
        var total = 0
        while (total < len) {
            val n = input.read(buffer, offset + total, len - total)
            if (n < 0) break
            total += n
        }
        return total
    }
}
