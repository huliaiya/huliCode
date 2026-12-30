package com.hulicode.feature.editor.domain

/**
 * 编辑器可直接预览的媒体类别。图片/视频/音频/PDF 不进文本编辑器，
 * 打开时识别后走只读预览（见 MediaPreview），其余二进制仍报不支持。
 */
enum class MediaFileKind { IMAGE, VIDEO, AUDIO, PDF }

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "jfif", "jpe", "gif", "webp", "bmp", "ico",
    "heic", "heif", "avif", "tif", "tiff"
)
private val VIDEO_EXTENSIONS = setOf(
    "mp4", "m4v", "mov", "mkv", "webm", "avi", "3gp", "3gpp", "3g2",
    "ts", "mts", "m2ts", "mpg", "mpeg", "flv", "ogv", "wmv"
)
private val AUDIO_EXTENSIONS = setOf(
    "mp3", "wav", "wave", "flac", "aac", "ogg", "oga", "opus", "m4a",
    "m4b", "amr", "mid", "midi", "aif", "aiff", "wma"
)

/** 按扩展名识别；SVG 是文本，仍进编辑器编辑，不算图片预览。 */
fun mediaKindForPath(path: String): MediaFileKind? {
    val name = path.trimEnd('/').substringAfterLast('/')
    val extension = name.substringAfterLast('.', "").lowercase()
    if (extension.isEmpty() || extension == name.lowercase()) return null
    return when (extension) {
        in IMAGE_EXTENSIONS -> MediaFileKind.IMAGE
        in VIDEO_EXTENSIONS -> MediaFileKind.VIDEO
        in AUDIO_EXTENSIONS -> MediaFileKind.AUDIO
        "pdf" -> MediaFileKind.PDF
        else -> null
    }
}

/**
 * 按文件头魔数识别，扩展名缺失/写错时兜底；识别不出返回 null。
 * 只看开头 [bytes]（调用方给 32 字节即可），不读整文件。
 */
fun mediaKindForMagic(bytes: ByteArray): MediaFileKind? {
    fun startsWith(vararg values: Int): Boolean =
        bytes.size >= values.size && values.indices.all { bytes[it].toInt() and 0xFF == values[it] }

    fun asciiAt(offset: Int, text: String): Boolean =
        bytes.size >= offset + text.length &&
            text.indices.all { bytes[offset + it].toInt().toChar() == text[it] }

    return when {
        // PDF
        asciiAt(0, "%PDF-") -> MediaFileKind.PDF
        // PNG / JPEG / GIF / BMP / ICO
        startsWith(0x89, 0x50, 0x4E, 0x47) -> MediaFileKind.IMAGE
        startsWith(0xFF, 0xD8, 0xFF) -> MediaFileKind.IMAGE
        asciiAt(0, "GIF8") -> MediaFileKind.IMAGE
        asciiAt(0, "BM") -> MediaFileKind.IMAGE
        startsWith(0x00, 0x00, 0x01, 0x00) -> MediaFileKind.IMAGE
        // RIFF: WEBP 是图片，WAVE 是音频，AVI 是视频
        asciiAt(0, "RIFF") && asciiAt(8, "WEBP") -> MediaFileKind.IMAGE
        asciiAt(0, "RIFF") && asciiAt(8, "WAVE") -> MediaFileKind.AUDIO
        asciiAt(0, "RIFF") && asciiAt(8, "AVI ") -> MediaFileKind.VIDEO
        // ISO BMFF (mp4/mov/m4a/heic)：第 4 字节起 ftyp + brand
        asciiAt(4, "ftyp") -> when {
            asciiAt(8, "M4A") || asciiAt(8, "M4B") -> MediaFileKind.AUDIO
            asciiAt(8, "heic") || asciiAt(8, "heix") || asciiAt(8, "hevc") ||
                asciiAt(8, "mif1") || asciiAt(8, "avif") -> MediaFileKind.IMAGE
            else -> MediaFileKind.VIDEO
        }
        // Matroska/WebM
        startsWith(0x1A, 0x45, 0xDF, 0xA3) -> MediaFileKind.VIDEO
        // MP3: ID3 标签或帧同步；FLAC；Ogg 容器（音频为主，视频 ogv 靠扩展名先行）
        asciiAt(0, "ID3") -> MediaFileKind.AUDIO
        startsWith(0xFF, 0xFB) || startsWith(0xFF, 0xF3) || startsWith(0xFF, 0xF2) ->
            MediaFileKind.AUDIO
        asciiAt(0, "fLaC") -> MediaFileKind.AUDIO
        asciiAt(0, "OggS") -> MediaFileKind.AUDIO
        asciiAt(0, "#!AMR") -> MediaFileKind.AUDIO
        asciiAt(0, "MThd") -> MediaFileKind.AUDIO
        else -> null
    }
}

/** 扩展名优先，魔数兜底纠错：两者都有且不一致时以魔数（真实内容）为准。 */
fun detectMediaKind(path: String, head: ByteArray?): MediaFileKind? {
    val byMagic = head?.let(::mediaKindForMagic)
    return byMagic ?: mediaKindForPath(path)
}

/**
 * 按文件头魔数识别真实 MIME：扩展名与内容不符时外部应用按扩展名
 * MIME 打不开，分享/打开前优先用真实类型。识别不出返回 null。
 */
fun mediaMimeTypeForMagic(bytes: ByteArray): String? {
    fun asciiAt(offset: Int, text: String): Boolean =
        bytes.size >= offset + text.length &&
            text.indices.all { bytes[offset + it].toInt().toChar() == text[it] }
    fun startsWith(vararg values: Int): Boolean =
        bytes.size >= values.size && values.indices.all { bytes[it].toInt() and 0xFF == values[it] }
    return when {
        asciiAt(0, "%PDF-") -> "application/pdf"
        startsWith(0x89, 0x50, 0x4E, 0x47) -> "image/png"
        startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
        asciiAt(0, "GIF8") -> "image/gif"
        asciiAt(0, "BM") -> "image/bmp"
        startsWith(0x00, 0x00, 0x01, 0x00) -> "image/x-icon"
        asciiAt(0, "RIFF") && asciiAt(8, "WEBP") -> "image/webp"
        asciiAt(0, "RIFF") && asciiAt(8, "WAVE") -> "audio/wav"
        asciiAt(0, "RIFF") && asciiAt(8, "AVI ") -> "video/x-msvideo"
        asciiAt(4, "ftyp") -> when {
            asciiAt(8, "M4A") || asciiAt(8, "M4B") -> "audio/mp4"
            asciiAt(8, "heic") || asciiAt(8, "heix") || asciiAt(8, "hevc") -> "image/heic"
            asciiAt(8, "mif1") -> "image/heif"
            asciiAt(8, "avif") -> "image/avif"
            asciiAt(8, "qt  ") -> "video/quicktime"
            else -> "video/mp4"
        }
        startsWith(0x1A, 0x45, 0xDF, 0xA3) -> "video/x-matroska"
        asciiAt(0, "ID3") || startsWith(0xFF, 0xFB) -> "audio/mpeg"
        asciiAt(0, "fLaC") -> "audio/flac"
        asciiAt(0, "OggS") -> "audio/ogg"
        asciiAt(0, "#!AMR") -> "audio/amr"
        asciiAt(0, "MThd") -> "audio/midi"
        else -> null
    }
}
