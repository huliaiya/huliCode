package com.hulicode.feature.agent.presentation.run

import com.hulicode.core.workspace.model.BrowserWorkspaceToken
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.subagent.AgentDefinition
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.agent.domain.workflow.AgentEvent
import com.hulicode.feature.agent.domain.workflow.LlmCallStats
import com.hulicode.feature.agent.domain.workflow.SessionRef
import com.hulicode.feature.agent.domain.workflow.TurnAttachment
import com.hulicode.feature.agent.domain.workflow.TurnPersistence
import com.hulicode.feature.agent.domain.workflow.WorkflowTurnContext
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.permission.PermissionRulesRepository
import com.hulicode.feature.agent.domain.permission.deniedWholeTools
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 一次运行交给工作流的上下文与可用工具集；[goalActive] 记录开轮时会话是否处于目标自主循环。 */
internal data class PreparedTurnContext(
    val context: AgentContext,
    val tools: List<AgentTool>,
    val goalActive: Boolean = false
)

/**
 * 组装各类运行的 [AgentContext]（含其回写端口）与可用工具集：Room 会话轮次、外部会话轮次、标题生成、手动压缩、回滚估算。
 * 会话未绑定模型时的默认模型回退、子代理定义解析与按会话角色的工具过滤也在这里。
 */
