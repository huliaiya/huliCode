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
        deletedSessions.writeIfAlive(listOf(checkpoint.sessionId)) {
            dao.insertCheckpoint(checkpoint.toEntity())
        }
    }

    override suspend fun countSnapshot(checkpointId: String, filePath: String): Int =
        dao.countSnapshot(checkpointId, filePath)

    override suspend fun insertFileSnapshot(snapshot: CheckpointFileSnapshot) {
        // 快照本身不带 sessionId：先验父检查点存在，再持墓碑门复查父
        // 检查点仍在且会话未删后落库。父检查点在门外查到、删会话在
        // 落库前清掉检查点时，门内复查能拦住孤儿快照。
        val parent = dao.getCheckpointById(snapshot.checkpointId) ?: return
        deletedSessions.writeIfAlive(listOf(parent.sessionId)) {
            if (dao.getCheckpointById(snapshot.checkpointId) != null) {
                dao.insertFileSnapshot(snapshot.toEntity())
            }
        }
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
