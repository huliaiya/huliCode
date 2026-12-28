package com.hulicode.feature.settings.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPresetLibraryTest {

    private fun preset(
        id: String = "hulicode",
        baseUrl: String = "https://aiapi.huliaiya.icu",
        websiteUrl: String? = null,
        type: String = "OPENAI",
        models: List<String> = emptyList()
    ) = ProviderPreset(
        id = id,
        name = "Huli公益站",
        type = type,
        baseUrl = baseUrl,
        models = models,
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

    @Test
    fun sanitize_pinsPortPathTypeAndModels() {
        // 端口/路径/type 任一偏离钉扎表整条丢弃；未钉扎模型被剥掉。
        assertTrue(
            ProviderPresetLibrary.sanitize(
                listOf(preset(baseUrl = "https://aiapi.huliaiya.icu:8443"))
            ).isEmpty()
        )
        assertTrue(
            ProviderPresetLibrary.sanitize(
                listOf(preset(baseUrl = "https://aiapi.huliaiya.icu/v1"))
            ).isEmpty()
        )
        assertTrue(
            ProviderPresetLibrary.sanitize(listOf(preset(type = "ANTHROPIC"))).isEmpty()
        )
        val withModels = ProviderPresetLibrary.sanitize(
            listOf(preset(models = listOf("injected-model")))
        )
        assertEquals(1, withModels.size)
        assertTrue(withModels[0].models.isEmpty())
        // 显式 443 与根路径仍放行。
        assertEquals(
            1,
            ProviderPresetLibrary.sanitize(
                listOf(preset(baseUrl = "https://aiapi.huliaiya.icu:443/"))
            ).size
        )
    }
}
