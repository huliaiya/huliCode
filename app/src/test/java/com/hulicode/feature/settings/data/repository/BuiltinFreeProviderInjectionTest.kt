package com.hulicode.feature.settings.data.repository

import com.hulicode.feature.agent.data.provider.FreeModelDailyQuota
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_BASE_URL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MODEL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_PROFILE_ID
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.freeGatewayPaidKeyWarningNeeded
import com.hulicode.feature.agent.domain.provider.model.suppressesBuiltinFreeProvider
import com.hulicode.feature.agent.domain.provider.model.isFreeGatewayEditorEndpoint
import com.hulicode.feature.settings.data.remote.ModelMetadataService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置免费供应商注入、1M 窗口授予收窄、付费 Key 警告误报/漏报。 */
class BuiltinFreeProviderInjectionTest {

    private fun config(
        id: String = "p1",
        baseUrl: String = "https://api.example.com",
        vendorProfileId: String? = null,
        apiKey: String = "sk-own",
        models: List<String> = listOf("m1"),
        selectedModel: String = "m1",
        defaultModel: String = "m1"
    ) = AIProviderConfig(
        id = id,
        name = id,
        type = ProviderType.OPENAI,
        apiKey = apiKey,
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        models = models,
        selectedModel = selectedModel,
        vendorProfileId = vendorProfileId
    )

    private fun pinnedFree(id: String = "manual-free") = config(
        id = id,
        baseUrl = FREE_PROVIDER_BASE_URL,
        vendorProfileId = FREE_PROVIDER_PROFILE_ID,
        apiKey = "",
        models = listOf(FREE_PROVIDER_MODEL),
        selectedModel = FREE_PROVIDER_MODEL,
        defaultModel = FREE_PROVIDER_MODEL
    )

    @Test
    fun suppressesBuiltinInjection_onlyForRealFreeEntries() {
        // 注入判定（suppressesBuiltinFreeProvider）：无免费条目时不抑制，
        // 仓库在列表最前注入内置份（停用/删除状态由仓库 prefs 另行判定）。
        assertFalse(config().suppressesBuiltinFreeProvider())
        assertFalse(
            config(baseUrl = "https://aiapi.huliaiya.icu.evil.com")
                .suppressesBuiltinFreeProvider()
        )
        // 内置 id / 手动钉扎免费档案 / 直填精确免费网关：已有免费入口，不重复注入。
        assertTrue(
            config(id = FreeModelDailyQuota.BUILTIN_PROVIDER_ID)
                .suppressesBuiltinFreeProvider()
        )
        assertTrue(pinnedFree().suppressesBuiltinFreeProvider())
        assertTrue(
            config(baseUrl = FREE_PROVIDER_BASE_URL, vendorProfileId = null)
                .suppressesBuiltinFreeProvider()
        )
        // 其它档案指向精确免费主机同样抑制（地址已是免费入口，避免双份）。
        assertTrue(
            config(baseUrl = FREE_PROVIDER_BASE_URL, vendorProfileId = "openai")
                .suppressesBuiltinFreeProvider()
        )
    }

    @Test
    fun freeContextGrant_narrowedToBuiltinOrPinned() {
        // 内置 id + huli-free：授予。
        assertTrue(
            ModelMetadataService.grantsFreeContext(
                FreeModelDailyQuota.BUILTIN_PROVIDER_ID, FREE_PROVIDER_MODEL, null
            )
        )
        // 手动钉扎免费条目：授予。
        val manual = pinnedFree()
        assertTrue(
            ModelMetadataService.grantsFreeContext(manual.id, FREE_PROVIDER_MODEL, manual)
        )
        // 任意自备供应商同名 huli-free：不套 1M。
        val own = config(models = listOf(FREE_PROVIDER_MODEL), selectedModel = FREE_PROVIDER_MODEL)
        assertFalse(
            ModelMetadataService.grantsFreeContext(own.id, FREE_PROVIDER_MODEL, own)
        )
        // 免费档案但端点已改走：不授予。
        val deviated = pinnedFree().copy(baseUrl = "https://api.example.com")
        assertFalse(
            ModelMetadataService.grantsFreeContext(deviated.id, FREE_PROVIDER_MODEL, deviated)
        )
        // 其它模型、大小写变体、配置 id 对不上：不授予。
        assertFalse(
            ModelMetadataService.grantsFreeContext(
                FreeModelDailyQuota.BUILTIN_PROVIDER_ID, "other", null
            )
        )
        assertFalse(
            ModelMetadataService.grantsFreeContext(manual.id, "HULI-FREE", manual)
        )
        assertFalse(
            ModelMetadataService.grantsFreeContext("someone-else", FREE_PROVIDER_MODEL, manual)
        )
        assertFalse(
            ModelMetadataService.grantsFreeContext("random-id", FREE_PROVIDER_MODEL, null)
        )
    }

