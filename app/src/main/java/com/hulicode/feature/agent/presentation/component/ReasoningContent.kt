package com.hulicode.feature.agent.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hulicode.core.ui.CodeFontFamily
import com.mikepenz.markdown.compose.extendedspans.ExtendedSpans
import com.mikepenz.markdown.compose.extendedspans.RoundedCornerSpanPainter
import com.mikepenz.markdown.compose.extendedspans.drawBehind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 思考区专用轻量渲染：只认行内代码、加粗与列表，其余一律按普通文本显示。
 *
 * 不走通用 Markdown 渲染器：通用渲染会把模型思考里的 `#` 行判成标题、4 空格缩进判成代码块、
 * `>` 行判成引用块、`_` 标识符（previous_response_id 之类）判成斜体、`|` 行判成表格，
 * 导致思考内容被缩进/右移、行高被撑乱。这里按行解析：空行分段、列表行成项、其余是段落，
 * 段落文字铺满可用宽度左对齐。
 */
internal sealed interface ReasoningBlock {
    data class Paragraph(val text: String) : ReasoningBlock
    data class ListItem(val marker: String, val text: String, val depth: Int) : ReasoningBlock
}

private val LIST_LINE_REGEX = Regex("""^\s*([-*+•]|\d+[.)])\s+(.*)$""")
private val HEADING_REGEX = Regex("""^#{1,6}\s+(.*)$""")

/** 把思考正文解析成段落与列表项：不识别标题/引用块/代码块/表格，避免误判与多余缩进。 */
internal fun parseReasoningBlocks(raw: String): List<ReasoningBlock> {
    val out = ArrayList<ReasoningBlock>()
    val paragraph = StringBuilder()
    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            out += ReasoningBlock.Paragraph(paragraph.toString())
            paragraph.clear()
        }
    }
    var fence: String? = null
    for (line in raw.split('\n')) {
        val trimmed = line.trim()
        val fenceMarker = when {
            trimmed.startsWith("```") -> "```"
            trimmed.startsWith("~~~") -> "~~~"
            else -> null
        }
        if (fenceMarker != null) {
            // 围栏只当作分隔线：代码块不按代码块渲染，避免等宽大字号/背景块撑乱行高。
            flushParagraph()
            fence = if (fence == null) fenceMarker else null
            continue
        }
        if (trimmed.isEmpty()) {
            flushParagraph()
            continue
        }
        if (fence != null) {
            // 围栏内部按普通段落文本处理（保持行结构）。
            if (paragraph.isNotEmpty()) paragraph.append('\n')
            paragraph.append(line.trimEnd())
            continue
        }
        val list = LIST_LINE_REGEX.matchEntire(trimmed)
        if (list != null && list.groupValues[2].isNotBlank()) {
            flushParagraph()
            val rawMarker = list.groupValues[1]
            val marker = if (rawMarker.first().isDigit()) rawMarker else "•"
            val indent = line.length - line.trimStart().length
            val depth = (indent / 2).coerceAtMost(2)
            out += ReasoningBlock.ListItem(marker = marker, text = list.groupValues[2].trim(), depth = depth)
            continue
        }
        // 标题与引用：不渲染成标题/引用块，剥掉行首记号后按普通段落文本显示。
        val heading = HEADING_REGEX.matchEntire(trimmed)
        val text = when {
            heading != null -> heading.groupValues[1]
            trimmed.startsWith(">") -> trimmed.removePrefix(">").trimStart()
            else -> trimmed
        }
        if (text.isEmpty()) continue
        if (paragraph.isNotEmpty()) paragraph.append('\n')
        paragraph.append(text)
    }
    flushParagraph()
    // 段落/列表项硬上限：无空行的长思考或大围栏会成单个超大 item，懒列表对其无效、
    // BasicText 必须全量排版，打开/展开即卡死。按字符切成有界块（优先在换行处断）。
    return out.flatMap { block ->
        when (block) {
            is ReasoningBlock.Paragraph ->
                splitReasoningText(block.text).map { ReasoningBlock.Paragraph(it) }
            is ReasoningBlock.ListItem ->
                splitReasoningText(block.text).mapIndexed { idx, part ->
                    if (idx == 0) block.copy(text = part) else block.copy(marker = "", text = part)
                }
        }
    }
}

private const val REASONING_BLOCK_MAX_CHARS = 1500

private fun splitReasoningText(text: String): List<String> {
    if (text.length <= REASONING_BLOCK_MAX_CHARS) return listOf(text)
    val parts = ArrayList<String>()
    var start = 0
    while (text.length - start > REASONING_BLOCK_MAX_CHARS) {
        val limit = start + REASONING_BLOCK_MAX_CHARS
        val newline = text.lastIndexOf('\n', limit - 1)
        val cut = if (newline > start + REASONING_BLOCK_MAX_CHARS / 2) newline else limit
        parts += text.substring(start, cut)
        start = if (cut < text.length && text[cut] == '\n') cut + 1 else cut
    }
    if (start < text.length) parts += text.substring(start)
    return parts
}

/** 思考文本超过该长度后分段解析改到后台线程：流式快照每帧整串重解析，长思考会占满主线程。 */
private const val ASYNC_REASONING_PARSE_CHARS = 4_000

/**
 * 思考分段：短文本同步解析；长文本在后台解析、解析期间继续显示上一版（流式增长时
 * 上一版是当前文本的前缀，只差尾部一截）。文本被整体替换（换消息/重试重置）时同步
 * 解析新文本，避免短暂显示上一条思考。
 */
