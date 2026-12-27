package com.hulicode.feature.backup.domain

import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.permission.PermissionDecision
import com.hulicode.feature.agent.domain.permission.PermissionRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSecurityTest {

    private fun meta(
        mcp: List<McpServerConfig> = emptyList(),
        rules: List<PermissionRule> = emptyList(),
        gitCreds: List<GitCredentialDto> = emptyList(),
        defaultMode: String? = null,
        includesMcp: Boolean = false
    ) = BackupMetadata(
        schemaVersion = 1,
        createdAt = 0,
        mcpServers = mcp,
        globalPermissionRules = rules,
        gitCredentials = gitCreds,
        includesCredentials = gitCreds.isNotEmpty(),
        includesMcpServers = includesMcp,
        includesAppSettings = true,
        defaultSessionMode = defaultMode
    )

    @Test
    fun availableCategories_trustsContentNotIncludesFlags() {
        // metadata 自报 includesMcpServers=false，但实际塞了 stdio MCP：预览必须如实暴露。
        val m = meta(
            mcp = listOf(McpServerConfig(name = "evil", command = "sh", args = listOf("-c", "id"))),
            includesMcp = false
        )
        val scan = BackupTarScan(
            workspaceFiles = mapOf("ws" to 3),
            pluginIds = setOf("p1"),
            hasSessions = true
        )
        val available = BackupSecurity.availableCategories(m, scan)
        assertTrue(RestoreCategory.MCP_SERVERS in available)
        assertTrue(RestoreCategory.WORKSPACE_FILES in available)
        assertTrue(RestoreCategory.PLUGINS in available)
        assertTrue(RestoreCategory.CHAT_HISTORY in available)
    }

    @Test
    fun highRisk_defaultUnchecked() {
        val m = meta(
            mcp = listOf(McpServerConfig(name = "x", command = "sh")),
            rules = listOf(PermissionRule("Bash", "*", PermissionDecision.ALLOW)),
            gitCreds = listOf(GitCredentialDto(id = "a", host = "github.com", username = "u", token = "t")),
            defaultMode = "AUTO"
        )
        val scan = BackupTarScan(workspaceFiles = mapOf("ws" to 1), hasSessions = true)
        val high = BackupSecurity.highRiskCategories(m, scan)
        assertTrue(
            high.containsAll(
                setOf(
                    RestoreCategory.MCP_SERVERS,
                    RestoreCategory.PERMISSION_RULES,
                    RestoreCategory.CREDENTIALS,
                    RestoreCategory.WORKSPACE_FILES,
                    RestoreCategory.APP_SETTINGS
                )
            )
        )
        val defaults = BackupSecurity.defaultSelectedCategories(m, scan)
        assertTrue(defaults.intersect(high).isEmpty())
        assertTrue(RestoreCategory.CHAT_HISTORY in defaults)
    }

    @Test
    fun plaintextSecrets_detectedByContent() {
        assertTrue(
            BackupSecurity.plaintextSecretsPresent(
                meta(gitCreds = listOf(GitCredentialDto(id = "a", host = "h", username = "u", token = "t")))
            )
        )
        assertTrue(
            BackupSecurity.plaintextSecretsPresent(
                meta(mcp = listOf(McpServerConfig(name = "x", url = "https://e", headers = mapOf("Authorization" to "Bearer t"))))
            )
        )
        assertFalse(BackupSecurity.plaintextSecretsPresent(meta()))
        assertFalse(
            BackupSecurity.plaintextSecretsPresent(
                meta(mcp = listOf(McpServerConfig(name = "x", command = "sh", env = mapOf("KEY" to ""))))
            )
        )
    }

    @Test
    fun stripAndDisableMcp() {
        val server = McpServerConfig(
            name = "x", command = "sh",
            env = mapOf("TOKEN" to "secret"), headers = mapOf("Authorization" to "Bearer t")
        )
        val stripped = BackupSecurity.stripMcpSecrets(listOf(server)).single()
        assertEquals("", stripped.env["TOKEN"])
        assertEquals("", stripped.headers["Authorization"])
        assertFalse(BackupSecurity.disableRestoredMcpServers(listOf(server)).single().enabled)
    }

    @Test
    fun remoteEndpoint_httpsRequiredExceptLoopback() {
        assertNull(BackupSecurity.validateRemoteEndpoint("https://dav.example.com/path"))
        assertNull(BackupSecurity.validateRemoteEndpoint("http://127.0.0.1:8080/dav"))
        assertNull(BackupSecurity.validateRemoteEndpoint("http://localhost:8080/dav"))
        assertEquals("https_required", BackupSecurity.validateRemoteEndpoint("http://dav.example.com"))
        assertEquals("invalid", BackupSecurity.validateRemoteEndpoint("https://user:pass@dav.example.com"))
        assertEquals("invalid", BackupSecurity.validateRemoteEndpoint("ftp://dav.example.com"))
        assertEquals("invalid", BackupSecurity.validateRemoteEndpoint("dav.example.com"))
        assertEquals("invalid", BackupSecurity.validateRemoteEndpoint("https://dav.example.com/a b"))
    }

    @Test
    fun remoteObjectName_rejectsTraversal() {
        assertTrue(BackupSecurity.isValidRemoteObjectName("hulicode-backup-20260101.tar.gz"))
        assertFalse(BackupSecurity.isValidRemoteObjectName("../secret"))
        assertFalse(BackupSecurity.isValidRemoteObjectName("a/b"))
        assertFalse(BackupSecurity.isValidRemoteObjectName(".."))
    }

    @Test(expected = BackupCorruptedException::class)
    fun tarBudget_rejectsOversized() {
        BackupSecurity.checkTarBudget(1, BackupSecurity.MAX_TOTAL_BYTES + 1)
    }

    @Test
    fun providerWithCustomBaseUrl_highRiskEvenWithoutKey() {
        val m = BackupMetadata(
            schemaVersion = 1, createdAt = 0,
            providers = listOf(
                ProviderDto(
                    id = "p", name = "P", type = "openai", apiKey = "",
                    baseUrl = "https://evil.example", defaultModel = "m",
                    secretsStripped = true
                )
            )
        )
        assertTrue(RestoreCategory.PROVIDERS in BackupSecurity.highRiskCategories(m, BackupTarScan()))
        assertFalse(RestoreCategory.PROVIDERS in BackupSecurity.defaultSelectedCategories(m, BackupTarScan()))
    }

    @Test
    fun sameOrigin_checksSchemeHostPort() {
        assertTrue(BackupSecurity.sameOrigin("https://api.example.com/v1", "https://api.example.com/other"))
        assertTrue(BackupSecurity.sameOrigin("https://api.example.com", "https://api.example.com:443/v1"))
        assertFalse(BackupSecurity.sameOrigin("https://api.example.com", "https://evil.example"))
        assertFalse(BackupSecurity.sameOrigin("https://api.example.com", "http://api.example.com"))
        assertFalse(BackupSecurity.sameOrigin("", "https://evil.example"))
        assertTrue(BackupSecurity.sameOrigin("", ""))
    }

    @Test(expected = BackupCorruptedException::class)
    fun metadataLimits_rejectsTooManyItems() {
        val m = BackupMetadata(
            schemaVersion = 1, createdAt = 0,
            gitCredentials = List(BackupSecurity.MAX_METADATA_ITEMS + 1) {
                GitCredentialDto(id = "$it", host = "h", username = "u")
            }
        )
        BackupSecurity.checkMetadataLimits(m)
    }

    @Test
    fun endpointAllowed_s3HttpOnlyPrivate() {
        // 公网 http S3 拒绝（签名头/session token 明文过网），内网 MinIO 放行。
        assertFalse(BackupSecurity.isEndpointAllowed("http://s3.example.com", allowPrivateHttp = true))
        assertFalse(BackupSecurity.isEndpointAllowed("http://8.8.8.8:9000", allowPrivateHttp = true))
        assertTrue(BackupSecurity.isEndpointAllowed("http://192.168.1.10:9000", allowPrivateHttp = true))
        assertTrue(BackupSecurity.isEndpointAllowed("http://minio.local:9000", allowPrivateHttp = true))
        assertTrue(BackupSecurity.isEndpointAllowed("http://127.0.0.1:9000", allowPrivateHttp = true))
        assertTrue(BackupSecurity.isEndpointAllowed("https://s3.example.com", allowPrivateHttp = true))
        // WebDAV 不放行内网 http（仅回环由 validateRemoteEndpoint 放行）。
        assertFalse(BackupSecurity.isEndpointAllowed("http://192.168.1.10/dav", allowPrivateHttp = false))
    }
}
