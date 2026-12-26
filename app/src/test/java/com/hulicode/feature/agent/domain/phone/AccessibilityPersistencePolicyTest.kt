package com.hulicode.feature.agent.domain.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityPersistencePolicyTest {

    @Test
    fun `connected wins over settings flag`() {
        assertEquals(
            AccessibilityState.CONNECTED,
            AccessibilityPersistencePolicy.resolveState(enabledInSettings = true, serviceConnected = true)
        )
        assertEquals(
            AccessibilityState.CONNECTED,
            AccessibilityPersistencePolicy.resolveState(enabledInSettings = false, serviceConnected = true)
        )
    }

    @Test
    fun `enabled but not connected is rebinding not disabled`() {
        assertEquals(
            AccessibilityState.ENABLED_NOT_CONNECTED,
            AccessibilityPersistencePolicy.resolveState(enabledInSettings = true, serviceConnected = false)
        )
        assertEquals(
            AccessibilityState.DISABLED,
            AccessibilityPersistencePolicy.resolveState(enabledInSettings = false, serviceConnected = false)
        )
    }

    @Test
    fun `dropped only when previously enabled and now disabled`() {
        assertTrue(AccessibilityPersistencePolicy.isDropped(true, AccessibilityState.DISABLED))
        assertFalse(AccessibilityPersistencePolicy.isDropped(false, AccessibilityState.DISABLED))
        assertFalse(AccessibilityPersistencePolicy.isDropped(true, AccessibilityState.ENABLED_NOT_CONNECTED))
        assertFalse(AccessibilityPersistencePolicy.isDropped(true, AccessibilityState.CONNECTED))
    }

    @Test
    fun `drop prompt respects cooldown`() {
        val now = 10_000_000_000L
        assertTrue(AccessibilityPersistencePolicy.shouldPromptRecovery(true, 0L, now))
        assertFalse(AccessibilityPersistencePolicy.shouldPromptRecovery(false, 0L, now))
        assertFalse(
            AccessibilityPersistencePolicy.shouldPromptRecovery(
                true, now - 60_000L, now
            )
        )
        assertTrue(
            AccessibilityPersistencePolicy.shouldPromptRecovery(
                true, now - AccessibilityPersistencePolicy.DROP_PROMPT_COOLDOWN_MS, now
            )
        )
    }

    @Test
    fun `settings string matches full and relative component names`() {
        val pkg = "com.hulicode"
        val cls = "com.hulicode.feature.agent.domain.phone.PhoneControlAccessibilityService"
        assertTrue(
            AccessibilityPersistencePolicy.isEnabledInSettingsString("$pkg/$cls", pkg, cls)
        )
        assertTrue(
            AccessibilityPersistencePolicy.isEnabledInSettingsString(
                "com.other/com.other.Service:$pkg/.feature.agent.domain.phone.PhoneControlAccessibilityService",
                pkg, cls
            )
        )
        assertFalse(
            AccessibilityPersistencePolicy.isEnabledInSettingsString(
                "com.other/com.other.Service", pkg, cls
            )
        )
        assertFalse(AccessibilityPersistencePolicy.isEnabledInSettingsString(null, pkg, cls))
        assertFalse(AccessibilityPersistencePolicy.isEnabledInSettingsString("", pkg, cls))
    }
}
