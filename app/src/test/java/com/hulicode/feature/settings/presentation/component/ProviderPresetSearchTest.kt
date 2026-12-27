package com.hulicode.feature.settings.presentation.component

import com.hulicode.feature.settings.data.local.ProviderPreset
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPresetSearchTest {

    private val huli = ProviderPreset(
        id = "hulicode",
        name = "Huli公益站",
        type = "OPENAI",
        baseUrl = "https://aiapi.huliaiya.icu",
        tags = listOf("免费")
    )

    @Test
    fun presetSearchFiltersHuliPreset() {
        assertTrue(presetMatchesQuery(huli, ""))
        assertTrue(presetMatchesQuery(huli, "公益"))
        assertTrue(presetMatchesQuery(huli, "huliaiya"))
        assertFalse(presetMatchesQuery(huli, "deepseek"))
        assertFalse(textMatchesQuery("自定义供应商", "deepseek"))
        assertTrue(textMatchesQuery("自定义供应商", "自定义"))
    }
}
