package com.hulicode.feature.backup.data

import com.hulicode.core.workspace.model.Workspace
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.backup.domain.ChatSessionDto
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupRepoBindingTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun chatSessionDtoCarriesRepoBindingFields() {
        val entity = ChatSessionEntity(
            id = "s1",
            title = "t",
            createdAt = 1,
            updatedAt = 2,
            repoPath = "/workspace/demo/.hulicode-session-repos/s1",
            repoOwnerSessionId = "s1"
        )
        val dto = entity.toDto()
        assertEquals("/workspace/demo/.hulicode-session-repos/s1", dto.repoPath)
        assertEquals("s1", dto.repoOwnerSessionId)

        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val restored = json.decodeFromString(
            ChatSessionDto.serializer(),
            json.encodeToString(ChatSessionDto.serializer(), dto)
        )
        assertEquals(dto.repoPath, restored.repoPath)
        assertEquals(dto.repoOwnerSessionId, restored.repoOwnerSessionId)
    }

    @Test
    fun sessionRepoBindingValidOnlyWhenDirectoryExistsUnderTargetWorkspace() {
        val workspaceDir = temp.newFolder("workspace")
        val workspace = Workspace(name = "demo", path = workspaceDir.absolutePath)
        val repoRoot = File(workspaceDir, ".hulicode-session-repos")
        val repoDir = File(repoRoot, "s1")
        assertTrue(repoDir.mkdirs())

        assertTrue(
            isSessionRepoBindingValid(
                workspace,
                sessionId = "s1",
                repoPath = repoDir.absolutePath,
                repoOwnerSessionId = "s1"
            )
        )
        // 目标设备没有对应目录（换机/未备份工作区文件）：绑定无效，应解除。
        assertFalse(
            isSessionRepoBindingValid(
                workspace,
                sessionId = "s2",
                repoPath = File(repoRoot, "s2").absolutePath,
                repoOwnerSessionId = "s2"
            )
        )
        // 归属不一致视为无效。
        assertFalse(
            isSessionRepoBindingValid(
                workspace,
                sessionId = "s1",
                repoPath = repoDir.absolutePath,
                repoOwnerSessionId = "other"
            )
        )
        // 工作区外路径一律无效。
        val outside = temp.newFolder("outside")
        assertFalse(
            isSessionRepoBindingValid(
                workspace,
                sessionId = "s1",
                repoPath = outside.absolutePath,
                repoOwnerSessionId = "s1"
            )
        )
    }
}
