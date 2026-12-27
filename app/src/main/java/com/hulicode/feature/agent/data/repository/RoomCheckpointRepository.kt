package com.hulicode.feature.agent.data.repository
import com.hulicode.feature.agent.data.local.dao.CheckpointDao
import com.hulicode.feature.agent.data.local.entity.toDomain
import com.hulicode.feature.agent.data.local.entity.toEntity
import com.hulicode.feature.agent.domain.model.Checkpoint
import com.hulicode.feature.agent.domain.model.CheckpointFileSnapshot
import com.hulicode.feature.agent.domain.repository.CheckpointRepository
import com.hulicode.feature.agent.domain.session.DeletedSessionRegistry
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomCheckpointRepository @Inject constructor(
    private val dao: CheckpointDao,
    private val deletedSessions: DeletedSessionRegistry = DeletedSessionRegistry()
) : CheckpointRepository {

    override suspend fun insertCheckpoint(checkpoint: Checkpoint) {
        if (deletedSessions.isDeleted(checkpoint.sessionId)) return
        dao.insertCheckpoint(checkpoint.toEntity())
    }

    override suspend fun countSnapshot(checkpointId: String, filePath: String): Int =
        dao.countSnapshot(checkpointId, filePath)

    override suspend fun insertFileSnapshot(snapshot: CheckpointFileSnapshot) {
        // 快照本身不带 sessionId，此前直插绕过墓碑：会话已删/检查点
        // 被墓碑拦截时快照仍落库成孤儿。先验父检查点存在且其会话未删。
        val parent = dao.getCheckpointById(snapshot.checkpointId) ?: return
        if (deletedSessions.isDeleted(parent.sessionId)) return
        dao.insertFileSnapshot(snapshot.toEntity())
    }

    override suspend fun getCheckpointsForSession(sessionId: String): List<Checkpoint> =
        dao.getCheckpointsForSession(sessionId).map { it.toDomain() }

    override suspend fun getFileSnapshotsForCheckpoint(checkpointId: String): List<CheckpointFileSnapshot> =
        dao.getFileSnapshotsForCheckpoint(checkpointId).map { it.toDomain() }

    override suspend fun getCreatedFilePathsForSession(sessionId: String): List<String> =
        dao.getCreatedFilePathsForSession(sessionId)

    override suspend fun deleteFileSnapshotsForSession(sessionId: String) =
        dao.deleteFileSnapshotsForSession(sessionId)

    override suspend fun deleteCheckpointsForSession(sessionId: String) =
        dao.deleteCheckpointsForSession(sessionId)

    override suspend fun getCheckpointBySessionAndMessage(sessionId: String, messageId: String): Checkpoint? =
        dao.getCheckpointBySessionAndMessage(sessionId, messageId)?.toDomain()
}
