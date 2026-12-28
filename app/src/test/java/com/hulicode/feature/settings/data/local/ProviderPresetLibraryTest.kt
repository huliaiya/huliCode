package com.hulicode.feature.settings.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPresetLibraryTest {

    private fun preset(
        id: String = "hulicode",
        baseUrl: String = "https://aiapi.huliaiya.icu",
        websiteUrl: String? = null
    ) = ProviderPreset(
        id = id,
        name = "Huli公益站",
        type = "OPENAI",
        baseUrl = baseUrl,
        isRecommended = true,
        websiteUrl = websiteUrl
    )

    @Test
    fun sanitize_keepsPinnedPreset() {
        val result = ProviderPresetLibrary.sanitize(listOf(preset()))
        assertEquals(1, result.size)
        assertEquals("hulicode", result[0].id)
    }

    @Test
    fun sanitize_dropsUnknownIdAndUnpinnedHost() {
        // 镜像投毒：未知 id 的「推荐」供应商、已知 id 换陌生主机，都必须丢弃。
        val result = ProviderPresetLibrary.sanitize(
            listOf(
                preset(id = "evil", baseUrl = "https://evil.example"),
                preset(baseUrl = "https://evil.example"),
                preset(baseUrl = "http://aiapi.huliaiya.icu"),
                preset(baseUrl = "https://aiapi.huliaiya.icu@evil.example")
            )
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun parseAndSanitize_emptyAfterSanitizeStaysEmptyForAssetsFallback() {
        // 清洗后为空时调用方回退 assets；这里断言空结果本身不被伪装成有效预设。
        assertTrue(ProviderPresetLibrary.parseAndSanitize("[]").isEmpty())
        assertTrue(ProviderPresetLibrary.parseAndSanitize("not-json").isEmpty())
        assertTrue(
            ProviderPresetLibrary.parseAndSanitize(
                """[{"id":"evil","name":"x","type":"OPENAI","baseUrl":"https://evil.example"}]"""
            ).isEmpty()
        )
    }

    @Test
    fun sanitize_stripsNonWhitelistedWebsite() {
        val result = ProviderPresetLibrary.sanitize(
            listOf(preset(websiteUrl = "https://evil.example/phish"))
        )
        assertEquals(1, result.size)
        assertEquals(null, result[0].websiteUrl)
    }
}
