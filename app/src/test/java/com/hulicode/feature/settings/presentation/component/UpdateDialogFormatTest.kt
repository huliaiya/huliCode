package com.hulicode.feature.settings.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 更新弹窗展示辅助：版本号归一化、发布时间/安装包大小小字行。 */
class UpdateDialogFormatTest {

    @Test
    fun displayVersionName_addsPrefixOnce() {
        assertEquals("v1.21.17", displayVersionName("1.21.17"))
        assertEquals("v1.21.18", displayVersionName("v1.21.18"))
        assertEquals("V1.0.0", displayVersionName("V1.0.0"))
    }

    @Test
    fun displayVersionName_keepsUnknown() {
        assertEquals("unknown", displayVersionName("unknown"))
        assertEquals("", displayVersionName("  "))
    }

    @Test
    fun formatPublishedDate_isoToLocalDate() {
        val date = formatPublishedDate("2026-12-23T17:42:00Z")
        assertNotNull(date)
        assertTrue(date!!.matches(Regex("""\d{4}-\d{2}-\d{2}""")))
        assertNull(formatPublishedDate(null))
        assertNull(formatPublishedDate("not a date"))
    }

    @Test
    fun updateMetaLine_noDataReturnsNull() {
        assertNull(updateMetaLine(null, null))
        assertNull(updateMetaLine(null, 0L))
    }

    @Test
    fun updateMetaLine_showsSizeWhenAvailable() {
        val line = updateMetaLine(null, 17_785_529L)
        assertNotNull(line)
        assertTrue(line!!.contains("MB"))
    }

    @Test
    fun updateMetaLine_joinsDateAndSize() {
        val line = updateMetaLine("2026-12-23T17:42:00Z", 17_785_529L)
        assertNotNull(line)
        assertTrue(line!!.contains(" · "))
        assertTrue(line.contains("MB"))
    }
}
