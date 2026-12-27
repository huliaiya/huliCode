package com.hulicode.feature.editor.domain

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 文本文件的字符编码检测：把「字节 → 字符串」的编码歧义收敛到单一实现，
 * 供编辑器读文件、Git diff 读工作区文件统一使用。
 *
 * 检测规则（按优先级）：
 * 1. 带 UTF-8 / UTF-16 BOM → 按 BOM 解码（并剥掉 BOM）；
 * 2. 否则严格 UTF-8 解码（[CodingErrorAction.REPORT]）成功 → UTF-8；
 * 3. 仍失败 → 按 GBK 解码（GBK 是常见的中文 Windows 传统编码，覆盖绝大多数乱码场景）。
 *
 * 写侧约定：读入时记住检测到的 [FileEncoding.charset]，保存时用同一编码写回，
 * 避免「GBK 文件被静默转成 UTF-8」破坏原文件。
 */
enum class FileEncoding(val charset: Charset, val bom: ByteArray?) {
    UTF_8(Charsets.UTF_8, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())),
    UTF_16_LE(Charsets.UTF_16LE, byteArrayOf(0xFF.toByte(), 0xFE.toByte())),
    UTF_16_BE(Charsets.UTF_16BE, byteArrayOf(0xFE.toByte(), 0xFF.toByte())),
    GBK(Charset.forName("GBK"), null),
    // GBK 严格解码也失败时的无损兜底：ISO-8859-1 字节与字符一一对应，
    // 打开再保存不会把原字节写成替换字符（Latin-1 等单字节编码可完整往返）。
    LATIN_1(Charset.forName("ISO-8859-1"), null);

    /** 展示名，供状态栏等 UI 显示。 */
    val displayName: String
        get() = when (this) {
            UTF_8 -> "UTF-8"
            UTF_16_LE -> "UTF-16 LE"
            UTF_16_BE -> "UTF-16 BE"
            GBK -> "GBK"
            LATIN_1 -> "ISO-8859-1"
        }

    companion object {
        /**
         * 检测字节流编码并解码为字符串。空输入返回 UTF-8 空串。
         */
        fun decode(bytes: ByteArray): DecodedText {
            if (bytes.isEmpty()) return DecodedText("", UTF_8)
            val withBom = bytes.mapBom()?.let { (enc, rest) -> enc to rest }
            val (enc, body) = withBom ?: (detectBomless(bytes) to bytes)
            val text = String(body, enc.charset)
            return DecodedText(text, enc)
        }

        private fun ByteArray.mapBom(): Pair<FileEncoding, ByteArray>? {
            for (enc in entries) {
                val bom = enc.bom ?: continue
                if (size >= bom.size && bom.indices.all { this[it] == bom[it] }) {
                    return enc to copyOfRange(bom.size, size)
                }
            }
            return null
        }

        // 无 BOM 时：先认 UTF-16 的 NUL 分布特征，再严格 UTF-8，再严格 GBK，
        // 都失败才落到无损的 ISO-8859-1，绝不有损解码后写回替换字符。
        private fun detectBomless(bytes: ByteArray): FileEncoding {
            utf16WithoutBom(bytes)?.let { return it }
            if (decodesStrictly(bytes, Charsets.UTF_8)) return UTF_8
            if (decodesStrictly(bytes, GBK.charset)) return GBK
            return LATIN_1
        }

        private fun decodesStrictly(bytes: ByteArray, charset: Charset): Boolean {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return try {
                decoder.decode(ByteBuffer.wrap(bytes))
                true
            } catch (e: CharacterCodingException) {
                false
            }
        }

        // 无 BOM 的 UTF-16：ASCII 占比高时一半字节是 NUL 且集中在奇数位（LE）
        // 或偶数位（BE）。供编辑器二进制嗅探放行这类文本。
        fun looksLikeUtf16WithoutBom(bytes: ByteArray): Boolean = utf16WithoutBom(bytes) != null

        private fun utf16WithoutBom(bytes: ByteArray): FileEncoding? {
            val limit = minOf(bytes.size, 8000)
            if (limit < 4) return null
            var nulEven = 0
            var nulOdd = 0
            var pairs = 0
            var i = 0
            while (i + 1 < limit) {
                if (bytes[i].toInt() == 0) nulEven++
                if (bytes[i + 1].toInt() == 0) nulOdd++
                pairs++
                i += 2
            }
            if (pairs == 0) return null
            // 一侧 NUL 占比过半、另一侧近乎没有，才判定为 UTF-16，避免误认二进制。
            return when {
                nulOdd * 2 > pairs && nulEven * 20 < pairs -> UTF_16_LE
                nulEven * 2 > pairs && nulOdd * 20 < pairs -> UTF_16_BE
                else -> null
            }
        }
    }
}

/** 解码结果：字符串 + 检测到的编码（写回时用）。 */
data class DecodedText(val text: String, val encoding: FileEncoding)
