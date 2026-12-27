package com.hulicode.feature.agent.domain.memory

import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 记忆文件解析/格式化。
 *
 * 安全与保真口径：
 * - 只经 [SecureFileIo] 不跟随符号链接地读文件，单文件/frontmatter 都有大小上限；
 * - YAML 只用 SafeConstructor 并限制别名/嵌套/重复键/码点数，仓库里预埋的
 *   frontmatter 不能借自定义标签/别名展开攻击宿主；
 * - description 保留完整原文（不再截断后回写丢失），截断只发生在提示词注入层；
 * - name/description 以外的 frontmatter 原始行原样保留，回写不丢手写字段；
 * - name/description 一律写成完整转义的双引号标量，任意冒号/引号/换行/控制字符/
 *   YAML 保留字（yes/null/数字形态）都能往返；
 * - 问题文件（链接/超限/坏编码/坏 frontmatter）返回带 [Memory.issue] 的占位条目
 *   而非 null，管理页可见可删，保存层据此拒绝静默覆盖。
 */
object MemoryParser {
    private const val TAG = "MemoryParser"

    /** 单个记忆文件解析上限；保存侧总长同样受此约束。 */
    const val MAX_FILE_BYTES: Long = 256L * 1024

    /** frontmatter 块上限；摘要模式只读文件前缀即可判定。 */
    const val MAX_FRONTMATTER_BYTES: Int = 32 * 1024

    private const val SUMMARY_PREFIX_BYTES: Int = MAX_FRONTMATTER_BYTES + 4096

    /** 新写入的描述上限；存量超长描述解析时完整保留，编辑保存时需缩短。 */
    const val MAX_DESCRIPTION_CHARS: Int = 10_000

    /** 新写入的正文上限（落盘总字节另受 [MAX_FILE_BYTES] 约束）。 */
    const val MAX_CONTENT_CHARS: Int = 200_000

    /** sanitize 后记忆名上限，避免超长文件名落盘失败。 */
    const val MAX_NAME_CHARS: Int = 100

    /**
     * 解析 [file]。[root] 为记忆库目录，读取不跟随 root 以下任何符号链接。
     * [includeContent] 为 false 时只读前缀解析 frontmatter（列表/提示词摘要用，
     * 正文与 revision 为空）；为 true 时全文解析并计算 revision。
     * 文件不存在返回 null；存在但有问题返回占位条目。
     */
    fun parse(
        file: File,
        scope: MemoryScope,
        root: File = file.absoluteFile.parentFile ?: file,
        includeContent: Boolean = true
    ): Memory? {
        if (Files.isSymbolicLink(file.toPath())) {
            return placeholder(file, scope, MemoryIssue.SYMLINK)
        }
        if (!file.isFile) return null
        if (file.length() > MAX_FILE_BYTES) {
            return placeholder(file, scope, MemoryIssue.OVERSIZED)
        }
        return if (includeContent) {
            val bytes = SecureFileIo.readBytesNoFollow(root, file, MAX_FILE_BYTES)
                ?: return placeholder(file, scope, unreadableIssue(file))
            parseBytes(bytes, file, scope, includeContent = true)
        } else {
            val opened = SecureFileIo.openNoFollow(root, file)
                ?: return placeholder(file, scope, unreadableIssue(file))
            if (opened.size > MAX_FILE_BYTES) {
                opened.close()
                return placeholder(file, scope, MemoryIssue.OVERSIZED)
            }
            val fileSize = opened.size
            val prefix = opened.use { input ->
                val buffer = ByteArray(SUMMARY_PREFIX_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val n = input.stream.read(buffer, total, buffer.size - total)
                    if (n < 0) break
                    total += n
                }
                buffer.copyOf(total)
            }
            parseBytes(prefix, file, scope, includeContent = false, truncated = fileSize > prefix.size)
        }
    }

    private fun unreadableIssue(file: File): MemoryIssue =
        if (Files.isSymbolicLink(file.toPath())) MemoryIssue.SYMLINK else MemoryIssue.UNREADABLE

    private fun placeholder(file: File, scope: MemoryScope, issue: MemoryIssue): Memory = Memory(
        name = normalizeName(file.nameWithoutExtension),
        description = "",
        scope = scope,
        file = file,
        content = "",
        issue = issue
    )

