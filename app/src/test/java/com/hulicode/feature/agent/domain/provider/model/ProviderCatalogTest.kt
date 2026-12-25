package com.hulicode.feature.agent.domain.provider.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderCatalogTest {

    @Test
    fun `预设无重复 id 且按四组覆盖`() {
        val ids = ProviderCatalog.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ProviderCatalog.byGroup(ProviderGroup.DOMESTIC).size >= 9)
        assertTrue(ProviderCatalog.byGroup(ProviderGroup.INTERNATIONAL).size >= 11)
        assertEquals(1, ProviderCatalog.byGroup(ProviderGroup.AGGREGATOR).size)
        assertEquals(2, ProviderCatalog.byGroup(ProviderGroup.LOCAL).size)
    }

    @Test
    fun `本地预设免 Key 且官方预设都有获取 Key 链接`() {
        ProviderCatalog.byGroup(ProviderGroup.LOCAL).forEach {
            assertTrue(it.keylessAllowed)
            assertEquals(null, it.getKeyUrl)
        }
        (ProviderCatalog.byGroup(ProviderGroup.DOMESTIC) +
            ProviderCatalog.byGroup(ProviderGroup.INTERNATIONAL) +
            ProviderCatalog.byGroup(ProviderGroup.AGGREGATOR)).forEach {
            assertNotNull("${it.id} 缺少获取 Key 链接", it.getKeyUrl)
            assertTrue("${it.id} 的 Base URL 应为 https", it.baseUrl.startsWith("https://"))
        }
    }

    @Test
    fun `搜索支持名称标签与模型`() {
        assertEquals(listOf("deepseek"), ProviderCatalog.search("deepseek").map { it.id }.take(1))
        assertTrue(ProviderCatalog.search("免费额度").isNotEmpty())
        assertTrue(ProviderCatalog.search("无需 Key").all { it.keylessAllowed })
    }

    @Test
    fun `ProviderProfiles 与目录保持一致`() {
        assertEquals(ProviderCatalog.all.size, ProviderProfiles.all.size)
        assertEquals("https://api.minimax.cn/v1", ProviderProfiles.byId("minimax")?.baseUrl)
    }
}
