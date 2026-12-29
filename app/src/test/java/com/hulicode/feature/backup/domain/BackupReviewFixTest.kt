package com.hulicode.feature.backup.domain

import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.RootfsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 备份审查修复的回归测试：秘密扫描、执行面高危、目标一致性、临时文件。 */
class BackupReviewFixTest {

    private fun meta(
        executionMode: String? = null,
        activeBackendId: String? = null,
        providers: List<ProviderDto> = emptyList(),
        genericCredentials: List<GenericCredentialDto> = emptyList()
    ) = BackupMetadata(
        schemaVersion = 1,
        createdAt = 0,
        includesAppSettings = true,
        executionMode = executionMode,
        activeBackendId = activeBackendId,
        providers = providers,
        genericCredentials = genericCredentials
    )

    @Test
    fun executionSurface_isHighRiskAndUncheckedByDefault() {
        for (m in listOf(
            meta(executionMode = "LOCAL_PROOT"),
            meta(activeBackendId = "some-backend")
        )) {
            val high = BackupSecurity.highRiskCategories(m, BackupTarScan())
            assertTrue(RestoreCategory.APP_SETTINGS in high)
            assertTrue(
                BackupSecurity.defaultSelectedCategories(m, BackupTarScan())
                    .intersect(high).isEmpty()
            )
        }
    }

    @Test
    fun nonRollbackableCategories_intersectsAvailable() {
        val m = meta(
            genericCredentials = listOf(
                GenericCredentialDto(id = "g", name = "n", secret = "s")
            )
        )
        val result = BackupSecurity.nonRollbackableCategories(m, BackupTarScan())
        assertTrue(RestoreCategory.CREDENTIALS in result)
        assertFalse(RestoreCategory.WORKSPACE_FILES in result)
    }

    @Test
    fun sensitiveWorkspacePath_coversKnownSecretFiles() {
        val sensitive = listOf(
            listOf(".npmrc"),
            listOf(".aws", "credentials"),
            listOf("id_ecdsa"),
            listOf("certs", "release.p12"),
            listOf("certs", "release.pfx"),
            listOf("kubeconfig"),
            listOf(".docker", "config.json"),
            listOf(".cargo", "credentials.toml"),
            listOf(".env.local"),
            listOf(".ssh", "config")
        )
        sensitive.forEach {
            assertTrue(it.toString(), BackupSecurity.isSensitiveWorkspacePath(it))
        }
        val safe = listOf(
            listOf(".env.example"),
            listOf("id_ed25519.pub"),
            listOf("src", "Main.kt"),
            listOf("README.md")
        )
        safe.forEach {
            assertFalse(it.toString(), BackupSecurity.isSensitiveWorkspacePath(it))
        }
    }

    @Test
    fun attachmentsRedacted_clearsPathAndTokenKeepsName() {
        val dto = AgentMessageDto(
            id = "m1",
            sessionId = "s1",
            role = "user",
            content = "hi",
            timestamp = 0,
            attachmentsJson = """[{"fileName":"a.txt","localPath":"/data/x/a.txt",""" +
                """"externalSelectionToken":"tok-123"}]"""
        )
        val redacted = BackupSecurity.redactMessageForPlaintext(dto)
        val json = redacted.attachmentsJson.orEmpty()
        assertTrue(json.contains("a.txt"))
        assertFalse(json.contains("/data/x/a.txt"))
        assertFalse(json.contains("tok-123"))
    }

    @Test
    fun sessionRedacted_tokenInPathMaskedNormalPathKept() {
        val token = "sk-" + "a".repeat(32)
        val dto = ChatSessionDto(
            id = "s1",
            title = "t",
            createdAt = 0,
            updatedAt = 0,
            workspacePath = "/home/user/$token/project",
            repoPath = "/home/user/project"
        )
        val redacted = BackupSecurity.redactSessionForPlaintext(dto)
        assertFalse(redacted.workspacePath.contains(token))
        assertEquals("/home/user/project", redacted.repoPath)
    }

    @Test
    fun incidentalFields_redactedThenScanClean_knownSecretStillDetected() {
        val token = "sk-" + "b".repeat(32)
        val provider = ProviderDto(
            id = "p1",
            name = "n",
            type = "openai",
            baseUrl = "https://example.com",
            defaultModel = "m",
            dashboardScriptPath = "/scripts/$token.js"
        )
        val dirty = meta(providers = listOf(provider))
        assertTrue(BackupSecurity.plaintextSecretsPresent(dirty))
        val cleaned = BackupSecurity.redactConfigFilesForPlaintext(dirty)
        assertFalse(BackupSecurity.plaintextSecretsPresent(cleaned))

        // 已知秘密字段不靠附带字段脱敏放行。
        val withKey = meta(providers = listOf(provider.copy(apiKey = token)))
        val stillDirty = BackupSecurity.redactConfigFilesForPlaintext(withKey)
        assertTrue(BackupSecurity.plaintextSecretsPresent(stillDirty))
    }

