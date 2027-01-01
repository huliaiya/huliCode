package com.hulicode.feature.agent.domain.workflow

import com.hulicode.feature.agent.domain.hook.AgentHookDispatcher
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentMessage
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.prompt.SystemPromptProvider
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.ContextLimitLearning
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行期的上下文压缩触发点：手动 /compress、每次模型请求发出前按阈值压缩、上游报上下文超限后的强制恢复。
 * 摘要生成本身由 [ContextCompactor] 完成，这里负责选压缩模型、传窗口预算与落库端口，并在压缩实际发生时派发 hook。
 */
@Singleton
class RunCompactor @Inject constructor(
    private val contextCompactor: ContextCompactor,
    private val modelResolver: WorkflowModelResolver,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val pluginHookDispatcher: AgentHookDispatcher,
    private val systemPromptProvider: SystemPromptProvider,
    private val toolRegistry: ToolRegistry
) {
    /**
     * 手动压缩指定会话（供 /compress 命令调用）。压缩结果由 [ContextCompactor] 内部持久化，
     * 进度事件经 [onEvent] 推送。
     * @return 是否实际触发了压缩（历史过短时返回 false，不改动）。
     */
    suspend fun compactSession(sessionId: String, onEvent: suspend (AgentEvent) -> Unit): Boolean =
        compactSession(sessionId, context = null, onEvent = onEvent)

    /**
     * 手动压缩（带会话上下文版）：把真实请求会带的系统提示与工具定义一并
     * 传给 [ContextCompactor] 计入固定开销。此前手动压缩只算历史，预算口径
     * 与构成条对不上（系统 62.4k + 对话 72.8k 时失败文案只报 62608），
     * 保留段/摘要目标按错误预算选，压完仍进不了真实请求预算或被判无收益。
     */
    suspend fun compactSession(
        sessionId: String,
        context: AgentContext?,
        onEvent: suspend (AgentEvent) -> Unit
    ): Boolean {
        val provider = modelResolver.effectiveProvider(sessionId)
        // 本函数装配的 provider 归本函数关闭：此前从不 close，
        // 每次手动压缩泄漏一到两个实例（连接池/限流器）。
        try {
            return compactSessionWithProviders(sessionId, context, provider, onEvent)
        } finally {
            runCatching { provider.close() }
        }
    }

    private suspend fun compactSessionWithProviders(
        sessionId: String,
        context: AgentContext?,
        provider: AIProvider,
        onEvent: suspend (AgentEvent) -> Unit
    ): Boolean {
        val history = messagePersistenceUseCase.buildHistory(sessionId, "__manual_compress__")
        // 不按条数拦截：1-2 条超大消息同样要能压；是否无收益由 ContextCompactor 按估算判断。
        if (history.isEmpty()) return false
        // 同自动压缩：无专用模型时装配独立实例，不与主对话共享可变状态。
        val compactionProvider = modelResolver.compactionProvider(sessionId)
            ?: modelResolver.effectiveProvider(sessionId)
        try {
            return compactWithCompactionProvider(
                sessionId, context, provider, compactionProvider, history, onEvent
            )
        } finally {
            runCatching { compactionProvider.close() }
        }
    }

    private suspend fun compactWithCompactionProvider(
        sessionId: String,
        context: AgentContext?,
        provider: AIProvider,
        compactionProvider: AIProvider,
        history: List<AgentMessage>,
        onEvent: suspend (AgentEvent) -> Unit
    ): Boolean {
        // 摘要仍用专用压缩模型（尊重用户选择），但保留最近消息的窗口预算按主聊天模型算，
        // 与自动压缩一致——否则小窗口的压缩模型会让手动压缩保留的最近上下文偏少。
        // 手动压缩不受可压缩量门槛与失败退避限制：用户明确要求就压，成功后退避清零。
        val systemPrompt = context?.let {
            runCatchingCancellable { systemPromptProvider.buildForRequest(it).text }.getOrDefault("")
        }.orEmpty()
        val tools = if (context == null) {
            emptyList()
        } else {
            val all = toolRegistry.getAvailableTools()
            val definition = context.agentDefinition
            when {
                definition != null -> {
                    val allowed = definition.filterToolNames(all.map { it.name }).toSet()
                    all.filter { it.name in allowed }
                }
                else -> all.filterNot {
                    it.name == "messageParent" ||
                        it.name == if (context.goalStatus == GoalStatus.ACTIVE) "planMode" else "goalStatus"
                }
            }
        }
        val result = contextCompactor.compactIfNeeded(
            history, compactionProvider, sessionId,
            force = true, windowProvider = provider,
            systemPrompt = systemPrompt, tools = tools,
            // 已学到的上游单请求上限（如只收 100k）同样封顶手动压缩：
            // 否则 /compress 按元数据大窗口压到 136k，下一请求照样 400。
            contextLimitHint = ContextLimitLearning.learnedLimit(
                provider.providerId, provider.baseUrl, provider.model
            ),
            onEvent = onEvent, manual = true
        )
        return result.compacted
    }

    /** 模型请求发出前的阈值压缩；真正压缩时派发 compaction hook。压缩进度与失败事件原样透传给调用方。 */
    suspend fun compactBeforeRequest(
        messages: List<AgentMessage>,
        context: AgentContext,
        compactionProvider: AIProvider,
        windowProvider: AIProvider,
        systemPrompt: String,
        tools: List<AgentTool>,
        predictedInput: Int,
        roomSessionId: String?,
        hook: RunHookContext,
        onEvent: suspend (AgentEvent) -> Unit
    ): CompactionResult {
        val compaction = contextCompactor.compactIfNeeded(
            messages,
            compactionProvider,
            roomSessionId,
            windowProvider = windowProvider,
            systemPrompt = systemPrompt,
            tools = tools,
            currentInputTokens = predictedInput,
            persistence = context.turn?.persistence,
            contextLimitHint = ContextLimitLearning.learnedLimit(
                windowProvider.providerId, windowProvider.baseUrl, windowProvider.model
            ),
            onEvent = onEvent
        )
        if (compaction.compacted) {
            pluginHookDispatcher.dispatchCompaction(
                sessionId = hook.sessionId,
                runId = hook.runId,
                mode = context.mode.name,
                scope = hook.scope,
                agentName = hook.agentName,
                estimatedInputTokens = predictedInput
            )
        }
        return compaction
    }

    /** 强制压缩（预测超预算或上游报超限后的恢复）；轮次与预算收紧由调用方控制，上限 3 轮。 */
    suspend fun recoverFromOverflow(
        messages: List<AgentMessage>,
        context: AgentContext,
        compactionProvider: AIProvider,
        windowProvider: AIProvider,
        systemPrompt: String,
        tools: List<AgentTool>,
        predictedInput: Int,
        roomSessionId: String?,
        onEvent: suspend (AgentEvent) -> Unit,
        contextLimitHint: Int? = null,
        // true 时压缩结果只进内存、不落库（网关瘦身重试的临时恢复）。
        transient: Boolean = false
    ): CompactionResult = contextCompactor.compactIfNeeded(
        messages,
        compactionProvider,
        roomSessionId,
        force = true,
        windowProvider = windowProvider,
        systemPrompt = systemPrompt,
        tools = tools,
        currentInputTokens = predictedInput,
        onEvent = onEvent,
        persistence = context.turn?.persistence,
        contextLimitHint = contextLimitHint ?: ContextLimitLearning.learnedLimit(
            windowProvider.providerId, windowProvider.baseUrl, windowProvider.model
        ),
        commitToHistory = !transient
    )
}