@Singleton
class TurnContextFactory @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val permissionRulesRepository: PermissionRulesRepository,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val llmCallUsageStore: LlmCallUsageStore,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val agentDefinitionRepository: AgentDefinitionRepository
) {
    /** Room 会话的回写端口：工作流状态、用户续写、模式变更与 LLM 调用记录落库。 */
    fun roomPersistence(sessionId: String): TurnPersistence = object : TurnPersistence {
        override suspend fun persistWorkflowState(state: String?) {
            sessionUseCase.updateWorkflowState(sessionId, state)
        }

        override suspend fun persistUserContinuation(message: AgentMessage.UserMessage) {
            messagePersistenceUseCase.persist(sessionId, MessageRole.USER, message.content, id = message.id)
            messagePersistenceUseCase.invalidateHistory(sessionId)
        }

        override suspend fun publishTransientInstruction(messageId: String, text: String) {
            // 瞬时摘要只服务本轮内存态请求，不落消息表：此前落成无 toolCallId 的
            // TOOL 行，回放时被配对逻辑丢弃、救不回上下文，只会在聊天分页里
            // 堆积占位、把真实历史挤出最新一页。压缩成功落库走 commitCompaction，
            // 失败/本地兜底保留原文，不需要这行。
        }

        override suspend fun persistMode(mode: AgentMode, modeBeforePlan: AgentMode?) {
            sessionUseCase.updateMode(sessionId, mode.name)
        }

        override suspend fun recordLlmCall(stats: LlmCallStats) {
            llmCallUsageStore.record(sessionId, stats)
        }
    }

    /** 外部会话的回写端口：已提交的事件原样转交插件回调。 */
    fun externalPersistence(onCommittedEvent: suspend (AgentEvent) -> Unit): TurnPersistence = object : TurnPersistence {
        override suspend fun persistWorkflowState(state: String?) {
            onCommittedEvent(AgentEvent.WorkflowStateChanged(state))
        }

        override suspend fun persistUserContinuation(message: AgentMessage.UserMessage) {
            onCommittedEvent(AgentEvent.TransientInstruction(message.id, message.content))
        }

        override suspend fun publishTransientInstruction(messageId: String, text: String) {
            onCommittedEvent(AgentEvent.TransientInstruction(messageId, text))
        }

        override suspend fun persistMode(mode: AgentMode, modeBeforePlan: AgentMode?) {
            onCommittedEvent(AgentEvent.ModeChanged(mode, "workflow"))
        }

        override suspend fun recordLlmCall(stats: LlmCallStats) {
            onCommittedEvent(AgentEvent.ContextUsage(stats.inputTokens, 0, stats.tokensEstimated))
        }
    }

    /** 会话未绑定模型时回退到「新会话默认模型」。 */
    suspend fun effectiveRoomModel(session: ChatSession): Pair<String?, String?> {
        if (session.providerId.isNullOrBlank() || session.model.isNullOrBlank()) {
            val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
            val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
            if (providerId != null && model != null) return providerId to model
        }
        return session.providerId to session.model
    }

    /** 子代理会话按 subagentType 解析定义（含已禁用的）。 */
    suspend fun resolveAgentDefinition(session: ChatSession?): AgentDefinition? =
        withContext(Dispatchers.IO) {
            session?.takeIf { it.parentId != null }?.subagentType?.let { agentDefinitionRepository.findIncludingDisabled(it) }
        }

    /**
     * 按会话角色过滤工具：子代理只留定义允许的，普通会话去掉父子消息工具；目标未激活时隐藏 goalStatus；
     * 最后去掉被整工具禁止的工具（[deniedWholeTools]，禁止即不下发给模型）。
     */
    fun toolsForRoomSession(
        definition: AgentDefinition?,
        isSub: Boolean,
        goalActive: Boolean,
        disabledTools: Set<String>
    ): List<AgentTool> =
        toolRegistry.getAvailableTools().let { all ->
            when {
                definition != null -> {
                    val allowed = definition.filterToolNames(all.map { it.name }).toSet()
                    all.filter { it.name in allowed }
                }
                isSub -> all.filterNot { it.name == AgentDefinition.NESTED_TOOL }
                else -> all.filterNot { it.name == AgentDefinition.PARENT_MESSAGE_TOOL }
            }.filterNot { it.name == if (goalActive) "planMode" else "goalStatus" }
                .filterNot { it.name in disabledTools }
        }

    internal suspend fun forRoomTurn(
        sessionId: String,
        runId: String,
        session: ChatSession?,
        isSub: Boolean,
        history: List<AgentMessage>,
        request: String,
        userMsgId: String,
        currentFile: String?,
        selectedCode: String?,
        workspacePath: String,
        browserToken: BrowserWorkspaceToken?,
        inputImages: List<AgentImage>,
        inputAttachments: List<AgentAttachment>,
        persistence: TurnPersistence,
        loopGuard: com.hulicode.feature.agent.domain.model.LoopGuardRunOptions = com.hulicode.feature.agent.domain.model.LoopGuardRunOptions.DEFAULT
    ): PreparedTurnContext {
        val mode = session?.mode ?: AgentMode.BUILD
        val agentDefinition = resolveAgentDefinition(session)
        val goalActive = session?.goalStatus == GoalStatus.ACTIVE
        val context = AgentContext(
            currentFile = currentFile,
            selectedCode = selectedCode,
            projectRoot = workspacePath,
            language = currentFile?.let { detectLanguage(it) },
            history = history,
            inputImages = inputImages,
            sessionId = sessionId,
            inputMessageId = userMsgId,
            lastInputTokens = session?.lastInputTokens ?: 0,
            mode = mode,
            modeBeforePlan = session?.modeBeforePlan,
            goal = session?.goal,
            goalStatus = session?.goalStatus,
            reasoningEffort = session?.reasoningEffort?.apiValue,
            fastMode = session?.fastMode ?: false,
            agentDefinition = agentDefinition,
            browserWorkspaceToken = browserToken,
            turn = WorkflowTurnContext(
                runId = runId,
                sessionRef = SessionRef.Room(sessionId),
                providerId = session?.providerId,
                model = session?.model,
                workflowState = session?.workflowState,
                // PLAN 优先于 goal-AUTO：用户显式只读模式不被自主循环升权。
                permissionMode = if (mode == AgentMode.PLAN) AgentMode.PLAN
                else if (goalActive) AgentMode.AUTO else mode,
                persistence = persistence,
                rawUserRequest = request,
                attachments = inputAttachments.map { it.toTurnAttachment() }
            ),
            loopGuard = loopGuard,
            boundRepoPaths = boundRepoPathsFor(session),
            workspaceRootPath = session?.workspacePath.orEmpty()
        )
        return PreparedTurnContext(
            context,
            toolsForRoomSession(agentDefinition, isSub, goalActive, deniedToolsFor(workspacePath)),
            goalActive
        )
    }

    /**
     * 本对话绑定的全部仓库（主仓库 + 附加绑定），供系统提示词列出多仓库路径。
     * 子代理会话继承父会话的附加绑定；只保留工作区根内真实存在的目录，
     * 失效绑定不进提示词（Git 页仍可看到并解绑）。单仓库时返回空列表，
     * 保持单仓库会话提示词与此前一致。
     */
    private suspend fun boundRepoPathsFor(session: ChatSession?): List<String> {
        if (session == null) return emptyList()
        val rootSession = session.parentId
            ?.let { runCatchingCancellable { sessionUseCase.getSessionById(it) }.getOrNull() }
            ?: session
        if (rootSession.extraRepoPaths.isEmpty()) return emptyList()
        val workspaceRoot = rootSession.workspacePath.trimEnd('/')
        if (workspaceRoot.isBlank()) return emptyList()
        return withContext(Dispatchers.IO) {
            // 远程 SSH 工作区根不是本地目录，无法用 File 校验，只做路径归属过滤。
            val localRoot = java.io.File(workspaceRoot).isDirectory
            rootSession.boundRepoPaths.filter { path ->
                (path == workspaceRoot || path.startsWith("$workspaceRoot/")) &&
                    (!localRoot || java.io.File(path).isDirectory)
            }.takeIf { it.size > 1 }.orEmpty()
        }
    }

    /** 该工作区生效规则（项目 + 全局）中被整工具禁止的工具名。 */
    private suspend fun deniedToolsFor(workspacePath: String): Set<String> =
        permissionRulesRepository.loadEffectiveForProject(permissionRulesRepository.captureProject(workspacePath))
            .deniedWholeTools()

    internal suspend fun forExternalTurn(
        sessionId: String,
        runId: String,
        sessionRef: SessionRef,
        request: String,
        history: List<AgentMessage>,
        inputImages: List<AgentImage>,
        inputAttachments: List<AgentAttachment>,
        providerId: String?,
        model: String?,
        mode: AgentMode,
        workflowState: String?,
        workspacePath: String,
        browserToken: BrowserWorkspaceToken?,
        persistence: TurnPersistence
    ): PreparedTurnContext {
        val context = AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = workspacePath,
            language = null,
            history = history,
            inputImages = inputImages,
            // 外部 id 与 Room 会话 id 分开命名空间：context.sessionId
            // 会被插话队列、压缩计数、provider 作用域等按会话键控的
            // 结构使用，同名即与 Room 会话串读。原始 id 在 sessionRef。
            sessionId = when (sessionRef) {
                is SessionRef.External ->
                    "external:${sessionRef.owner}:${sessionRef.opaqueId}"
                is SessionRef.Room -> sessionId
            },
            inputMessageId = UUID.randomUUID().toString(),
            mode = mode,
            browserWorkspaceToken = browserToken,
            turn = WorkflowTurnContext(
                runId = runId,
                sessionRef = sessionRef,
                providerId = providerId,
                model = model,
                workflowState = workflowState,
                permissionMode = mode,
                persistence = persistence,
                rawUserRequest = request,
                attachments = inputAttachments.map { it.toTurnAttachment() }
            )
        )
        val disabledTools = deniedToolsFor(workspacePath)
        val tools = toolRegistry.getAvailableTools()
            .filterNot { it.name == AgentDefinition.PARENT_MESSAGE_TOOL }
            .filterNot { it.name == "goalStatus" }
            .filterNot { it.name in disabledTools }
        return PreparedTurnContext(context, tools)
    }

    /** 回滚后估算上下文用量：以重放后的历史为输入，不绑定持久化。 */
    internal suspend fun forEstimate(
        session: ChatSession,
        history: List<AgentMessage>,
        workspacePath: String
    ): PreparedTurnContext {
        val definition = resolveAgentDefinition(session)
        val (providerId, model) = effectiveRoomModel(session)
        val context = AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = workspacePath,
            language = null,
            history = history,
            sessionId = session.id,
            mode = session.mode,
            goal = session.goal,
            goalStatus = session.goalStatus,
            agentDefinition = definition,
            turn = WorkflowTurnContext(
                runId = "",
                sessionRef = SessionRef.Room(session.id),
                providerId = providerId,
                model = model,
                workflowState = session.workflowState,
                permissionMode = session.mode,
                persistence = TurnPersistence.Noop
            )
        )
        return PreparedTurnContext(
            context,
            toolsForRoomSession(
                definition,
                session.parentId != null,
                session.goalStatus == GoalStatus.ACTIVE,
                deniedToolsFor(workspacePath)
            ),
            session.goalStatus == GoalStatus.ACTIVE
        )
    }

    /**
     * 手动压缩上下文：与真实轮次同口径补齐子代理定义、有效模型与
     * 历史/实测用量。此前子代理会话手动压缩时定义为空，系统提示与
     * 工具集按主代理全量算，固定开销虚高、保留段预算选错。
     */
    suspend fun forCompaction(
        session: ChatSession?,
        sessionId: String,
        workspacePath: String,
        persistence: TurnPersistence
    ): AgentContext {
        val mode = session?.mode ?: AgentMode.BUILD
        val definition = resolveAgentDefinition(session)
        val (providerId, model) = session?.let { effectiveRoomModel(it) }
            ?: (null to null)
        val history = runCatchingCancellable {
            messagePersistenceUseCase.buildHistory(
                sessionId, SessionUseCase.PENDING_TOOL_MARKER
            )
        }.getOrDefault(emptyList())
        return AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = workspacePath,
            language = null,
            history = history,
            sessionId = sessionId,
            lastInputTokens = session?.lastInputTokens ?: 0,
            mode = mode,
            modeBeforePlan = session?.modeBeforePlan,
            goal = session?.goal,
            goalStatus = session?.goalStatus,
            reasoningEffort = session?.reasoningEffort?.apiValue,
            fastMode = session?.fastMode ?: false,
            agentDefinition = definition,
            turn = WorkflowTurnContext(
                runId = UUID.randomUUID().toString(),
                sessionRef = SessionRef.Room(sessionId),
                providerId = providerId,
                model = model,
                workflowState = session?.workflowState,
                permissionMode = if (mode == AgentMode.PLAN) AgentMode.PLAN
                else if (session?.goalStatus == GoalStatus.ACTIVE) AgentMode.AUTO else mode,
                persistence = persistence
            )
        )
    }

    fun forTitle(
        session: ChatSession?,
        sessionId: String,
        workspacePath: String,
        persistence: TurnPersistence
    ): AgentContext {
        val mode = session?.mode ?: AgentMode.BUILD
        return AgentContext(
            currentFile = null,
            selectedCode = null,
            projectRoot = workspacePath,
            language = null,
            sessionId = sessionId,
            mode = mode,
            turn = WorkflowTurnContext(
                runId = UUID.randomUUID().toString(),
                sessionRef = SessionRef.Room(sessionId),
                providerId = session?.providerId,
                model = session?.model,
                workflowState = session?.workflowState,
                permissionMode = mode,
                persistence = persistence
            )
        )
    }

    fun detectLanguage(filePath: String): String {
        return when (filePath.substringAfterLast(".").lowercase()) {
            "kt", "kotlin" -> "kotlin"
            "java" -> "java"
            "dart" -> "dart"
            "py" -> "python"
            "js" -> "javascript"
            "ts" -> "typescript"
            "tsx" -> "typescript"
            "jsx" -> "javascript"
            "go" -> "go"
            "rs" -> "rust"
            else -> "text"
        }
    }

    private fun AgentAttachment.toTurnAttachment(): TurnAttachment = TurnAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        isImage = isImage
    )
}
