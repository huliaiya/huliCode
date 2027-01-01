package com.hulicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.hulicode.feature.agent.domain.checkpoint.CheckpointManager
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.hook.AgentHookDispatcher
import com.hulicode.feature.agent.domain.hook.PermissionReviewDecision
import com.hulicode.feature.agent.domain.hook.ToolDelegation
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.notification.AgentEventInjector
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.notification.AgentNotificationKind
import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.agent.domain.permission.PermissionScope
import com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopPreferences
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopSettings
import com.hulicode.feature.agent.domain.session.ChatObservationEvents
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.StreamingAgentTool
import com.hulicode.feature.agent.domain.tool.ToolCall
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.agent.domain.tool.ToolOutputStore
import com.hulicode.feature.agent.domain.tool.ToolStreamEvent
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.hulicode.feature.agent.domain.tool.toTransportString
import com.hulicode.feature.agent.domain.workflow.loop.ToolLoopConfig
import com.hulicode.feature.agent.domain.model.AgentAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工具调用流水线：执行前的 hook 改写与权限判定（策略引擎 → 插件代审核 → 用户确认）、
 * 一批已批准调用的并行执行（本地 / 流式 / 插件委托，同路径串行）、模式切换与通知搭车、
 * 工具级 hook 与完成事件，以及编辑前检查点。
 */
