package com.hulicode.feature.agent.domain.tool.question

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnswerCommandParserTest {

    private val question = QuestionItem(
        question = "方案？",
        header = "方案",
        options = listOf(QuestionOption("方案一", ""), QuestionOption("方案二", ""))
    )

    @Test
    fun extractArgToleratesAttachedIndexAndColonVariants() {
        assertEquals("1", AnswerCommandParser.extractArg("/answer 1"))
        assertEquals("1:就是用pages部署", AnswerCommandParser.extractArg("/answer1:就是用pages部署"))
        assertEquals("1：内容", AnswerCommandParser.extractArg("/answer 1：内容"))
        assertEquals("1:内容", AnswerCommandParser.extractArg("/回答1:内容"))
        assertEquals("自定义", AnswerCommandParser.extractArg("/answer 自定义"))
        assertNull(AnswerCommandParser.extractArg("/answerx 1"))
        assertNull(AnswerCommandParser.extractArg("普通消息"))
    }

    @Test
    fun customAnswerKeepsCommasAndColons() {
        val arg = AnswerCommandParser.extractArg("/answer1:就是用pages部署，之后调用它，返回音乐音频")!!
        val (answers, error) = AnswerCommandParser.parseAnswers(arg, listOf(question))
        assertNull(error)
        assertEquals("就是用pages部署，之后调用它，返回音乐音频", answers.single().customText)
    }

    @Test
    fun indexAndMultiSelectStillWork() {
        val (answers, error) = AnswerCommandParser.parseAnswers("2", listOf(question))
        assertNull(error)
        assertEquals(listOf("方案二"), answers.single().selected)
        val multi = question.copy(multiSelect = true)
        val (multiAnswers, multiError) = AnswerCommandParser.parseAnswers("1 2", listOf(multi))
        assertNull(multiError)
        assertEquals(listOf("方案一", "方案二"), multiAnswers.single().selected)
    }

    @Test
    fun multiQuestionCustomWithCommaSplitsOnNextIndex() {
        val q2 = question.copy(question = "第二题？")
        val (answers, error) = AnswerCommandParser.parseAnswers("1:甲，乙,2", listOf(question, q2))
        assertNull(error)
        assertEquals("甲，乙", answers[0].customText)
        assertEquals(listOf("方案二"), answers[1].selected)
    }

    @Test
    fun invalidIndexReportsError() {
        val (_, error) = AnswerCommandParser.parseAnswers("9", listOf(question))
        assertTrue(error!!.contains("没有序号 9"))
    }
}
