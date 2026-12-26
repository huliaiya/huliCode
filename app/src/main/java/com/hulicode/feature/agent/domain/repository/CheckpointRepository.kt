package com.hulicode.feature.agent.domain.repository
import com.hulicode.feature.agent.domain.model.Checkpoint
import com.hulicode.feature.agent.domain.model.CheckpointFileSnapshot

interface CheckpointRepository {
    suspend fun insertCheckpoint(checkpoint: Checkpoint)
    suspend fun countSnapshot(checkpointId: String, filePath: String): Int
    suspend fun insertFileSnapshot(snapshot: CheckpointFileSnapshot)
    suspend fun getCheckpointsForSession(sessionId: String): List<Checkpoint>
    suspend fun getFileSnapshotsForCheckpoint(checkpointId: String): List<CheckpointFileSnapshot>
    suspend fun getCreatedFilePathsForSession(sessionId: String): List<String> = emptyList()
    suspend fun deleteFileSnapshotsForSession(sessionId: String)
    suspend fun deleteCheckpointsForSession(sessionId: String)
    suspend fun getCheckpointBySessionAndMessage(sessionId: String, messageId: String): Checkpoint?
}
