package com.hulicode.core.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CustomThemeColorTest {

    @Test
    fun parses_common_hex_formats() {
        assertEquals(Color.White, parseHexColor("#fff"))
        assertEquals(Color.White, parseHexColor("#ffff"))
        assertEquals(Color.White, parseHexColor("#FFFFFF"))
        assertEquals(Color.White, parseHexColor("#FFFFFFFF"))
        assertEquals(Color(0xFF2563EB), parseHexColor("#2563EB"))
        assertEquals(Color(0xFF2563EB), parseHexColor("2563eb"))
        assertEquals("#FFFFFF", normalizeHexColor("#ffff"))
        assertEquals("#2563EB", normalizeHexColor("#ff2563eb"))
    }

    @Test
    fun rejects_invalid_hex() {
        assertNull(parseHexColor(""))
        assertNull(parseHexColor("#"))
        assertNull(parseHexColor("#ff"))
        assertNull(parseHexColor("#fffff"))
        assertNull(parseHexColor("#gggggg"))
        assertNull(normalizeHexColor("blue"))
    }
}
