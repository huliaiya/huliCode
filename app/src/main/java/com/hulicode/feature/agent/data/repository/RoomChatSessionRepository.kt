package com.hulicode.feature.agent.data.repository

import com.hulicode.feature.agent.data.local.dao.ChatSessionDao
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.agent.data.local.entity.toEntity
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.session.DeletedSessionRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomChatSessionRepository @Inject constructor(
    private val dao: ChatSessionDao,
    private val deletedSessions: DeletedSessionRegistry = DeletedSessionRegistry()
) : ChatSessionRepository {

    /**
     * 墓碑守卫下沉到仓储层：PlanModeTool/PlanApprovalManager/会话 fork 等
     * 直写 upsert 的路径同样拒绝复活已删除会话；父会话已删时新派生的
     * 子会话也不落盘（否则成孤儿）。
     */
    override suspend fun upsert(session: ChatSession) {
        // 检查墓碑与落库持同一道门：与落墓碑原子互斥，不再 check-then-write 复活。
        val written = deletedSessions.writeIfAlive(listOf(session.id, session.parentId)) {
            dao.upsert(session.toEntity())
        }
        if (!written) {
            FileLogger.w("RoomChatSessionRepository", "拒绝复活已删除会话: ${session.id}")
        }
    }

    override fun getAllStandardSessionsFlow(): Flow<List<ChatSession>> =
        dao.getAllStandardSessionsFlow().toDomainFlow()

    override fun getAllSessionsByWorkspaces(workspacePaths: List<String>): Flow<List<ChatSession>> =
        dao.getAllSessionsByWorkspaces(workspacePaths).toDomainFlow()

    override suspend fun moveSessionsToWorkspace(sessionIds: List<String>, targetWorkspacePath: String): Int =
        dao.moveSessionsToWorkspace(sessionIds, targetWorkspacePath)

    override suspend fun moveSessionsToLegacyWorkspace(sessionIds: List<String>, targetWorkspacePath: String): Int =
        dao.moveSessionsToLegacyWorkspace(sessionIds, targetWorkspacePath)

    override suspend fun moveSessionsToWorkspaceRef(
        sessionIds: List<String>,
        targetWorkspacePath: String,
        backendInstanceId: String,
        workspaceId: String
    ): Int = dao.moveSessionsToWorkspaceRef(sessionIds, targetWorkspacePath, backendInstanceId, workspaceId)

    override fun getAllSessionsByWorkspaceRef(backendInstanceId: String, workspaceId: String): Flow<List<ChatSession>> =
        dao.getAllSessionsByWorkspaceRef(backendInstanceId, workspaceId).toDomainFlow()

    override fun getAllSessionsByBackendWorkspaces(
        backendInstanceId: String,
        workspaceIds: List<String>,
        legacyPaths: List<String>
    ): Flow<List<ChatSession>> =
        dao.getAllSessionsByBackendWorkspaces(backendInstanceId, workspaceIds, legacyPaths).toDomainFlow()

    override suspend fun getAllSessionsByBackendWorkspacesOnce(
        backendInstanceId: String,
        workspaceIds: List<String>,
        legacyPaths: List<String>
    ): List<ChatSession> =
        dao.getAllSessionsByBackendWorkspacesOnce(backendInstanceId, workspaceIds, legacyPaths).toDomainList()

    override fun getRootSessionsByWorkspaceRef(backendInstanceId: String, workspaceId: String): Flow<List<ChatSession>> =
        dao.getRootSessionsByWorkspaceRef(backendInstanceId, workspaceId).toDomainFlow()

    override suspend fun getAllSessionsByWorkspaceOnce(workspacePath: String): List<ChatSession> =
        dao.getAllSessionsByWorkspaceOnce(workspacePath).toDomainList()

    override suspend fun getRootSessionsByWorkspaceOnce(workspacePath: String): List<ChatSession> =
        dao.getRootSessionsByWorkspaceOnce(workspacePath).toDomainList()

    override suspend fun getEmptyRootSessionByWorkspace(workspacePath: String): ChatSession? =
        dao.getEmptyRootSessionByWorkspace(workspacePath)?.toDomain()

    override suspend fun getLatestRootSessionByWorkspace(workspacePath: String): ChatSession? =
        dao.getLatestRootSessionByWorkspace(workspacePath)?.toDomain()

    override suspend fun getAllSessionsByWorkspaceRefOnce(
        backendInstanceId: String,
        workspaceId: String
    ): List<ChatSession> =
        dao.getAllSessionsByWorkspaceRefOnce(backendInstanceId, workspaceId).toDomainList()

    override suspend fun getRootSessionsByWorkspaceRefOnce(
        backendInstanceId: String,
        workspaceId: String
    ): List<ChatSession> =
        dao.getRootSessionsByWorkspaceRefOnce(backendInstanceId, workspaceId).toDomainList()

    override suspend fun getLatestRootSessionByWorkspaceRef(
        backendInstanceId: String,
        workspaceId: String
    ): ChatSession? =
        dao.getLatestRootSessionByWorkspaceRef(backendInstanceId, workspaceId)?.toDomain()

    override suspend fun getEmptyRootSessionByWorkspaceRef(
        backendInstanceId: String,
        workspaceId: String
    ): ChatSession? =
        dao.getEmptyRootSessionByWorkspaceRef(backendInstanceId, workspaceId)?.toDomain()

    override suspend fun getEmptyRootSessionsByWorkspaceRefOrLegacy(
        backendInstanceId: String,
        workspaceId: String,
        workspacePath: String
    ): List<ChatSession> =
        dao.getEmptyRootSessionsByWorkspaceRefOrLegacy(backendInstanceId, workspaceId, workspacePath).toDomainList()

    override suspend fun deleteByWorkspaceRef(backendInstanceId: String, workspaceId: String) =
        dao.deleteByWorkspaceRef(backendInstanceId, workspaceId)

    override suspend fun getLegacySessionsByWorkspaceOnce(workspacePath: String): List<ChatSession> =
        dao.getLegacySessionsByWorkspaceOnce(workspacePath).toDomainList()

    override suspend fun claimLegacySessions(
        sessionIds: List<String>,
        backendInstanceId: String,
        workspaceId: String
    ): Int = dao.claimLegacySessions(sessionIds, backendInstanceId, workspaceId)

    override suspend fun migrateBackendInstanceId(
        workspaceId: String,
        workspacePath: String,
        instancePrefix: String,
        newInstanceId: String
    ): Int = dao.migrateBackendInstanceId(workspaceId, workspacePath, instancePrefix, newInstanceId)

    override suspend fun legacyProfileRescueCandidates(
        workspacePath: String,
        expectedOldInstanceIds: List<String>
    ): List<ChatSession> =
        if (expectedOldInstanceIds.isEmpty()) emptyList()
        else dao.getLegacyProfileRescueCandidates(workspacePath, expectedOldInstanceIds)
            .toDomainList()

    override suspend fun rescueLegacyProfileSessions(
        workspacePath: String,
        newWorkspaceId: String,
        newInstanceId: String,
        expectedOldInstanceIds: List<String>
    ): Int =
        if (expectedOldInstanceIds.isEmpty()) 0
        else dao.rescueLegacyProfileSessions(
            workspacePath, newWorkspaceId, newInstanceId, expectedOldInstanceIds
        )

    override suspend fun hasConflictingWorkspaceOnPath(
        path: String,
        instanceId: String,
        id: String
    ): Boolean = dao.hasConflictingWorkspaceOnPath(path, instanceId, id)

    override suspend fun getSubSessionsByParentOnce(parentId: String): List<ChatSession> =
        dao.getSubSessionsByParentOnce(parentId).toDomainList()

    override suspend fun getAllOnce(): List<ChatSession> = dao.getAllOnce().toDomainList()

    override suspend fun getById(id: String): ChatSession? = dao.getById(id)?.toDomain()

    override suspend fun getByIdAndWorkspaceRef(
        id: String,
        backendInstanceId: String,
        workspaceId: String
    ): ChatSession? = dao.getByIdAndWorkspaceRef(id, backendInstanceId, workspaceId)?.toDomain()

    override fun getByIdFlow(id: String): Flow<ChatSession?> = dao.getByIdFlow(id).map { it?.toDomain() }

    override suspend fun updateTitle(id: String, title: String) = dao.updateTitle(id, title)

    override suspend fun touch(id: String, updatedAt: Long) = dao.touch(id, updatedAt)

    override suspend fun updatePinned(id: String, pinned: Boolean) = dao.updatePinned(id, pinned)

    override suspend fun delete(id: String) = dao.delete(id)

    override suspend fun deleteByWorkspace(workspacePath: String) = dao.deleteByWorkspace(workspacePath)

    override suspend fun updateProviderModel(id: String, providerId: String?, model: String?) =
        dao.updateProviderModel(id, providerId, model)

    override suspend fun changeProviderModel(id: String, providerId: String, model: String): ChatSession? =
        dao.changeProviderModel(id, providerId, model)?.toDomain()

    override suspend fun changeMode(id: String, mode: AgentMode): AgentMode? = dao.changeMode(id, mode)

    override suspend fun updateReasoningEffort(id: String, effort: String) = dao.updateReasoningEffort(id, effort)

    override suspend fun updateFastMode(id: String, enabled: Boolean) = dao.updateFastMode(id, enabled)

    override suspend fun updateGoal(
        id: String,
        goal: String?,
        status: GoalStatus?,
        startInput: Int,
        startOutput: Int
    ) = dao.updateGoal(id, goal, status?.name, startInput, startOutput)

    override suspend fun updateGoalStatus(id: String, status: GoalStatus?) =
        dao.updateGoalStatus(id, status?.name)

    override suspend fun incrementGoalTurn(id: String) = dao.incrementGoalTurn(id)

    override suspend fun addTokenUsage(id: String, inputTokens: Int, outputTokens: Int) =
        dao.addTokenUsage(id, inputTokens, outputTokens)

    override suspend fun updateLastInputTokens(id: String, lastInputTokens: Int) =
        dao.updateLastInputTokens(id, lastInputTokens)

    override suspend fun updateWorkflow(id: String, workflowId: String?, workflowState: String?) =
        dao.updateWorkflow(id, workflowId, workflowState)

    override suspend fun updateWorkflowState(id: String, workflowState: String?) =
        dao.updateWorkflowState(id, workflowState)

    override suspend fun updateRepoBinding(id: String, repoPath: String?, repoOwnerSessionId: String?) =
        dao.updateRepoBinding(id, repoPath, repoOwnerSessionId)

    override suspend fun updateExtraRepoPaths(id: String, extraRepoPaths: String?) =
        dao.updateExtraRepoPaths(id, extraRepoPaths)

    override suspend fun countByRepoPath(repoPath: String, excludeSessionId: String): Int =
        dao.countByRepoPath(repoPath, excludeSessionId)

    private fun Flow<List<ChatSessionEntity>>.toDomainFlow(): Flow<List<ChatSession>> =
        map { sessions -> sessions.toDomainList() }

    private fun List<ChatSessionEntity>.toDomainList(): List<ChatSession> = map { it.toDomain() }
}
