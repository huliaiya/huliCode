package com.hulicode.feature.settings.presentation.component

import com.hulicode.R
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsSectionTest {

    @Test
    fun `super island is its own section right after general`() {
        val sections = SettingsSection.entries
        assertEquals(
            sections.indexOf(SettingsSection.General) + 1,
            sections.indexOf(SettingsSection.SuperIsland)
        )
        assertEquals(R.string.settings_super_island, SettingsSection.SuperIsland.titleRes)
        assertEquals(1, SettingsSection.SuperIsland.depth())
    }
}
