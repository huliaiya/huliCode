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
import androidx.compose.runtime.remember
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
    return out
}

/** 思考正文：全宽、左对齐、段落间距 8dp；行内代码/加粗用轻量内联样式，不撑行高。 */
@Composable
internal fun ReasoningContent(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    listState: LazyListState,
) {
    val blocks = remember(text) { parseReasoningBlocks(text) }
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
        itemsIndexed(blocks) { _, block ->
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
