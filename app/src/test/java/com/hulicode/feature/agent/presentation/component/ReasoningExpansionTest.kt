package com.hulicode.feature.agent.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningExpansionTest {
    @Test
    fun preferencesApplyToLiveAndFinishedCards() {
        for (expand in listOf(true, false)) {
            for (collapse in listOf(true, false)) {
                val cards = ReasoningExpansion(expand, collapse, emptyMap())
                assertEquals(expand, cards.isExpanded("a", live = true))
                assertEquals(expand && !collapse, cards.isExpanded("a", live = false))
            }
        }
    }

    @Test
    fun historyCanSkipTheFinalStreamFrameWhileNextMessageIsLive() {
        val cards = ReasoningExpansion(true, true, emptyMap())
        assertTrue(cards.isExpanded("a", live = true))
        val restored = ReasoningExpansion(true, true, emptyMap())
        assertFalse(restored.isExpanded("a"))
        assertTrue(restored.isExpanded("b", live = true))
        assertFalse(restored.isExpanded("a"))
    }

    @Test
    fun manualChangesWinAndStayLocalToTheirMessage() {
        val overrides = mapOf("opened" to true, "closed" to false)
        for (expand in listOf(true, false)) {
            val cards = ReasoningExpansion(expand, true, overrides)
            for (live in listOf(true, false)) {
                assertTrue(cards.isExpanded("opened", live))
                assertFalse(cards.isExpanded("closed", live))
            }
            assertFalse(cards.isExpanded("other"))
        }
    }

    @Test
    fun automaticCollapseDoesNotWriteAManualOverride() {
        val overrides = mutableMapOf<String, Boolean>()
        assertFalse(ReasoningExpansion(true, true, overrides).isExpanded("a"))
        assertTrue(overrides.isEmpty())
        assertTrue(ReasoningExpansion(true, false, overrides).isExpanded("a"))
    }
}
