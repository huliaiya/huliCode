package com.hulicode.feature.terminal.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalChromeLayoutTest {

    @Test
    fun landscapePhoneWithTallIme_collapsesChrome() {
        // 手机横屏 + 键盘：屏幕 393dp，键盘 192dp，只剩 201dp 给终端与固定栏。
        assertTrue(shouldCollapseTerminalChrome(screenHeightDp = 393, imeHeightDp = 192f))
    }

    @Test
    fun tabletWithIme_keepsChrome() {
        assertFalse(shouldCollapseTerminalChrome(screenHeightDp = 800, imeHeightDp = 320f))
    }

    @Test
    fun imeHidden_keepsChrome() {
        assertFalse(shouldCollapseTerminalChrome(screenHeightDp = 360, imeHeightDp = 0f))
    }

    @Test
    fun embeddedContainer_collapsesByContainerNotScreen() {
        // 嵌入/分屏容器只有 280dp：整屏再大也要收起；容器够高则不收起
        assertTrue(shouldCollapseTerminalChromeForContainer(280f, 192f))
        assertFalse(shouldCollapseTerminalChromeForContainer(500f, 192f))
        assertFalse(shouldCollapseTerminalChromeForContainer(280f, 0f))
    }

    @Test
    fun auxKeyModifiers_ctrlAltApplied() {
        assertEquals("\u001b[1;5D", applyAuxKeyModifiers("\u001b[D", ctrl = true, alt = false))
        assertEquals("\u001b\u001b[D", applyAuxKeyModifiers("\u001b[D", ctrl = false, alt = true))
        assertEquals("\u001f", applyAuxKeyModifiers("/", ctrl = true, alt = false))
        assertEquals("\u001ba", applyAuxKeyModifiers("a", ctrl = false, alt = true))
        assertEquals("\t", applyAuxKeyModifiers("\t", ctrl = false, alt = false))
    }

    @Test
    fun loadingHint_delayedToAvoidFlash() {
        assertFalse(shouldShowTerminalLoading(0L))
        assertFalse(shouldShowTerminalLoading(TERMINAL_LOADING_DELAY_MS - 1))
        assertTrue(shouldShowTerminalLoading(TERMINAL_LOADING_DELAY_MS))
    }

    @Test
    fun threshold_isExclusive() {
        // 600 - 280 = 320，恰好等于阈值不收起；再高 1dp 就收起。
        assertFalse(shouldCollapseTerminalChrome(screenHeightDp = 600, imeHeightDp = 280f))
        assertTrue(shouldCollapseTerminalChrome(screenHeightDp = 600, imeHeightDp = 281f))
    }
}