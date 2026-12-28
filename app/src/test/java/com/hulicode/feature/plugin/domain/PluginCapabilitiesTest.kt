package com.hulicode.feature.plugin.domain

import com.hulicode.feature.plugin.data.PluginRecord
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 逐能力授权绑定与来源身份：换包/换来源后旧授权与旧数据不得继承。 */
class PluginCapabilitiesTest {

    private fun plugin(record: PluginRecord, content: PluginContent) =
        InstalledPlugin(record, PluginStatus.OK, manifest = mockk(relaxed = true), content = content)

    private fun record(
        archiveSha256: String = "a".repeat(64),
        installRevision: String = "rev-1",
        granted: List<String> = listOf(PluginCapability.MCP_STDIO.key),
        capabilitySha: String? = archiveSha256,
        capabilityRevision: String? = installRevision
    ) = PluginRecord(
        id = "community.demo",
        version = "1.0.0",
        enabled = true,
        installedAt = 1L,
        origin = "index",
        archiveSha256 = archiveSha256,
        manifestSha256 = "b".repeat(64),
        installRevision = installRevision,
        grantedCapabilities = granted,
        capabilityArchiveSha256 = capabilitySha,
        capabilityInstallRevision = capabilityRevision
    )

    private val mcpContent = PluginContent(
        mcp = listOf(
            PluginMcpServer(
                pluginId = "community.demo",
                localId = "srv",
                originalName = "srv",
                config = com.hulicode.feature.agent.domain.mcp.McpServerConfig(
                    name = "srv",
                    command = "npx"
                )
            )
        )
    )

    @Test
    fun grantedCapabilities_requiresDigestAndRevisionMatch() {
        assertEquals(
            setOf(PluginCapability.MCP_STDIO),
            plugin(record(), mcpContent).grantedCapabilities()
        )
        // 换包（摘要变）旧授权失效。
        assertTrue(
            plugin(record(archiveSha256 = "c".repeat(64)), mcpContent)
                .grantedCapabilities().isEmpty()
        )
        // 同包重装（代际变）旧授权失效。
        assertTrue(
            plugin(record(installRevision = "rev-2"), mcpContent)
                .grantedCapabilities().isEmpty()
        )
        // 旧版记录无绑定一律未授权。
        assertTrue(
            plugin(record(capabilitySha = null, capabilityRevision = null), mcpContent)
                .grantedCapabilities().isEmpty()
        )
    }

    @Test
    fun hasCapability_highRiskDefaultOff_lowRiskFollowsEnable() {
        val ungranted = plugin(record(granted = emptyList()), mcpContent)
        assertFalse(ungranted.hasCapability(PluginCapability.MCP_STDIO))
        // 运行时可执行任意命令，同属高危默认关；只有声明式贡献随启用生效。
        assertFalse(ungranted.hasCapability(PluginCapability.RUNTIME))
        assertTrue(ungranted.hasCapability(PluginCapability.DECLARATIVE))
        val granted = plugin(record(), mcpContent)
        assertTrue(granted.hasCapability(PluginCapability.MCP_STDIO))
    }

    @Test
    fun declaredCapabilities_onlyListsDeclared() {
        assertEquals(listOf(PluginCapability.MCP_STDIO), declaredCapabilities(mcpContent))
        assertTrue(declaredCapabilities(PluginContent()).isEmpty())
    }

    @Test
    fun declaredCapabilities_pagePluginListsHostApiCapabilities() {
        val pageContent = PluginContent(uiEntries = listOf(mockk(relaxed = true)))
        val declared = declaredCapabilities(pageContent)
        assertTrue(PluginCapability.FILE_ACCESS in declared)
        assertTrue(PluginCapability.CHAT_ACCESS in declared)
        assertTrue(PluginCapability.CLIPBOARD in declared)
        assertTrue(PluginCapability.TOOL_EXECUTION in declared)
        assertTrue(PluginCapability.NETWORK in declared)
        assertTrue(PluginCapability.PROVIDER_MANAGEMENT in declared)
        assertTrue(PluginCapability.PORT_FORWARDING in declared)
        // 纯声明式插件不列宿主 API 能力。
        assertTrue(declaredCapabilities(PluginContent()).none { it.highRisk })
    }

    @Test
    fun sourceIdentity_localPackageBoundToArchiveDigest() {
        val repo = "https://github.com/jieapi/demo"
        val same = pluginSourceIdentity(
            "local", null, null, null, false, repo, "a".repeat(64)
        )
        val sameAgain = pluginSourceIdentity(
            "local", null, null, null, false, repo, "a".repeat(64)
        )
        val impostor = pluginSourceIdentity(
            "local", null, null, null, false, repo, "c".repeat(64)
        )
        assertEquals(same, sameAgain)
        assertTrue(same != impostor)
    }

    @Test
    fun sourceIdentity_distinguishesOriginRepositoryAndOfficial() {
        val official = pluginSourceIdentity(
            "index", "hulicode.official", "https://example.com/index.json",
            "https://github.com/jieapi/demo", true, null
        )
        val customSameRepo = pluginSourceIdentity(
            "index", "custom", "https://example.com/index.json",
            "https://github.com/jieapi/demo", false, null
        )
        val local = pluginSourceIdentity(
            "local", null, null, null, false, "https://github.com/jieapi/demo"
        )
        assertTrue(official != customSameRepo)
        assertTrue(official != local)
        assertTrue(customSameRepo != local)
    }
}