    private fun parseBytes(
        bytes: ByteArray,
        file: File,
        scope: MemoryScope,
        includeContent: Boolean,
        truncated: Boolean = false
    ): Memory {
        val revision = if (includeContent) sha256Hex(bytes) else ""
        // 摘要模式前缀可能截断在多字节字符中间：只对 frontmatter 闭合前的部分
        // 严格解码有意义；截断时先按闭合行定位字节范围再解码，避免误报坏编码。
        val text = decodeUtf8Strict(bytes) ?: run {
            if (!truncated) {
                return placeholder(file, scope, MemoryIssue.INVALID_ENCODING)
                    .copy(revision = revision)
            }
            // 前缀尾部不完整字符：退到最后一个换行再解码，frontmatter 在此之前已闭合
            // 才能解析；未闭合则按 frontmatter 损坏处理（过大）。
            val lastNewline = bytes.lastIndexOf('\n'.code.toByte())
            val head = if (lastNewline > 0) bytes.copyOf(lastNewline + 1) else ByteArray(0)
            decodeUtf8Strict(head)
                ?: return placeholder(file, scope, MemoryIssue.INVALID_FRONTMATTER)
        }

        val split = splitFrontmatter(text)
        if (split == null) {
            // 无 frontmatter：整文件即正文（手写 Markdown 记忆），名称用文件名。
            return Memory(
                name = normalizeName(file.nameWithoutExtension),
                description = "",
                scope = scope,
                file = file,
                content = if (includeContent) {
                    stripOneTrailingNewline(text.removePrefix("\uFEFF"))
                } else {
                    ""
                },
                revision = revision
            )
        }
        if (!split.closed ||
            split.block.toByteArray(Charsets.UTF_8).size > MAX_FRONTMATTER_BYTES
        ) {
            // frontmatter 未闭合/过大：不猜测字段，按损坏处理；
            // 全文模式下正文仍可读，管理页可修复重写。
            return Memory(
                name = normalizeName(file.nameWithoutExtension),
                description = "",
                scope = scope,
                file = file,
                content = if (includeContent) split.body else "",
                revision = revision,
                issue = MemoryIssue.INVALID_FRONTMATTER
            )
        }

        val parsed = parseYamlBlock(split.block)
        if (parsed == null) {
            return invalidFrontmatter(file, scope, split, includeContent, revision)
        }
        val (map, extra) = parsed
        val rawName = scalarToString(map["name"])
        val rawDescription = scalarToString(map["description"])
        if ((map.containsKey("name") && rawName == null) ||
            (map.containsKey("description") && rawDescription == null)
        ) {
            return invalidFrontmatter(file, scope, split, includeContent, revision)
        }
        return Memory(
            name = normalizeName(rawName?.takeIf { it.isNotBlank() } ?: file.nameWithoutExtension),
            description = rawDescription.orEmpty(),
            scope = scope,
            file = file,
            content = if (includeContent) split.body else "",
            extraFrontmatter = extra,
            revision = revision
        )
    }

    private fun invalidFrontmatter(
        file: File,
        scope: MemoryScope,
        split: FrontmatterSplit,
        includeContent: Boolean,
        revision: String
    ): Memory = Memory(
        name = normalizeName(file.nameWithoutExtension),
        description = "",
        scope = scope,
        file = file,
        content = if (includeContent) split.body else "",
        revision = revision,
        issue = MemoryIssue.INVALID_FRONTMATTER
    )

    /** 名称归一化：去掉控制字符、折叠空白，避免换行/双向控制符污染列表与提示词。 */
    fun normalizeName(raw: String): String {
        val cleaned = raw.map { ch ->
            if (ch.isISOControl() || ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
                ch == '\uFEFF'
            ) {
                ' '
            } else {
                ch
            }
        }.joinToString("").replace(Regex("\\s+"), " ").trim()
        return cleaned.ifBlank { "memory" }
    }

    private fun scalarToString(value: Any?): String? = when (value) {
        null -> null
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> null
    }

    private data class FrontmatterSplit(val block: String, val body: String, val closed: Boolean)

