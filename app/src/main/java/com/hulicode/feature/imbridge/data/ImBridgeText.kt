package com.hulicode.feature.imbridge.data

import com.hulicode.feature.imbridge.domain.AttachmentKind

/** 把 Markdown 转成 QQ / 微信可读的纯文本。 */
fun toPlainText(markdown: String): String {
    val lines = markdown.replace("\r\n", "\n").split('\n')
    val out = mutableListOf<String>()
    var inCode = false
    for (line in lines) {
        if (line.trimStart().startsWith("```")) {
            inCode = !inCode
            continue
        }
        if (inCode) {
            out += line
            continue
        }
        var text = line
        text = text.replace(Regex("!\\[([^]]*)]\\([^)]*\\)"), "$1")
        text = text.replace(Regex("\\[([^]]+)]\\(([^)]+)\\)"), "$1 ($2)")
        text = text.replace(Regex("`([^`]+)`"), "$1")
        text = text.replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
        text = text.replace(Regex("__([^_]+)__"), "$1")
        text = text.replace(Regex("(?<![*])\\*([^*]+)\\*(?![*])"), "$1")
        text = text.replace(Regex("^#{1,6}\\s+"), "")
        text = text.replace(Regex("^\\s*>\\s?"), "")
        text = text.replace(Regex("^\\s*[-*+]\\s+"), "· ")
        if (text.trimStart().startsWith("|") && text.trimEnd().endsWith("|")) {
            val cells = text.trim().trim('|').split('|').map { it.trim() }
            if (cells.all { it.matches(Regex(":?-{2,}:?")) }) continue
            text = cells.joinToString("　")
        }
        out += text.trimEnd()
    }
    return out.joinToString("\n").replace(Regex("\\n{3,}"), "\n\n").trim()
}

/** 按最大长度切分，尽量在段落或换行处断开。 */
fun splitForIm(text: String, maxChars: Int): List<String> {
    val limit = maxChars.coerceAtLeast(200)
    if (text.length <= limit) return if (text.isEmpty()) emptyList() else listOf(text)
    val chunks = mutableListOf<String>()
    var rest = text
    while (rest.length > limit) {
        var cut = rest.lastIndexOf("\n\n", limit)
        if (cut < limit * 0.5) cut = rest.lastIndexOf('\n', limit)
        if (cut < limit * 0.5) cut = limit
        chunks += rest.substring(0, cut).trimEnd()
        rest = rest.substring(cut).trimStart()
    }
    if (rest.isNotEmpty()) chunks += rest
    return chunks.filter { it.isNotEmpty() }
}

/** 取最早的段落/句末边界；内容不足时返回空串表示暂不发送。 */
fun cutAtBoundary(text: String, minChars: Int = 1): String {
    val marks = listOf("\n\n", "\n", "。", "！", "？", "；", ". ", "! ", "? ")
    val ends = sortedSetOf<Int>()
    for (mark in marks) {
        var index = text.indexOf(mark)
        while (index >= 0) {
            ends += index + mark.length
            index = text.indexOf(mark, index + mark.length)
        }
    }
    for (end in ends) {
        val slice = text.substring(0, end)
        if (slice.trim().length >= minChars.coerceAtLeast(1)) return slice
    }
    return ""
}

fun safeAttachmentName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base.replace(Regex("[^\\w.\\-()\\u4e00-\\u9fa5]"), "_").take(80)
    return cleaned.ifBlank { "file" }
}

fun uniqueAttachmentName(name: String): String {
    val stamp = System.currentTimeMillis().toString(36)
    val dot = name.lastIndexOf('.')
    return if (dot <= 0) "$name-$stamp" else "${name.substring(0, dot)}-$stamp${name.substring(dot)}"
}

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "m4v", "3gp", "webm", "mkv", "avi", "flv", "ts")

/** 根据文件名与 MIME 判断附件类型；未知类型按文件发送。 */
fun attachmentKindFor(name: String, mimeType: String? = null): AttachmentKind {
    val mime = mimeType.orEmpty().lowercase()
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        mime.startsWith("image/") || ext in IMAGE_EXTENSIONS -> AttachmentKind.IMAGE
        mime.startsWith("video/") || ext in VIDEO_EXTENSIONS -> AttachmentKind.VIDEO
        else -> AttachmentKind.FILE
    }
}

fun buildAttachmentPrompt(text: String, saved: List<Triple<String, AttachmentKind, String>>): String {
    if (saved.isEmpty()) return text
    val lines = saved.map { (relPath, kind, name) ->
        val label = when (kind) {
            AttachmentKind.IMAGE -> "图片"
            AttachmentKind.VIDEO -> "视频"
            AttachmentKind.FILE -> "文件"
        }
        "@$relPath（$label $name）"
    }
    val intro = text.trim().ifEmpty { "看一下我发的内容" }
    return "$intro\n\n${lines.joinToString("\n")}"
}
