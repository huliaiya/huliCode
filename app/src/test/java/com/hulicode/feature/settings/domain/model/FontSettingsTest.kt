package com.hulicode.feature.settings.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FontSettingsTest {
    @Test fun `默认跟随系统`() {
        assertEquals(FontMode.SYSTEM, FontSettings().mode)
    }

    @Test fun `倍率被钳制`() {
        val s = FontSettings(fontScale = 2f, lineHeightScale = 0.1f).normalized()
        assertEquals(FontSettings.MAX_FONT_SCALE, s.fontScale)
        assertEquals(FontSettings.MIN_LINE_HEIGHT_SCALE, s.lineHeightScale)
    }

    @Test fun `自定义无文件回退系统`() {
        assertEquals(FontMode.SYSTEM, FontSettings(mode = FontMode.CUSTOM).normalized().mode)
        assertEquals(
            FontMode.CUSTOM,
            FontSettings(mode = FontMode.CUSTOM, customFontPath = "/x.ttf").normalized().mode
        )
    }

    @Test fun `字体文件头校验`() {
        assertTrue(FontSettings.isSupportedFontHeader(byteArrayOf(0, 1, 0, 0)))
        assertTrue(FontSettings.isSupportedFontHeader("OTTO".toByteArray()))
        assertTrue(FontSettings.isSupportedFontHeader("ttcf".toByteArray()))
        assertFalse(FontSettings.isSupportedFontHeader("PNG ".toByteArray()))
        assertFalse(FontSettings.isSupportedFontHeader(byteArrayOf(1, 2)))
    }
}
