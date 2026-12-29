package com.hulicode.feature.settings.presentation.component

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPresetSearchTest {

    @Test
    fun customEntrySearchFiltersByName() {
        assertTrue(textMatchesQuery("自定义供应商", ""))
        assertFalse(textMatchesQuery("自定义供应商", "deepseek"))
        assertTrue(textMatchesQuery("自定义供应商", "自定义"))
    }
}
