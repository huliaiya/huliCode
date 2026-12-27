package com.hulicode.feature.agent.data.repository

import com.hulicode.feature.agent.data.local.dao.CheckpointDao
import com.hulicode.feature.agent.data.local.entity.CheckpointEntity
import com.hulicode.feature.agent.data.local.entity.CheckpointFileSnapshotEntity
import com.hulicode.feature.agent.domain.model.Checkpoint
import com.hulicode.feature.agent.domain.model.CheckpointFileSnapshot
import com.hulicode.feature.agent.domain.session.DeletedSessionRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 检查点快照不得绕过已删除会话墓碑落库成孤儿。 */
class RoomCheckpointRepositoryTest {

    private class FakeDao : CheckpointDao {
        val checkpoints = mutableMapOf<String, CheckpointEntity>()
        val snapshots = mutableListOf<CheckpointFileSnapshotEntity>()

        override suspend fun insertCheckpoint(checkpoint: CheckpointEntity) {
            checkpoints[checkpoint.id] = checkpoint
        }

        override suspend fun insertFileSnapshot(snapshot: CheckpointFileSnapshotEntity) {
            snapshots += snapshot
        }

        override suspend fun getCheckpointsForSession(sessionId: String) =
            checkpoints.values.filter { it.sessionId == sessionId }

        override suspend fun getCheckpointBySessionAndMessage(
            sessionId: String,
            messageId: String
        ) = checkpoints.values.firstOrNull {
            it.sessionId == sessionId && it.userMessageId == messageId
        }

        override suspend fun getCheckpointById(checkpointId: String) =
            checkpoints[checkpointId]

        override suspend fun getFileSnapshotsForCheckpoint(checkpointId: String) =
            snapshots.filter { it.checkpointId == checkpointId }

        override suspend fun countSnapshot(checkpointId: String, filePath: String) =
            snapshots.count { it.checkpointId == checkpointId && it.filePath == filePath }

        override suspend fun getCreatedFilePathsForSession(sessionId: String) =
            emptyList<String>()

        override suspend fun deleteFileSnapshotsForSession(sessionId: String) = Unit

        override suspend fun deleteCheckpointsForSession(sessionId: String) = Unit

        override suspend fun deleteCheckpointsBefore(cutoffTimestamp: Long) = Unit
    }

    private fun snapshot(checkpointId: String) = CheckpointFileSnapshot(
        id = "snap-$checkpointId",
        checkpointId = checkpointId,
        filePath = "/tmp/a.kt",
        snapshotRelativePath = "a.kt",
        changeType = "MODIFY"
    )

    @Test
    fun insertFileSnapshot_parentMissingOrSessionDeleted_isDropped() = runBlocking {
        val dao = FakeDao()
        val registry = DeletedSessionRegistry()
        val repo = RoomCheckpointRepository(dao, registry)

        // 父检查点不存在（被墓碑拦截/已删）：快照不落库。
        repo.insertFileSnapshot(snapshot("missing"))
        assertTrue(dao.snapshots.isEmpty())

        // 父检查点在、会话未删：正常落库。
        repo.insertCheckpoint(Checkpoint("cp1", "s1", "m1", "hi"))
        repo.insertFileSnapshot(snapshot("cp1"))
        assertEquals(1, dao.snapshots.size)

        // 会话已删：后续快照被墓碑拦截。
        registry.markDeleted(listOf("s1"))
        repo.insertFileSnapshot(snapshot("cp1").copy(id = "snap-late"))
        assertEquals(1, dao.snapshots.size)
    }
}
