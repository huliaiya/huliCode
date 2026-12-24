package com.hulicode.feature.agent.presentation.component

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import com.hulicode.core.ui.CodeFontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 思考区轻量解析：只认行内代码 / 加粗 / 列表，不把普通英文、下划线标识符判成标题、代码块或斜体。 */
class ReasoningContentTest {

    @Test
    fun plainLines_mergeIntoOneParagraph() {
        val blocks = parseReasoningBlocks("line one\nline two")
        assertEquals(1, blocks.size)
        val p = blocks.single() as ReasoningBlock.Paragraph
        assertEquals("line one\nline two", p.text)
    }

    @Test
    fun blankLine_splitsParagraphs() {
        val blocks = parseReasoningBlocks("first\n\nsecond")
        assertEquals(2, blocks.size)
        assertEquals("first", (blocks[0] as ReasoningBlock.Paragraph).text)
        assertEquals("second", (blocks[1] as ReasoningBlock.Paragraph).text)
    }

    @Test
    fun heading_isNotHeading() {
        val blocks = parseReasoningBlocks("# Not a heading")
        assertEquals(1, blocks.size)
        assertEquals("Not a heading", (blocks.single() as ReasoningBlock.Paragraph).text)
    }

    @Test
    fun blockquote_hasNoIndentOrQuote() {
        val blocks = parseReasoningBlocks("> quoted line")
        assertEquals("quoted line", (blocks.single() as ReasoningBlock.Paragraph).text)
    }

    @Test
    fun listItems_keepMarkersAndDepth() {
        val blocks = parseReasoningBlocks("- first\n  - nested\n1. ordered")
        assertEquals(3, blocks.size)
        val first = blocks[0] as ReasoningBlock.ListItem
        assertEquals("•", first.marker)
        assertEquals("first", first.text)
        assertEquals(0, first.depth)
        val nested = blocks[1] as ReasoningBlock.ListItem
        assertEquals(1, nested.depth)
        val ordered = blocks[2] as ReasoningBlock.ListItem
        assertEquals("1.", ordered.marker)
        assertEquals("ordered", ordered.text)
    }

    @Test
    fun fences_areDroppedAndInnerLinesStayPlainParagraph() {
        val raw = "before\n```kotlin\nval x = 1\n```\nafter"
        val blocks = parseReasoningBlocks(raw)
        assertEquals(3, blocks.size)
        assertEquals("before", (blocks[0] as ReasoningBlock.Paragraph).text)
        assertEquals("val x = 1", (blocks[1] as ReasoningBlock.Paragraph).text)
        assertEquals("after", (blocks[2] as ReasoningBlock.Paragraph).text)
    }

    @Test
    fun underscoreIdentifiers_areKeptIntact() {
        val raw = "check previous_response_id and max_output_tokens\nnext line"
        val blocks = parseReasoningBlocks(raw)
        val text = (blocks.single() as ReasoningBlock.Paragraph).text
        assertTrue(text.contains("previous_response_id"))
        assertTrue(text.contains("max_output_tokens"))
    }

    @Test
    fun inlineBold_getsBoldSpan() {
        val annotated = buildReasoningInline("hello **world**", SpanStyle(color = androidx.compose.ui.graphics.Color.Red))
        val boldSpans = annotated.spanStyles.filter { it.item.fontWeight == FontWeight.SemiBold }
        assertEquals(1, boldSpans.size)
        assertEquals("world", annotated.text.substring(boldSpans.single().start, boldSpans.single().end))
    }

    @Test
    fun inlineCode_getsCodeSpan() {
        val codeStyle = SpanStyle(fontFamily = CodeFontFamily, color = androidx.compose.ui.graphics.Color.Blue)
        val annotated = buildReasoningInline("use `previous_response_id` here", codeStyle)
        val codeSpans = annotated.spanStyles.filter { it.item.fontFamily == CodeFontFamily }
        assertEquals(1, codeSpans.size)
        assertEquals("previous_response_id", annotated.text.substring(codeSpans.single().start, codeSpans.single().end))
    }

    @Test
    fun underscoresAndSingleStar_doNotProduceSpans() {
        val annotated = buildReasoningInline("_foo_ bar_baz *x*", SpanStyle(color = androidx.compose.ui.graphics.Color.Red))
        assertTrue(annotated.spanStyles.isEmpty())
        assertEquals("_foo_ bar_baz *x*", annotated.text)
    }

    @Test
    fun unbalancedMarkers_stayLiteral() {
        val annotated = buildReasoningInline("a ** b and ` c", SpanStyle(color = androidx.compose.ui.graphics.Color.Red))
        assertNotNull(annotated)
        assertNull(annotated.spanStyles.firstOrNull { it.item.fontWeight == FontWeight.SemiBold })
        assertEquals("a ** b and ` c", annotated.text)
    }
}