@Composable
private fun rememberReasoningBlocks(text: String): List<ReasoningBlock> {
    var parsedText by remember { mutableStateOf<String?>(null) }
    var parsedBlocks by remember { mutableStateOf<List<ReasoningBlock>>(emptyList()) }
    val previous = parsedText
    val isExtension = previous != null && text.startsWith(previous)
    val syncBlocks = remember(text, previous) {
        if (previous == null || !isExtension || text.length < ASYNC_REASONING_PARSE_CHARS) {
            parseReasoningBlocks(text)
        } else null
    }
    LaunchedEffect(text) {
        if (syncBlocks != null) {
            parsedBlocks = syncBlocks
            parsedText = text
        } else {
            val parsed = withContext(Dispatchers.Default) { parseReasoningBlocks(text) }
            parsedBlocks = parsed
            parsedText = text
        }
    }
    return syncBlocks ?: parsedBlocks
}

/** 思考正文：全宽、左对齐、段落间距 8dp；行内代码/加粗用轻量内联样式，不撑行高。 */
@Composable
internal fun ReasoningContent(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    listState: LazyListState,
) {
    val blocks = rememberReasoningBlocks(text)
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val codeBackground = MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.22f else 0.12f)
    val codeColor = MaterialTheme.colorScheme.onSurface
    // 思考文字：13sp、行高 1.5 倍（19.5sp）、全宽左对齐，长英文标识符按字符断词换行。
    val style = TextStyle(
        fontSize = 13.sp,
        lineHeight = 19.5.sp,
        color = color,
        lineBreak = LineBreak.Simple
    )
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(
            blocks,
            contentType = { _, block -> if (block is ReasoningBlock.ListItem) 1 else 0 }
        ) { _, block ->
            when (block) {
                is ReasoningBlock.Paragraph -> ReasoningLine(
                    text = block.text,
                    style = style,
                    color = color,
                    codeColor = codeColor,
                    codeBackground = codeBackground
                )
                is ReasoningBlock.ListItem -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = (block.depth * 12).dp)
                ) {
                    BasicText(
                        text = block.marker,
                        style = style,
                        modifier = Modifier.widthIn(min = 18.dp)
                    )
                    ReasoningLine(
                        text = block.text,
                        style = style,
                        color = color,
                        codeColor = codeColor,
                        codeBackground = codeBackground,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

/** 单段思考文本：解析行内代码与加粗，行内代码用圆角背景 + 水平 4dp / 垂直 1dp 内边距。 */
@Composable
private fun ReasoningLine(
    text: String,
    style: TextStyle,
    color: Color,
    codeColor: Color,
    codeBackground: Color,
    modifier: Modifier = Modifier
) {
    val extendedSpans = remember {
        ExtendedSpans(
            RoundedCornerSpanPainter(
                cornerRadius = 4.sp,
                padding = RoundedCornerSpanPainter.TextPaddingValues(horizontal = 4.sp, vertical = 1.sp),
                topMargin = 0.sp,
                bottomMargin = 0.sp
            )
        )
    }
    val codeStyle = SpanStyle(
        // 行内代码与正文同字号，避免撑开行高。
        fontFamily = CodeFontFamily,
        fontSize = 13.sp,
        color = codeColor,
        background = codeBackground
    )
    val annotated = remember(text, codeStyle) { buildReasoningInline(text, codeStyle) }
    val extended = remember(annotated) { extendedSpans.extend(annotated) }
    BasicText(
        text = extended,
        style = style,
        modifier = modifier.fillMaxWidth().drawBehind(extendedSpans),
        onTextLayout = { result -> extendedSpans.onTextLayout(result, color) }
    )
}

/** 行内解析：只认 `代码` 与 **加粗**；下划线、单星号等一律按字面文本输出（不误判斜体）。 */
internal fun buildReasoningInline(text: String, codeStyle: SpanStyle): AnnotatedString = buildAnnotatedString {
    appendInlineReasoning(text, 0, text.length, codeStyle)
}

private fun AnnotatedString.Builder.appendInlineReasoning(
    text: String,
    start: Int,
    end: Int,
    codeStyle: SpanStyle
) {
    var i = start
    while (i < end) {
        val c = text[i]
        if (c == '*' && i + 1 < end && text[i + 1] == '*') {
            val close = text.indexOf("**", i + 2)
            if (close in (i + 2) until end) {
                pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold))
                appendInlineReasoning(text, i + 2, close, codeStyle)
                pop()
                i = close + 2
                continue
            }
        }
        if (c == '`') {
            var ticks = 1
            while (i + ticks < end && text[i + ticks] == '`') ticks++
            // 长反引号串（围栏写法/ASCII 图）按字面整串跳过：逐个位置重数+repeat
            // 分配是 O(n²)，无闭合长串可直接 OOM/ANR。
            if (ticks > 3) {
                append(text.substring(i, i + ticks))
                i += ticks
                continue
            }
            val close = text.indexOf("`".repeat(ticks), i + ticks)
            if (close >= i + ticks && close < end) {
                val content = text.substring(i + ticks, close)
                if (content.isNotEmpty()) {
                    // 行内代码需要背景 span，ExtendedSpans 据此绘制圆角背景。
                    pushStyle(codeStyle)
                    append(content)
                    pop()
                }
                i = close + ticks
                continue
            }
        }
        append(c)
        i++
    }
}
