package com.hulicode.feature.backup.domain

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 旧版本备份兼容：新字段缺省取默认值、未知字段忽略、新字段完整往返。 */
class BackupMetadataCompatTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun legacyMetadata_defaultsNewFields() {
        val legacy = json.decodeFromString<BackupMetadata>(
            """{"schemaVersion":55,"createdAt":1700000000000,"providers":[]}"""
        )
        assertEquals(BACKUP_FORMAT_VERSION, legacy.formatVersion)
        assertFalse(legacy.includesSecrets)
        assertTrue(legacy.strippedSecrets)
        assertTrue(legacy.modelParameters.isEmpty())
        assertTrue(legacy.skills.isEmpty())
        assertTrue(legacy.memoryFiles.isEmpty())
        assertTrue(legacy.promptFiles.isEmpty())
        assertTrue(legacy.plugins.isEmpty())
        assertFalse(legacy.includesCredentials)
        assertTrue(legacy.gitCredentials.isEmpty())
        assertTrue(legacy.genericCredentials.isEmpty())
        assertEquals("STABLE", legacy.updateChannel)
        assertEquals(3, legacy.sftpChannelLimit)
        assertTrue(legacy.sandboxKeepaliveEnabled)
    }

    @Test
    fun legacyMetadata_ignoresUnknownFields() {
        val restored = json.decodeFromString<BackupMetadata>(
            """{"schemaVersion":55,"createdAt":0,"futureField":{"a":1},"anotherUnknown":true}"""
        )
        assertEquals(0, restored.createdAt)
    }

    @Test
    fun newFields_roundTrip() {
        val metadata = BackupMetadata(
            schemaVersion = 72,
            createdAt = 123,
            providers = listOf(
                ProviderDto(id = "p", name = "P", type = "openai", baseUrl = "https://x", defaultModel = "m")
            ),
            modelParameters = listOf(
                ModelParameterDto(key = "p:m", id = "m", providerId = "p", contextTokens = 128000, inputCostUsdPerM = 0.5)
            ),
            skills = listOf(SkillFileDto(path = "skills/my-skill/SKILL.md", content = "# My Skill")),
            memoryFiles = listOf(NamedFileDto(path = "pref.md", content = "body")),
            promptFiles = listOf(PromptFileDto(path = "01-custom.md", content = "custom rules")),
            plugins = listOf(PluginConfigDto(id = "demo", version = "1.0", enabled = true, installedAt = 0, origin = "local", archiveSha256 = "a", manifestSha256 = "b")),
            includesSecrets = false,
            strippedSecrets = true,
            includesCredentials = true,
            genericCredentials = listOf(
                GenericCredentialDto(id = "g1", name = "srv", server = "example.com", secret = "s3cret", type = "TOKEN", createdAt = 7)
            )
        )
        val restored = json.decodeFromString<BackupMetadata>(json.encodeToString(BackupMetadata.serializer(), metadata))

        assertEquals(metadata, restored)
        assertEquals(1, restored.modelParameters.size)
        assertEquals("# My Skill", restored.skills.single().content)
        assertEquals("custom rules", restored.promptFiles.single().content)
        assertEquals("demo", restored.plugins.single().id)
    }

    @Test
    fun legacySnapshot_preservesNewFields() {
        val snapshot = BackupSnapshot(
            schemaVersion = 55,
            createdAt = 0,
            defaultProviderId = "p",
            defaultModel = "m",
            formatVersion = BACKUP_FORMAT_VERSION
        )
        val restored = json.decodeFromString<BackupSnapshot>(json.encodeToString(BackupSnapshot.serializer(), snapshot))

        assertEquals("p", restored.defaultProviderId)
        assertEquals("m", restored.defaultModel)
        assertEquals(BACKUP_FORMAT_VERSION, restored.formatVersion)
        assertFalse(restored.includesSecrets)
    }
}