@Singleton
class ToolCallPipeline @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val permissionManager: ToolPermissionManager,
    private val policyEngine: ToolPermissionPolicyEngine,
    private val pluginHookDispatcher: AgentHookDispatcher,
    private val planApprovalManager: PlanApprovalManager,
    private val toolOutputStore: ToolOutputStore,
    private val checkpointManager: CheckpointManager,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val eventInjector: AgentEventInjector,
    private val observationEvents: ChatObservationEvents,
    private val modeTransitions: AgentModeTransitions,
    private val loopPreferences: ReasoningLoopPreferences = ReasoningLoopPreferences.Default
) {
    /**
     * 已批准调用的授权记录，执行前复检的对照依据：同批先全部授权再执行，
     * 先执行的调用可能新建符号链接改变后到调用的 canonical 落点
     * （授权 TOCTOU）。记录按 (sessionId, runId, callId) 绑定并保存
     * 工具名 + 参数哈希：callId 由模型生成、跨会话/跨轮可重复甚至伪造，
     * 只按 callId 对照会让别的会话的批准串到本会话，或同 id 不同参数
     * 的调用冒用先前批准。同键多条按队列消费（模型重复 callId 时逐条
     * 对照工具名+参数哈希）。有界淘汰，整批取消时残留不会无限增长。
     */
    private data class AuthorizedRecord(
        val toolName: String,
        val argsHash: String,
        val verdict: ToolPermissionPolicyEngine.Verdict
    )

    private val authorizedRecords =
        LinkedHashMap<String, MutableList<AuthorizedRecord>>()

    private fun authorizedKey(hook: RunHookContext, callId: String): String =
        "${hook.sessionId.orEmpty()}|${hook.runId}|$callId"

    private fun argsHash(toolCall: ToolCall): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = JsonObject(toolCall.arguments).toString().toByteArray(Charsets.UTF_8)
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun recordAuthorized(
        hook: RunHookContext,
        toolCall: ToolCall,
        verdict: ToolPermissionPolicyEngine.Verdict
    ) {
        synchronized(authorizedRecords) {
            val key = authorizedKey(hook, toolCall.id)
            authorizedRecords.getOrPut(key) { mutableListOf() }
                .add(AuthorizedRecord(toolCall.name, argsHash(toolCall), verdict))
            // 上限放大到 4096：256 时大批次待执行授权会被淘汰误杀（fail-closed 可用性问题）。
            while (authorizedRecords.size > 4096) {
                authorizedRecords.remove(authorizedRecords.keys.first())
            }
        }
    }

    /** 整批取消时清掉本批授权记录，残留批准不得被后续同 callId 调用冒用。 */
    fun forgetAuthorized(hook: RunHookContext, callIds: Collection<String>) {
        synchronized(authorizedRecords) {
            callIds.forEach { authorizedRecords.remove(authorizedKey(hook, it)) }
        }
    }

    private companion object {
        const val LIVE_TAIL_CHARS = 4_000
        const val PERMISSION_RECHECK_FAILED = "PERMISSION_RECHECK_FAILED"
        /** 能改变文件系统拓扑（建符号链接等）的工具：同批含它们时整批串行执行。 */
        val SEQUENTIAL_BATCH_TOOLS = setOf("Bash", "terminal", "Shizuku", "Root")
        const val PROGRESS_INTERVAL_MS = 250L
        const val PLUGIN_HOOK_DENIED = "PLUGIN_HOOK_DENIED"
        const val PLUGIN_REVIEW_DENIED = "PLUGIN_REVIEW_DENIED"
        const val TOOL_NOT_AVAILABLE = "TOOL_NOT_AVAILABLE"
    }

    /** 读取当前工具循环阈值（设置项变更即时生效；每次运行创建独立的检测器）。 */
    suspend fun toolLoopConfig(): ToolLoopConfig {
        val settings = runCatchingCancellable { loopPreferences.reasoningLoopSettings() }
            .getOrDefault(ReasoningLoopSettings())
        return ToolLoopConfig(
            repeatLimit = settings.toolLoopRepeatLimit.coerceIn(
                ReasoningLoopDefaults.MIN_TOOL_LOOP_REPEAT_LIMIT,
                ReasoningLoopDefaults.MAX_TOOL_LOOP_REPEAT_LIMIT
            )
        )
    }

    /**
     * 工具执行前的放行判定：本轮未下发的工具直接拒绝；其余先跑 `agent.tool.before` hook（可拒绝、改写参数或委托执行），
     * 再按最终参数走完整权限判断；批准的委托登记进 [delegations] 供执行阶段取用。
     * 补发 ToolCallStarted / ToolCallFinished 事件，并返回给状态机的 PermissionEvaluated。
     *
     * [availableToolNames] 是本轮真正下发给模型的工具名。注册表里仍有但未下发的工具（用户关闭、按会话角色隐藏）
     * 若被模型幻觉调用，不得走 hook 与权限链放行，否则 AUTO 模式与自动批准工具会让「关闭」形同虚设。
     */
    suspend fun authorize(
        toolCall: ToolCall,
        context: AgentContext,
        hook: RunHookContext,
        delegations: MutableMap<String, ToolDelegation>,
        availableToolNames: Set<String>,
        sendEvent: suspend (AgentEvent) -> Unit
    ): AgentAction.PermissionEvaluated {
        val tool = toolRegistry.getTool(toolCall.name)
        var finalCall = toolCall
        val unavailable = toolCall.name !in availableToolNames
        val hookDecision = if (tool != null && hook.sessionId != null && !unavailable) {
            pluginHookDispatcher.beforeToolCall(
                sessionId = hook.sessionId,
                runId = hook.runId,
                callId = finalCall.id,
                toolName = finalCall.name,
                mode = context.mode.name,
                scope = hook.scope,
                agentName = hook.agentName,
                arguments = JsonObject(finalCall.arguments)
            )
        } else {
            null
        }
        if (hookDecision != null) {
            finalCall = finalCall.copy(
                arguments = hookDecision.arguments ?: JsonObject(finalCall.arguments)
            )
        }
        val argsPreview = boundedArgsPreview(finalCall.name, finalCall.arguments)
        // 参数可能已被插件改写：必须按最终参数重新走完整权限判断，原批准不沿用。
        val checkResult = when {
            unavailable -> PermissionCheckResult(
                approved = false,
                denyReason = "工具 ${finalCall.name} 已在工具管理中关闭（或本轮未启用），不可调用；如需使用请让用户在设置 → 工具管理中打开",
                errorCode = TOOL_NOT_AVAILABLE
            )
            hookDecision?.denied == true -> PermissionCheckResult(
                approved = false,
                denyReason = hookDecision.denyReason ?: "插件阻止了该工具调用",
                errorCode = PLUGIN_HOOK_DENIED
            )
            else -> requestPermissionIfNeeded(
                tool = tool,
                callId = finalCall.id,
                arguments = finalCall.arguments,
                argsPreview = argsPreview,
                mode = context.permissionMode,
                sessionId = context.sessionId,
                hook = hook,
                excludedPluginId = hookDecision?.delegation?.pluginId
            )
        }

        delegations.remove(finalCall.id)
        if (checkResult.approved) {
            // 无引擎结论的批准（planMode 退出待审查、未知工具占位）按 ASK
            // 记录：执行前复检必须有记录可对照，缺记录一律拦截。
            recordAuthorized(
                hook, finalCall,
                checkResult.verdict ?: ToolPermissionPolicyEngine.Verdict.ASK
            )
        }
        if (checkResult.approved) {
            hookDecision?.delegation?.let { delegations[finalCall.id] = it }
        }
        if (!checkResult.approved) {
            val rawResult = ToolResult.Error(checkResult.denyReason, checkResult.errorCode).toTransportString()
            sendEvent(AgentEvent.ToolCallFinished(finalCall.id, finalCall.name, rawResult, true, argsPreview))
        } else {
            sendEvent(AgentEvent.ToolCallStarted(finalCall.id, finalCall.name, argsPreview))
        }
        return AgentAction.PermissionEvaluated(
            finalCall,
            checkResult.approved,
            argsPreview,
            checkResult.denyReason,
            checkResult.errorCode
        )
    }

    // Keep batch orchestration outside channelFlow so its suspend state machine stays bounded.
    suspend fun executeBatch(
        toolCalls: List<ToolCall>,
        context: AgentContext,
        delegations: MutableMap<String, ToolDelegation>,
        hook: RunHookContext,
        sendEvent: suspend (AgentEvent) -> Unit
    ): Pair<AgentContext, List<ToolBatchResult>> {
        var currentContext = context
        val toolStartedAt = ConcurrentHashMap<String, Long>()
        val checkpointTargets = LinkedHashSet<Pair<String, String>>()
        toolCalls.forEach { toolCall ->
            if (toolCall.id !in delegations && (toolCall.name == "editFile" || toolCall.name == "writeFile")) {
                (toolCall.arguments["path"] as? JsonPrimitive)?.contentOrNull?.let { path ->
                    currentContext.sessionId?.let { sessionId ->
                        if (currentContext.turn == null || currentContext.turn.sessionRef is SessionRef.Room) {
                            checkpointTargets.add(sessionId to path)
                        }
                    }
                }
            }
        }
        if (checkpointTargets.isNotEmpty()) {
            coroutineScope {
                checkpointTargets.map { (sessionId, path) ->
                    async { checkpointManager.beforeFileModified(sessionId, path) }
                }.awaitAll()
            }
        }

        // 同批 TOCTOU：授权在整批执行前逐个完成，先执行的 shell/插件/MCP 调用
        // 可新建符号链接改变后到调用的 canonical 落点（如 ln -s .hulicode link
        // 后 writeFile link/permissions.json 授权时 link 尚不存在）。含这类调用
        // 时整批按序串行，且每个调用执行前复检（见 recheckBeforeExecute），
        // 使复检看到的是前序调用落盘后的真实状态；纯文件/只读批次仍并行。
        val sequentialBatch = toolCalls.size > 1 && toolCalls.any { call ->
            call.id in delegations || call.name in SEQUENTIAL_BATCH_TOOLS ||
                call.name.startsWith("plugin__") || call.name.startsWith("mcp__") ||
                // 配置/凭据类同批保序串行（审批旧值与执行顺序一致）。
                isSerialConfigCall(call)
        }
        val pathLocks = ConcurrentHashMap<String, Mutex>()
        val runOne: suspend (ToolCall) -> ToolRunResult = { toolCall ->
            toolStartedAt[toolCall.id] = SystemClock.elapsedRealtime()
            pluginHookDispatcher.dispatchToolStarted(
                sessionId = hook.sessionId,
                runId = hook.runId,
                callId = toolCall.id,
                toolName = toolCall.name,
                mode = currentContext.mode.name,
                scope = hook.scope,
                agentName = hook.agentName
            )
            val run: suspend () -> ToolRunResult = {
                recheckBeforeExecute(toolCall, currentContext, hook) ?: run {
                    val delegation = delegations[toolCall.id]
                    val tool = toolRegistry.getTool(toolCall.name)
                    if (delegation != null) {
                        runToolDelegate(delegation, hook.runId, toolCall, sendEvent)
                    } else if (tool is StreamingAgentTool) {
                        runToolStream(tool, toolCall, currentContext, sendEvent)
                    } else {
                        runToolSync(tool, toolCall, currentContext)
                    }
                }
            }
            // 同路径串行：路径先词法归一化（./、重复斜杠、.. 折叠、去尾斜杠），
            // 别名写法指向同一文件也共用同一把锁，不并发写。
            val rawPath = listOf("path", "file_path", "output_path", "filePath")
                .firstNotNullOfOrNull {
                    (toolCall.arguments[it] as? JsonPrimitive)?.contentOrNull
                }
            val path = rawPath?.let { normalizeLockPath(it) }
            if (path.isNullOrBlank()) run()
            else pathLocks.computeIfAbsent(path) { Mutex() }.withLock { run() }
        }
        val runResults = when {
            toolCalls.isEmpty() -> emptyList()
            sequentialBatch -> toolCalls.map { runOne(it) }
            else -> coroutineScope {
                toolCalls.map { toolCall -> async { runOne(toolCall) } }.awaitAll()
            }
        }

        val batchResults = mutableListOf<ToolBatchResult>()
        toolCalls.forEachIndexed { index, toolCall ->
            delegations.remove(toolCall.id)
            val runResult = runResults.getOrNull(index)
                ?: ToolRunResult(ToolResult.Error("工具未执行", "TOOL_NOT_EXECUTED").toTransportString(), true)
            var rawResult = runResult.raw
            var isError = runResult.isError
            val (newContext, updated) = modeTransitions.checkAndUpdateMode(toolCall, isError, currentContext)
            if (updated) {
                val previousMode = currentContext.mode
                val workspaceRef = observationEvents.captureWorkspaceRef()
                val reason = (toolCall.arguments["reason"] as? JsonPrimitive)?.content?.trim()
                    ?: toolCall.arguments["reason"]?.toString()?.replace("\"", "")?.trim()
                    ?: ""
                if (currentContext.mode == AgentMode.PLAN && newContext.mode != AgentMode.PLAN) {
                    // 退出 PLAN 先审查、后落库/发事件：批准前数据库与 UI
                    // 都停在 PLAN，新会话读不到未批准的提权模式。
                    val choice = planApprovalManager.awaitApproval(reason, currentContext.sessionId, newContext.mode)
                    if (choice == PlanApprovalChoice.APPROVE) {
                        currentContext.sessionId?.let { sessionId ->
                            (toolRegistry.getTool("planMode") as?
                                com.hulicode.feature.agent.domain.tool.mode.PlanModeTool)
                                ?.commitMode(sessionId, newContext.mode)
                        }
                        currentContext = newContext
                        sendEvent(AgentEvent.ModeChanged(newContext.mode, reason))
                        rawResult = appendPlanModeNotice(rawResult, modeTransitions.buildModeSwitchNotice(newContext.mode))
                    } else {
                        currentContext = currentContext.withMode(AgentMode.PLAN)
                        rawResult = ToolResult.Error(
                            modeTransitions.planRefinementRequestedMessage(),
                            "MODE_SWITCH_REJECTED"
                        ).toTransportString()
                        isError = true
                    }
                } else {
                    currentContext = newContext
                    sendEvent(AgentEvent.ModeChanged(newContext.mode, reason))
                    rawResult = appendPlanModeNotice(rawResult, modeTransitions.buildModeSwitchNotice(newContext.mode))
                }
                if (!isError && hook.sessionId != null) {
                    observationEvents.modeChanged(
                        hook.sessionId, previousMode.name, currentContext.mode.name, source = "agent", workspaceRef = workspaceRef
                    )
                }
            }
            if (!isError && hook.sessionId != null) {
                val transform = pluginHookDispatcher.afterToolCall(
                    sessionId = hook.sessionId,
                    runId = hook.runId,
                    callId = toolCall.id,
                    toolName = toolCall.name,
                    mode = currentContext.mode.name,
                    scope = hook.scope,
                    agentName = hook.agentName,
                    data = { toolResultSuccessData(rawResult) }
                )
                transform.data?.let { rawResult = replaceToolResultData(rawResult, it) }
            }
            batchResults.add(ToolBatchResult(toolCall.id, toolCall.name, rawResult, isError, runResult.attachments, runResult.images))
        }

        batchResults.forEach { result ->
            val startedAt = toolStartedAt.remove(result.id)
            val duration = startedAt?.let { (SystemClock.elapsedRealtime() - it).toInt() } ?: 0
            pluginHookDispatcher.dispatchToolFinished(
                sessionId = hook.sessionId,
                runId = hook.runId,
                callId = result.id,
                toolName = result.toolName,
                mode = currentContext.mode.name,
                scope = hook.scope,
                agentName = hook.agentName,
                status = if (result.isError) "error" else "success",
                durationMs = duration
            )
        }

        val notifySessionId = currentContext.sessionId
        val notifications = if (notifySessionId != null && batchResults.isNotEmpty()) {
            agentNotificationCenter.peek(notifySessionId)
        } else {
            emptyList()
        }
        if (notifications.isNotEmpty()) {
            val modeChange = notifications.lastOrNull { it.kind == AgentNotificationKind.MODE_CHANGE }
            val newMode = modeChange?.newMode
            if (newMode != null) {
                currentContext = modeTransitions.applyExternalModeChange(currentContext, newMode)
            }
            val last = batchResults.last()
            val outgoingNotifications = if (newMode != null) {
                notifications.map { item ->
                    if (item === modeChange) {
                        item.copy(detail = listOfNotNull(
                            item.detail?.takeIf { it.isNotBlank() },
                            modeTransitions.buildExternalModeSwitchNotice(newMode).trim()
                        ).joinToString("\n\n"))
                    } else item
                }
            } else notifications
            batchResults[batchResults.lastIndex] = last.copy(
                result = eventInjector.inject(last.result, outgoingNotifications),
                images = last.images + outgoingNotifications.flatMap { it.inputImages }
            )
        }

        batchResults.forEach { result ->
            val persisted = CompletableDeferred<Unit>()
            sendEvent(
                AgentEvent.ToolCallFinished(
                    result.id,
                    result.toolName,
                    result.result,
                    result.isError,
                    attachments = result.attachments,
                    persisted = persisted
                )
            )
            // 同 LlmRequestPipeline：收集方漏完成信号时超时继续，不永久卡死整轮。
            withTimeoutOrNull(8_000L) { persisted.await() }
        }
        if (notifySessionId != null && notifications.isNotEmpty()) {
            agentNotificationCenter.ack(notifySessionId, notifications.map { it.seq })
        }
        return currentContext to batchResults
    }

    /** 同批需保序串行的调用：改 Agent 配置/容器环境，或参数不可改写的敏感工具。 */
    private fun isSerialConfigCall(toolCall: ToolCall): Boolean {
        if (com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
                .isImmutable(toolCall.name)
        ) {
            return true
        }
        val tool = toolRegistry.getTool(toolCall.name) ?: return false
        val capabilities = runCatching { tool.effectiveCapabilities(toolCall.arguments) }
            .getOrDefault(tool.capabilities)
        return ToolCapability.MODIFY_AGENT_CONFIG in capabilities ||
            ToolCapability.MODIFY_CONTAINER_ENV in capabilities
    }

    /**
     * 执行前复检：与授权时结论对照。授权时自动放行（ALLOW）的调用若因同批
     * 前序调用改变文件系统（新建符号链接等）或规则被撤销而变为 ASK/DENY，
     * 原授权依据已失效，拦截并要求重新发起；用户已确认（ASK）的调用只在
     * 变为硬 DENY（如落点变成授权文件）时拦截。返回 null 表示放行。
     */
    private suspend fun recheckBeforeExecute(
        toolCall: ToolCall,
        context: AgentContext,
        hook: RunHookContext
    ): ToolRunResult? {
        // 无匹配授权记录（未走 authorize、跨会话/跨轮串用 callId、
        // 同 id 参数被换）一律拦截，不再默认放行。
        val hash = argsHash(toolCall)
        val prior = synchronized(authorizedRecords) {
            val key = authorizedKey(hook, toolCall.id)
            val queue = authorizedRecords[key]
            val index = queue?.indexOfFirst {
                it.toolName == toolCall.name && it.argsHash == hash
            } ?: -1
            if (queue == null || index < 0) {
                null
            } else {
                val record = queue.removeAt(index)
                if (queue.isEmpty()) authorizedRecords.remove(key)
                record.verdict
            }
        } ?: return ToolRunResult(
            ToolResult.Error(
                "执行前复检未通过：该调用没有与当前会话/轮次/参数匹配的授权记录，未执行；请重新发起并确认。",
                PERMISSION_RECHECK_FAILED
            ).toTransportString(),
            true
        )
        val tool = toolRegistry.getTool(toolCall.name) ?: return null
        val eval = policyEngine.evaluate(
            tool, toolCall.name, toolCall.arguments, context.permissionMode
        )
        val blocked = eval.verdict == ToolPermissionPolicyEngine.Verdict.DENY ||
            (prior == ToolPermissionPolicyEngine.Verdict.ALLOW &&
                eval.verdict != ToolPermissionPolicyEngine.Verdict.ALLOW)
        if (!blocked) return null
        return ToolRunResult(
            ToolResult.Error(
                "执行前复检未通过：同批调用已改变文件系统状态（如新建符号链接）" +
                    "或授权规则已变化，该调用的授权依据失效，未执行；请重新发起并确认。",
                PERMISSION_RECHECK_FAILED
            ).toTransportString(),
            true
        )
    }

    /** 工具异常 message 回模型前脱敏+限长：异常文本可能内嵌凭据/请求头。 */
    private fun sanitizeToolErrorMessage(e: Throwable): String =
        com.hulicode.core.util.LogRedactor.redactInlineSecrets(e.message.orEmpty())
            .take(500)

    /** 路径锁键词法归一化：折叠 . 与 .. 段、重复斜杠，统一分隔符。 */
    private fun normalizeLockPath(raw: String): String {
        val unified = raw.trim().replace('\\', '/')
        val prefix = when {
            unified.startsWith("~/") -> "~/"
            unified.startsWith("/") -> "/"
            else -> ""
        }
        val parts = ArrayDeque<String>()
        for (part in unified.removePrefix(prefix).split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") {
                    parts.removeLast()
                } else if (prefix.isEmpty()) {
                    parts.addLast("..")
                }
                else -> parts.addLast(part)
            }
        }
        return prefix + parts.joinToString("/")
    }

    private suspend fun runToolSync(tool: AgentTool?, toolCall: ToolCall, context: AgentContext): ToolRunResult {
        val name = toolCall.name
        if (tool == null) {
            return ToolRunResult(ToolResult.Error("工具 $name 不存在", "TOOL_NOT_FOUND").toTransportString(), true)
        }
        return try {
            // 工具实现在此被调用；工作流本身在主线程收集，故统一切到 IO——避免远程模式下工具里的
            // 同步文件/网络 IO 阻塞主线程。依赖主线程的工具（浏览器）在自身实现内已切回 Main。
            withContext(Dispatchers.IO) {
                val result = tool.executeWithContext(toolCall.arguments, context.copy(toolCallId = toolCall.id))
                val attachments = if (name == "sendFile" || name == "generateImage") extractAttachments(result) else emptyList()
                val images = if (result is ToolResult.Success) result.images else emptyList()
                val transportResult = if (attachments.isNotEmpty()) stripAttachments(result) else result
                val processed = toolOutputStore.process(name, toolCall.id, transportResult)
                ToolRunResult(processed.toTransportString(), processed is ToolResult.Error, attachments, images)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 工具把取消转成 IOException 等时先确认仍活跃，已停止则放行取消不继续整批。
            currentCoroutineContext().ensureActive()
            ToolRunResult(ToolResult.Error("工具执行失败: ${sanitizeToolErrorMessage(e)}", "TOOL_EXECUTION_FAILED").toTransportString(), true)
        }
    }

    private suspend fun runToolDelegate(
        delegation: ToolDelegation,
        runId: String,
        toolCall: ToolCall,
        onEvent: suspend (AgentEvent) -> Unit
    ): ToolRunResult = try {
      withContext(Dispatchers.IO) {
        val live = StringBuilder()
        var lastEmitMs = 0L
        val result = pluginHookDispatcher.executeDelegatedTool(
            delegation, runId, toolCall.id, toolCall.name, JsonObject(toolCall.arguments)
        ) { chunk ->
            live.append(chunk).append('\n')
            if (live.length > LIVE_TAIL_CHARS) live.delete(0, live.length - LIVE_TAIL_CHARS)
            val now = System.currentTimeMillis()
            if (now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                lastEmitMs = now
                onEvent(AgentEvent.ToolCallProgress(toolCall.id, toolCall.name, live.toString()))
            }
        }
        val processed = toolOutputStore.process(toolCall.name, toolCall.id, result)
        ToolRunResult(processed.toTransportString(), processed is ToolResult.Error)
      }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // 委托（插件）工具抛错转工具错误，不整轮死；取消已在上方放行。
        ToolRunResult(ToolResult.Error("工具执行失败: ${sanitizeToolErrorMessage(e)}", "TOOL_EXECUTION_FAILED").toTransportString(), true)
    }

    private suspend fun runToolStream(
        tool: StreamingAgentTool,
        toolCall: ToolCall,
        context: AgentContext,
        onEvent: suspend (AgentEvent) -> Unit
    ): ToolRunResult {
        return try {
            // 同 runToolSync：流式工具也可能在主线程收集上下文里被驱动，统一切 IO。
            withContext(Dispatchers.IO) {
                val live = StringBuilder()
                var lastEmitMs = 0L
                var finalResult: ToolResult? = null
                tool.executeStream(toolCall.arguments, context).collect { ev ->
                    when (ev) {
                        is ToolStreamEvent.Progress -> {
                            live.append(ev.chunk).append('\n')
                            if (live.length > LIVE_TAIL_CHARS) {
                                live.delete(0, live.length - LIVE_TAIL_CHARS)
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                                lastEmitMs = now
                                onEvent(AgentEvent.ToolCallProgress(toolCall.id, toolCall.name, live.toString()))
                            }
                        }
                        is ToolStreamEvent.Completed -> finalResult = ev.result
                    }
                }
                val result = finalResult ?: ToolResult.Error("流式工具未返回结果", "MISSING_STREAM_RESULT")
                val processed = toolOutputStore.process(toolCall.name, toolCall.id, result)
                val images = if (result is ToolResult.Success) result.images else emptyList()
                ToolRunResult(processed.toTransportString(), processed is ToolResult.Error, images = images)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 工具把取消转成 IOException 等时先确认仍活跃，已停止则放行取消不继续整批。
            currentCoroutineContext().ensureActive()
            ToolRunResult(ToolResult.Error("工具执行失败: ${sanitizeToolErrorMessage(e)}", "TOOL_EXECUTION_FAILED").toTransportString(), true)
        }
    }

    /**
     * 从 sendFile 工具结果的 `files` 数组提取文件卡片元数据（含宿主本地路径，供 UI 打开文件用）。
     * 任一文件缺关键字段则整体返回空（与 sendFile 的原子语义一致）。
     */
    private fun extractAttachments(result: ToolResult): List<AgentAttachment> {
        val data = (result as? ToolResult.Success)?.data as? JsonObject ?: return emptyList()
        val files = data["files"] as? JsonArray ?: return emptyList()
        val attachments = files.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val localPath = obj["local_path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: path.substringAfterLast('/')
            val mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream"
            AgentAttachment(
                fileName = name,
                containerPath = path,
                localPath = localPath,
                mimeType = mimeType,
                sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
                isImage = obj["is_image"]?.jsonPrimitive?.booleanOrNull ?: mimeType.startsWith("image/")
            )
        }
        return if (attachments.size == files.size) attachments else emptyList()
    }

    /** 从回传给模型的 sendFile 结果中剥离宿主本地路径（模型只应看到容器路径）。 */
    private fun toolResultSuccessData(raw: String): JsonElement? {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        if ((obj["status"] as? JsonPrimitive)?.contentOrNull != "success") return null
        return obj["data"]
    }

    private fun replaceToolResultData(raw: String, data: JsonElement): String {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return raw
        return JsonObject(obj.toMutableMap().apply { this["data"] = data }).toString()
    }

    private fun stripAttachments(result: ToolResult): ToolResult {
        val success = result as? ToolResult.Success ?: return result
        val data = success.data as? JsonObject ?: return result
        val strippedFiles = (data["files"] as? JsonArray)?.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            JsonObject(obj.toMutableMap().apply { remove("local_path") })
        } ?: return result
        val strippedData = data.toMutableMap().apply {
            this["files"] = JsonArray(strippedFiles)
            this["files_attached"] = JsonPrimitive(true)
        }
        return ToolResult.Success(JsonObject(strippedData))
    }

    /** 构造有界参数预览，避免大文件内容等巨型参数整段序列化造成额外内存/CPU 开销。 */
    private fun boundedArgsPreview(toolName: String, arguments: Map<String, JsonElement>): String {
        // 敏感参数递归脱敏（含 config 字符串里的 apiKey、appControl 的密码类 value），
        // 避免明文进 UI 记录与日志。
        val redacted = com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
            .redact(toolName, JsonObject(arguments))
        val preview = JsonObject(redacted.mapValues { (_, value) -> truncatePreviewValue(value) })
        return preview.toString().take(500)
    }

    private fun truncatePreviewValue(value: JsonElement): JsonElement {
        if (value is JsonPrimitive) {
            return if (value.isString && value.content.length > 160) JsonPrimitive(value.content.take(160) + "…") else value
        }
        val raw = value.toString()
        return if (raw.length > 160) JsonPrimitive(raw.take(160) + "…") else value
    }

    private suspend fun requestPermissionIfNeeded(
        tool: AgentTool?,
        callId: String,
        arguments: Map<String, JsonElement>,
        argsPreview: String,
        mode: AgentMode,
        sessionId: String?,
        hook: RunHookContext,
        excludedPluginId: String? = null
    ): PermissionCheckResult {
        if (tool == null) {
            return PermissionCheckResult(true)
        }

        // planMode 退出 PLAN 时，后续会有计划审查面板兜底用户决策，
        // 此处权限弹窗冗余，直接放行；进入 PLAN 的方向无后续审查面板，仍走权限弹窗。
        if (tool.name == "planMode" && mode == AgentMode.PLAN) {
            val action = (arguments["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            if (action == "exit") {
                return PermissionCheckResult(true)
            }
        }

        val eval = policyEngine.evaluate(tool, tool.name, arguments, mode)
        if (eval.verdict == ToolPermissionPolicyEngine.Verdict.DENY) {
            val reason = eval.denyReason ?: "该工具被项目安全规则策略禁止执行"
            val code = if (mode == AgentMode.PLAN) "PLAN_MODE_REJECTED" else "SYSTEM_DENIED"
            return PermissionCheckResult(false, reason, code)
        }

        // AUTO_APPROVE 不再绕过引擎结论：引擎对安全 AUTO 工具直接 ALLOW，
        // 对敏感读（工作区外/敏感路径）给出强制 ASK，此处必须尊重 ASK，
        // 否则 readFile/list/search 可被桥接等会话用来读任意文件。
        return when (eval.verdict) {
            ToolPermissionPolicyEngine.Verdict.ALLOW ->
                PermissionCheckResult(true, verdict = ToolPermissionPolicyEngine.Verdict.ALLOW)
            ToolPermissionPolicyEngine.Verdict.DENY -> PermissionCheckResult(false)
            ToolPermissionPolicyEngine.Verdict.ASK -> {
                // 模式切换仍由本人确认；代审核可拒绝任何 ASK，但只能放行可记忆的
                // 普通 ASK（不可记忆的强制确认见下方 ALLOW 分支）。
                if (tool.name != "planMode") {
                    val review = pluginHookDispatcher.reviewPermission(
                        runId = hook.runId,
                        sessionId = sessionId,
                        mode = mode.name,
                        scope = hook.scope,
                        agentName = hook.agentName,
                        callId = callId,
                        toolName = tool.name,
                        arguments = JsonObject(arguments),
                        excludedPluginId = excludedPluginId
                    )
                    when (review.decision) {
                        PermissionReviewDecision.ALLOW -> {
                            // 代审核只能放行可记忆的普通 ASK：不可记忆即强制逐次确认
                            // （敏感读、灾难性 rm 提权、浏览器 evaluate、task 删除等），
                            // 插件代批等于绕过用户本人确认，忽略其 ALLOW 交回弹窗。
                            if (!eval.requiresInAppConfirmation &&
                                eval.rememberablePatterns.isNotEmpty() &&
                                com.hulicode.feature.agent.domain.permission
                                    .SensitiveToolArguments.isPluginApprovable(tool.name)
                            ) {
                                return PermissionCheckResult(
                                    true, verdict = ToolPermissionPolicyEngine.Verdict.ASK
                                )
                            }
                        }
                        PermissionReviewDecision.DENY -> return PermissionCheckResult(
                            approved = false,
                            denyReason = review.reason ?: "插件代审核拒绝了该工具调用",
                            errorCode = PLUGIN_REVIEW_DENIED
                        )
                        PermissionReviewDecision.PASS -> Unit
                    }
                }
                val base = tool.buildPermissionRequestAsync(callId, arguments, argsPreview)
                val request = base.copy(
                    title = eval.askTitle ?: base.title,
                    rememberablePatterns = eval.rememberablePatterns,
                    rememberDisabledReason = eval.rememberDisabledReason,
                    // 强确认标记以引擎结论为准并与工具自带标记取或：桥接/插件代批
                    // 据此拒绝放行；本地通知带详情可直接允许/拒绝。
                    requiresInAppConfirmation = base.requiresInAppConfirmation ||
                        eval.requiresInAppConfirmation,
                    sessionId = sessionId.orEmpty()
                )
                when (permissionManager.awaitApproval(request)) {
                    PermissionChoice.REJECT -> PermissionCheckResult(false, "用户拒绝执行该工具", "USER_REJECTED")
                    PermissionChoice.ONCE -> PermissionCheckResult(
                        true, verdict = ToolPermissionPolicyEngine.Verdict.ASK
                    )
                    PermissionChoice.ALWAYS -> {
                        if (eval.rememberablePatterns.isNotEmpty()) {
                            policyEngine.remember(tool.name, eval.rememberablePatterns, PermissionScope.PROJECT)
                        }
                        PermissionCheckResult(
                            true, verdict = ToolPermissionPolicyEngine.Verdict.ASK
                        )
                    }
                }
            }
        }
    }
}

internal fun appendPlanModeNotice(rawToolResult: String, notice: String): String {
    val result = Json.parseToJsonElement(rawToolResult).jsonObject
    val data = result.getValue("data").jsonPrimitive.content
    return JsonObject(result + ("data" to JsonPrimitive("$data\n\n${notice.trim()}"))).toString()
}