    /**
     * 按行切分 frontmatter：首行（可带 BOM）为 `---`，其后首个整行为 `---` 的行闭合。
     * 正文原样保留（仅去掉闭合行后的换行与文末一个换行，使 format→parse 往返稳定），
     * 不再 trim 掉正文首尾空白行。无闭合行返回 closed=false；首行不是 `---` 返回 null。
     */
    private fun splitFrontmatter(text: String): FrontmatterSplit? {
        val start = if (text.startsWith("\uFEFF")) 1 else 0
        val firstLineEnd = text.indexOf('\n', start)
        val firstLine = if (firstLineEnd < 0) {
            text.substring(start)
        } else {
            text.substring(start, firstLineEnd)
        }
        if (firstLine.trimEnd('\r', ' ', '\t') != "---") return null
        if (firstLineEnd < 0) return FrontmatterSplit("", "", closed = false)
        var pos = firstLineEnd + 1
        while (pos <= text.length) {
            val lineEnd = text.indexOf('\n', pos)
            val line = if (lineEnd < 0) text.substring(pos) else text.substring(pos, lineEnd)
            if (line.trimEnd('\r', ' ', '\t') == "---") {
                val block = text.substring(firstLineEnd + 1, pos).trimEnd('\n', '\r')
                val bodyStart = if (lineEnd < 0) text.length else lineEnd + 1
                val body = stripOneTrailingNewline(text.substring(bodyStart))
                return FrontmatterSplit(block, body, closed = true)
            }
            if (lineEnd < 0) break
            pos = lineEnd + 1
        }
        // 未闭合：其余全文既是疑似 frontmatter 也是用户原文，修复时作为正文保留不丢。
        val rest = text.substring(firstLineEnd + 1)
        return FrontmatterSplit(rest, stripOneTrailingNewline(rest), closed = false)
    }

    private fun stripOneTrailingNewline(text: String): String = when {
        text.endsWith("\r\n") -> text.dropLast(2)
        text.endsWith("\n") || text.endsWith("\r") -> text.dropLast(1)
        else -> text
    }

    /**
     * 安全解析 frontmatter YAML，返回字段表与除 name/description 外的原始行。
     * 解析失败/顶层不是映射/重复键/别名或嵌套超限返回 null。
     */
    private fun parseYamlBlock(block: String): Pair<Map<String, Any?>, String>? {
        if (block.isBlank()) return emptyMap<String, Any?>() to ""
        val options = LoaderOptions().apply {
            isAllowDuplicateKeys = false
            maxAliasesForCollections = 10
            nestingDepthLimit = 10
            codePointLimit = MAX_FRONTMATTER_BYTES
        }
        val loaded = try {
            Yaml(SafeConstructor(options)).load<Any?>(block)
        } catch (e: Exception) {
            FileLogger.w(TAG, "解析记忆 frontmatter 失败", e)
            return null
        }
        if (loaded == null) return emptyMap<String, Any?>() to extractExtraLines(block)
        if (loaded !is Map<*, *>) return null
        val map = LinkedHashMap<String, Any?>()
        for ((key, value) in loaded) {
            if (key !is String) return null
            map[key] = value
        }
        return map to extractExtraLines(block)
    }

    private val topLevelKey = Regex("""^([A-Za-z0-9_-]+|"[^"]+"|'[^']+')[ \t]*:""")

    /**
     * 提取 name/description 以外字段的原始行（含其缩进续行与列首序列项），
     * 回写时原样拼回，保留手写字段的类型与格式。注释/空行只在保留字段内保留。
     */
    internal fun extractExtraLines(block: String): String {
        val kept = mutableListOf<String>()
        var dropping = false
        var seenKey = false
        for (rawLine in block.split("\n")) {
            val line = rawLine.trimEnd('\r')
            val match = topLevelKey.find(line)
            if (match != null) {
                seenKey = true
                val key = match.groupValues[1].trim('"', '\'')
                dropping = key == "name" || key == "description"
                if (!dropping) kept += line
                continue
            }
            if (!seenKey) {
                if (line.isBlank() || line.trimStart().startsWith("#")) kept += line
                continue
            }
            if (!dropping) kept += line
        }
        return kept.joinToString("\n").trim('\n')
    }

    /**
     * 格式化记忆文件。[extraFrontmatter] 中的 name/description 行会被剥掉，
     * 避免与新值重复键；正文原样保留并保证文末恰有一个换行。
     */
    fun format(
        name: String,
        description: String,
        content: String,
        extraFrontmatter: String = ""
    ): String {
        val extra = extractExtraLines(extraFrontmatter)
        return buildString {
            append("---\n")
            append("name: ").append(yamlScalar(name)).append('\n')
            append("description: ").append(yamlScalar(description)).append('\n')
            if (extra.isNotBlank()) append(extra).append('\n')
            append("---\n")
            append(content)
            if (!content.endsWith("\n")) append('\n')
        }
    }

    /**
     * 任意字符串转完整转义的 YAML 双引号标量：反斜杠/引号/换行/回车/制表/
     * 控制字符/行分隔符全部转义，冒号、#、首字符特殊符号、yes/null/数字形态
     * 等一律靠引号保真，不再靠「是否需要引号」的启发式猜测。
     */
    internal fun yamlScalar(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> {
                    if (ch.isISOControl() || ch == '\u0085' || ch == '\u2028' || ch == '\u2029') {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: Exception) {
        null
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