    @Test
    fun paidKeyWarning_noFalsePositiveWhenFreeProfilePointsElsewhere() {
        // 免费档案 + 自备端点 + Key：Key 不发往免费网关，不警告、不展示免费说明。
        assertFalse(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = FREE_PROVIDER_PROFILE_ID,
                baseUrl = "https://api.example.com",
                multiKeyEnabled = false,
                apiKey = "sk-paid",
                apiKeys = emptyList()
            )
        )
        assertFalse(isFreeGatewayEditorEndpoint(FREE_PROVIDER_PROFILE_ID, "https://api.example.com"))
        // 多 Key 关时残留条目不算（实际只发单 Key，单 Key 为空不警告）。
        assertFalse(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = FREE_PROVIDER_PROFILE_ID,
                baseUrl = FREE_PROVIDER_BASE_URL,
                multiKeyEnabled = false,
                apiKey = "",
                apiKeys = listOf(ProviderKey("sk-stale"))
            )
        )
        // 多 Key 条目全部覆盖到自备端点：不警告。
        assertFalse(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = null,
                baseUrl = FREE_PROVIDER_BASE_URL,
                multiKeyEnabled = true,
                apiKey = "",
                apiKeys = listOf(ProviderKey("sk-a", baseUrl = "https://api.example.com"))
            )
        )
        // 免费档案的鉴权自定义头保存时会被剥离，不警告。
        assertFalse(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = FREE_PROVIDER_PROFILE_ID,
                baseUrl = FREE_PROVIDER_BASE_URL,
                multiKeyEnabled = false,
                apiKey = "",
                apiKeys = emptyList(),
                customHeaders = mapOf("Authorization" to "Bearer x")
            )
        )
    }

    @Test
    fun paidKeyWarning_noFalseNegativeForCustomProfileAtFreeGateway() {
        // 自定义档案直填免费网关 + Key：警告（此前只看档案会漏报）。
        assertTrue(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = null,
                baseUrl = FREE_PROVIDER_BASE_URL,
                multiKeyEnabled = false,
                apiKey = "sk-paid",
                apiKeys = emptyList()
            )
        )
        assertTrue(isFreeGatewayEditorEndpoint(null, FREE_PROVIDER_BASE_URL))
        // 免费档案 + 空主地址（预设原址）+ Key：警告。
        assertTrue(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = FREE_PROVIDER_PROFILE_ID,
                baseUrl = "",
                multiKeyEnabled = false,
                apiKey = "sk-paid",
                apiKeys = emptyList()
            )
        )
        // 多 Key 条目覆盖指向免费网关（主地址自备）：警告。
        assertTrue(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = null,
                baseUrl = "https://api.example.com",
                multiKeyEnabled = true,
                apiKey = "",
                apiKeys = listOf(ProviderKey("sk-a", baseUrl = FREE_PROVIDER_BASE_URL))
            )
        )
        // 多 Key 开但条目全空时回落单 Key：单 Key 会发往免费网关，警告。
        assertTrue(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = null,
                baseUrl = FREE_PROVIDER_BASE_URL,
                multiKeyEnabled = true,
                apiKey = "sk-paid",
                apiKeys = listOf(ProviderKey(""))
            )
        )
        // 自定义档案 + 免费网关 + 鉴权自定义头（不剥离）：警告。
        assertTrue(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = "custom",
                baseUrl = FREE_PROVIDER_BASE_URL,
                multiKeyEnabled = false,
                apiKey = "",
                apiKeys = emptyList(),
                customHeaders = mapOf("x-api-key" to "smuggled")
            )
        )
        // 仿冒主机不算免费网关。
        assertFalse(
            freeGatewayPaidKeyWarningNeeded(
                vendorProfileId = null,
                baseUrl = "https://aiapi.huliaiya.icu.evil.com",
                multiKeyEnabled = false,
                apiKey = "sk-paid",
                apiKeys = emptyList()
            )
        )
    }
}
