package com.hulicode.feature.settings.domain.model

/** 全局字体来源。SYSTEM 为默认，跟随系统字体。 */
enum class FontMode { SYSTEM, SANS_SERIF, SERIF, MONOSPACE, CUSTOM }

/** 全局字体设置：来源、自定义字体文件、字号与行高倍率。 */
data class FontSettings(
    val mode: FontMode = FontMode.SYSTEM,
    val customFontPath: String? = null,
    val customFontName: String? = null,
    val fontScale: Float = 1f,
    val lineHeightScale: Float = 1f
) {
    fun normalized(): FontSettings = copy(
        fontScale = fontScale.coerceIn(MIN_FONT_SCALE, MAX_FONT_SCALE),
        lineHeightScale = lineHeightScale.coerceIn(MIN_LINE_HEIGHT_SCALE, MAX_LINE_HEIGHT_SCALE),
        mode = if (mode == FontMode.CUSTOM && customFontPath.isNullOrBlank()) FontMode.SYSTEM else mode
    )

    companion object {
        const val MIN_FONT_SCALE = 0.85f
        const val MAX_FONT_SCALE = 1.3f
        const val MIN_LINE_HEIGHT_SCALE = 0.9f
        const val MAX_LINE_HEIGHT_SCALE = 1.5f
        const val MAX_FONT_FILE_BYTES = 30L * 1024 * 1024

        /** 校验字体文件头：TrueType(00 01 00 00 / true)、OpenType(OTTO)、TTC(ttcf)。 */
        fun isSupportedFontHeader(header: ByteArray): Boolean {
            if (header.size < 4) return false
            val tag = String(header, 0, 4, Charsets.US_ASCII)
            return tag == "OTTO" || tag == "true" || tag == "ttcf" ||
                (header[0].toInt() == 0 && header[1].toInt() == 1 && header[2].toInt() == 0 && header[3].toInt() == 0)
        }
    }
}