    @Test
    fun extraSectionsIncidentalSecrets_redactedThenScanClean() {
        val token = "sk-" + "c".repeat(32)
        val dirty = meta().copy(
            backupTargets = listOf(
                BackupTargetDto(
                    id = "t1",
                    name = "nas $token",
                    type = "WEBDAV",
                    endpoint = "https://example.com/dav",
                    basePath = "/backup/$token",
                    username = "alice"
                )
            ),
            imBridge = ImBridgeDto(
                configJson = "{\"accounts\":[{\"id\":\"a1\"," +
                    "\"externalId\":\"https://qyapi.example.com/send?key=webhook-secret-123\"," +
                    "\"label\":\"bot $token\",\"botToken\":\"tok-456\"}]}",
                bindingsJson = "{\"peer1\":{\"peerId\":\"peer1\"," +
                    "\"title\":\"chat $token\"}}"
            ),
            sshLoginKeys = listOf(
                SshLoginKeyDto(id = "k1", name = "key $token")
            )
        )
        assertTrue(BackupSecurity.plaintextSecretsPresent(dirty))
        val cleaned = BackupSecurity.redactConfigFilesForPlaintext(dirty)
        assertFalse(BackupSecurity.plaintextSecretsPresent(cleaned))
        val cleanedText = cleaned.backupTargets.toString() +
            cleaned.imBridge.toString() + cleaned.sshLoginKeys.toString()
        assertFalse(cleanedText.contains(token))
        assertFalse(cleanedText.contains("webhook-secret-123"))
        assertFalse(cleanedText.contains("tok-456"))
        // 畸形 IM JSON fail-closed：扫描命中、脱敏丢弃。
        val malformed = meta().copy(
            imBridge = ImBridgeDto(configJson = "{not-json")
        )
        assertTrue(BackupSecurity.plaintextSecretsPresent(malformed))
        assertEquals(
            "",
            BackupSecurity.redactConfigFilesForPlaintext(malformed)
                .imBridge?.configJson
        )
    }

    @Test
    fun profileEnvInheritance_requiresIdenticalProfile() {
        val existing = ContainerProfile(
            id = "p1",
            name = "dev",
            rootfsSource = RootfsSource.Asset("rootfs.tar"),
            shellPath = "/bin/sh",
            env = mapOf("TOKEN" to "secret"),
            isBuiltin = false
        )
        val stripped = existing.copy(env = mapOf("TOKEN" to ""))
        assertTrue(BackupSecurity.canInheritProfileEnv(existing, stripped))
        assertFalse(
            BackupSecurity.canInheritProfileEnv(
                existing,
                stripped.copy(extraBindings = listOf("/sdcard:/mnt"))
            )
        )
        assertFalse(
            BackupSecurity.canInheritProfileEnv(
                existing,
                stripped.copy(extraArgs = listOf("-k", "x"))
            )
        )
        assertFalse(
            BackupSecurity.canInheritProfileEnv(
                existing,
                stripped.copy(rootfsSource = RootfsSource.LocalFile("content://evil"))
            )
        )
    }

    @Test
    fun remoteObjectNames_requireTargetScope() {
        assertEquals(
            "a.tar.gz",
            BackupSecurity.remoteObjectNameFromS3Key("backups/a.tar.gz", "backups")
        )
        assertNull(BackupSecurity.remoteObjectNameFromS3Key("a.tar.gz", "backups"))
        assertNull(
            BackupSecurity.remoteObjectNameFromS3Key("backups/sub/a.tar.gz", "backups")
        )

        val decode: (String) -> String = { it }
        assertEquals(
            "a.tar.gz",
            BackupSecurity.remoteObjectNameFromWebDavHref(
                "https://dav.example.com/dav/backups/a.tar.gz",
                "https://dav.example.com/dav",
                "backups",
                decode
            )
        )
        assertNull(
            BackupSecurity.remoteObjectNameFromWebDavHref(
                "https://evil.example.com/dav/backups/a.tar.gz",
                "https://dav.example.com/dav",
                "backups",
                decode
            )
        )
        assertNull(
            BackupSecurity.remoteObjectNameFromWebDavHref(
                "/dav/other/a.tar.gz",
                "https://dav.example.com/dav",
                "backups",
                decode
            )
        )
        assertTrue(BackupSecurity.isValidRemoteBasePath("backups/phone"))
        assertFalse(BackupSecurity.isValidRemoteBasePath("../escape"))
        assertFalse(BackupSecurity.isValidRemoteBasePath("a\\b"))
    }

    @Test
    fun tempFiles_nameMatchAndSecureDelete() {
        assertTrue(BackupTempFiles.isBackupTempName("backup123.tmp"))
        assertTrue(BackupTempFiles.isBackupTempName("netrestore9.tar.gz"))
        assertTrue(BackupTempFiles.isBackupTempName("restore-journal-1"))
        assertFalse(BackupTempFiles.isBackupTempName("notes.txt"))

        val dir = Files.createTempDirectory("backup-temp-test").toFile()
        try {
            val file = File(dir, "backup1.tmp").apply { writeText("secret") }
            assertTrue(BackupTempFiles.secureDelete(file))
            assertFalse(file.exists())

            val target = File(dir, "target.txt").apply { writeText("keep") }
            val link = File(dir, "backup2.tmp")
            Files.createSymbolicLink(link.toPath(), target.toPath())
            assertTrue(BackupTempFiles.secureDelete(link))
            assertFalse(Files.isSymbolicLink(link.toPath()))
            assertTrue(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
