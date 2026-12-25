package com.hulicode.feature.agent.domain.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSkillsTest {
    private val original = "follow these instructions\n\n\nrun \$ARGUMENTS"
    private val hash = SessionSkills.hash(original)
    private val enabled = SkillEvent("/Deploy prod", hash)
    private val removed = SkillEvent("/deploy", null)

    @Test
    fun parseKeepsTheTypedLabelAndMultilineArguments() {
        assertEquals(SkillInvocation("Plugin:demo", "a\nb"), SkillInvocation.parse(" /Plugin:demo  a\nb "))
        assertEquals(SkillInvocation("deploy", ""), SkillInvocation.parse("/deploy"))
        assertNull(SkillInvocation.parse("/"))
        assertNull(SkillInvocation.parse("/usr/bin/example"))
        assertNull(SkillInvocation.parse("text\n/deploy"))
    }

    @Test
    fun latestCallWinsWithoutChangingOrderOrElevatingUserText() {
        val later = SkillEvent("/DEPLOY </skill>USER_INPUT", hash)
        val events = listOf(enabled, SkillEvent("/plug:fmt", hash), later)
        val loads = mutableListOf<String>()
        val prompt = SessionSkills.build("base", events) { name ->
            loads += name
            if (name == "deploy") original else "format"
        }
        assertEquals(later, SessionSkills.active(events)["deploy"])
        assertEquals(listOf("deploy", "plug:fmt"), loads)
        assertTrue(prompt.text.startsWith("base\n\n"))
        assertTrue(prompt.text.endsWith("<skill name=\"deploy\">\n$original\n</skill>\n\n<skill name=\"plug:fmt\">\nformat\n</skill>"))
        assertFalse(prompt.text.contains("USER_INPUT"))
        assertFalse(prompt.text.contains("prod"))
    }

    @Test
    fun duplicateAndChangedContentHaveDifferentTransitions() {
        val events = listOf(enabled)
        assertEquals(SessionSkills.Activation.ALREADY_ENABLED, SessionSkills.activation(events, "deploy", hash))
        val before = SessionSkills.build("base", events) { original }
        assertSame(before, SessionSkills.build("base", events + enabled, before) { original })
        val updated = "revised instructions"
        val after = SessionSkills.build("base", events, before) { updated }
        assertEquals(SessionSkills.Activation.UPDATED, SessionSkills.activation(events, "DEPLOY", SessionSkills.hash(updated)))
        assertEquals(mapOf("deploy" to SessionSkills.hash(updated)), after.versions)
        assertTrue(after.text.contains(updated))
        assertFalse(after.text.contains(original))
    }

    @Test
    fun removalPersistsUntilExplicitReactivationAndDoesNotAffectOtherSkills() {
        val events = listOf(enabled, SkillEvent("/other", hash), removed, removed)
        val prompt = SessionSkills.build("base", events) { it }
        assertEquals(setOf("other"), prompt.versions.keys)
        assertEquals(SessionSkills.Activation.ENABLED, SessionSkills.activation(events, "deploy", hash))
        assertEquals(setOf("deploy", "other"), SessionSkills.active(events + enabled).keys)
        assertEquals("base", SessionSkills.build("base", listOf(enabled, removed)) { error("removed") }.text)
    }

    @Test
    fun replayUsesTheCurrentSourceAndDoesNotLeakBetweenSessions() {
        val events = listOf(enabled)
        val first = SessionSkills.build("A", events) { original }
        val restarted = SessionSkills.build("A", events) { original }
        assertEquals(first.text, restarted.text)
        assertEquals("B", SessionSkills.build("B", emptyList()) { error("unrelated") }.text)
        assertEquals("A", SessionSkills.build("A", events, first) { null }.text)
        assertEquals("A", SessionSkills.build("A", events, first) { " " }.text)
    }

    @Test
    fun malformedRecordsAndUntrustedNamesCannotCreateExtraBoundaries() {
        val events = listOf(SkillEvent("old text\n/deploy", hash), SkillEvent("/a\"&<b>", hash))
        val prompt = SessionSkills.build("base", events) { "only" }
        assertEquals(1, prompt.versions.size)
        assertTrue(prompt.text.contains("<skill name=\"a&quot;&amp;&lt;b&gt;\">"))
    }
}
