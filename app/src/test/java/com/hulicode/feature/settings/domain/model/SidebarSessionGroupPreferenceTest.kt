package com.hulicode.feature.settings.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SidebarSessionGroupPreferenceTest {

    @Test
    fun defaultsExpandPinnedAndTodayOnly() {
        assertEquals(
            setOf(SidebarSessionGroupPreference.PINNED, SidebarSessionGroupPreference.TODAY),
            SidebarSessionGroupPreference.DEFAULT_EXPANDED
        )
    }

    @Test
    fun mapsSessionGroupKeysIncludingMonthGroups() {
        assertEquals(SidebarSessionGroupPreference.PINNED, SidebarSessionGroupPreference.fromGroupKey("pinned"))
        assertEquals(SidebarSessionGroupPreference.TODAY, SidebarSessionGroupPreference.fromGroupKey("today"))
        assertEquals(SidebarSessionGroupPreference.YESTERDAY, SidebarSessionGroupPreference.fromGroupKey("yesterday"))
        assertEquals(SidebarSessionGroupPreference.LAST_7_DAYS, SidebarSessionGroupPreference.fromGroupKey("7d"))
        assertEquals(SidebarSessionGroupPreference.LAST_30_DAYS, SidebarSessionGroupPreference.fromGroupKey("30d"))
        assertEquals(SidebarSessionGroupPreference.OLDER, SidebarSessionGroupPreference.fromGroupKey("2026-05"))
        assertNull(SidebarSessionGroupPreference.fromGroupKey("unknown"))
    }
}
