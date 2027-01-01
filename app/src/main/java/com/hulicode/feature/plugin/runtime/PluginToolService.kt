package com.hulicode.feature.plugin.runtime

import com.hulicode.core.util.FileLogger
import com.hulicode.core.workspace.model.BrowserWorkspaceToken
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.RemoteSshConnection
import com.hulicode.feature.agent.domain.model.AgentContext
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.agent.domain.permission.PermissionRulesRepository
import com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.plugin.domain.PluginHostException
import com.hulicode.feature.plugin.domain.PluginHostPaths
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.plugin.domain.InstalledPlugin
import com.hulicode.feature.plugin.domain.PluginCapability
import com.hulicode.feature.plugin.domain.hasCapability
import com.hulicode.feature.execution.domain.ExecutionModeHolder
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 插件把模型返回的工具调用交给宿主执行的入口。
 *
 * 只允许内置与 MCP 工具（`plugin__` 命名空间一律拒绝），并复用聊天页同一套权限策略与
 * [ToolPermissionManager]：ASK 的请求以 [PendingToolPermission.ORIGIN_PLUGIN] 挂起，只在插件
 * 自己的会话里可见，不进入聊天页弹窗与侧边栏等待指示。插件不走聊天页的插件代审核链，
 * 请求只交给插件页面呈现，由使用者选择后通过 [pending] / [resolve] 回传。
 * 插件自己回传审批结果，因此策略引擎的 ASK 不构成对插件的安全边界：Shizuku 这类高危工具
 * 另经 [PluginShizukuRunner.requireGrant] 校验清单声明与使用者授权，未授权不进入策略评估。
 * 同理插件回传的 `always` 一律降级为单次放行、绝不记忆为已信任规则——宿主无法区分
 * 「用户在插件页点了始终允许」与「插件代码自批」，持久授权只能由用户在 App 内
 * （聊天弹窗「始终允许」/权限设置）建立。
 *
 * 会话 id 以 `plugin:<插件 ID>` 为根，插件可加 `:` 后缀区分自己的多个任务；不能使用其它会话，
 * 避免读到或放行聊天页的授权请求。
 */
@Singleton
class PluginToolService @Inject constructor(
    private val pluginManager: PluginManager,
    private val workspaceRepository: WorkspaceRepository,
    private val toolRegistry: ToolRegistry,
    private val policyEngine: ToolPermissionPolicyEngine,
    private val permissionManager: ToolPermissionManager,
    private val executionModeHolder: ExecutionModeHolder,
    private val remoteSshConnection: RemoteSshConnection,
    private val shizukuRunner: PluginShizukuRunner,
    // 按工具所属 server 的传输形态判 MCP / MCP_STDIO；默认空仅为单测
    // 手工构造兼容，宿主注入时必有实例，缺失时回退插件自有 server 声明。
    private val mcpManager: McpManager? = null
) {

    /** 待审批请求 → 发起它的会话；resolve 只带 requestId，需要据此找回会话。 */
    private val approvalSessions = ConcurrentHashMap<String, String>()

    /**
     * 执行一次工具调用。
     *
     * `timeoutMs` 同时约束等待授权与执行本身：前者超时抛 `TOOL_APPROVAL_TIMEOUT`，
     * 后者抛 `TOOL_TIMEOUT`。策略拒绝、用户拒绝与工具不存在分别抛 `TOOL_DENIED` /
     * `TOOL_USER_REJECTED` / `TOOL_NOT_FOUND`。
     */
    suspend fun execute(pluginId: String, params: JsonObject): JsonElement {
        val plugin = ensureActive(pluginId)
        val name = PluginHostPaths.requireString(params, "name").trim()
        if (name.isEmpty()) throw paramInvalid("name is blank")
        if (name.startsWith(PLUGIN_TOOL_PREFIX)) {
            throw PluginHostException(
                "TOOL_NOT_ALLOWED",
                "plugin tools cannot be executed through tools.execute: $name"
            )
        }
        if (name in SESSION_BOUND_TOOLS) {
            throw PluginHostException(
                "TOOL_NOT_ALLOWED",
                "tool requires a chat session: $name"
            )
        }
        val tool = toolRegistry.getTool(name)
            ?: throw PluginHostException("TOOL_NOT_FOUND", "tool not found: $name")
        // 敏感工具不经插件 host API 执行：审批请求由插件自己回传（tools.resolve），
        // ASK 对插件不构成边界，自批即可拿到凭据/配置/设备控制。Shizuku 例外——
        // 它另有清单声明 + 用户逐插件授权（requireShizukuGrant）作为真实边界。
        if (name in PLUGIN_FORBIDDEN_TOOLS) {
            throw PluginHostException(
                "TOOL_NOT_ALLOWED",
                "sensitive tool cannot be executed through tools.execute: $name"
            )
        }
        requireShizukuGrant(name, pluginId)
        // tool_execution 不得越过未授能力：命令类需 runtime、写文件需
        // file_access、MCP 工具按所属 server 传输形态需 mcp（远程）或
        // mcp_stdio（本地命令），未授直接拒绝，不进自批审批链。纯 stdio
        // 插件只声明 mcp_stdio，旧判定只认 mcp 时其工具永远授不了。
        val required = requiredCapability(name, plugin)
        if (required != null && !plugin.hasCapability(required)) {
            throw PluginHostException(
                "CAPABILITY_NOT_GRANTED",
                "tool $name requires ${required.key} capability"
            )
        }
        val arguments = readArguments(params)
        val sessionId = resolveSessionId(pluginId, params)
        val timeoutMs = readTimeoutMs(params)

        val context = buildContext(params, sessionId, bindBrowser = name == "browser")
        val guard = ExecutionGuard(pluginId, context.projectRoot, context.browserWorkspaceToken)
        return guard.run {
            val project = policyEngine.captureProject(context.projectRoot)
            guard.check()
            val eval = policyEngine.evaluate(tool, name, arguments, AgentMode.BUILD, project)
            guard.check()
            if (eval.verdict == ToolPermissionPolicyEngine.Verdict.DENY) {
                throw PluginHostException(
                    "TOOL_DENIED",
                    eval.denyReason ?: "tool denied by permission policy: $name"
                )
            }
            // AUTO_APPROVE 不绕过 ASK：引擎对敏感读（工作区外/敏感路径）给强制 ASK，
            // 插件读任意文件必须经审批呈现，不能凭工具默认策略直通。
            val needsApproval = eval.verdict == ToolPermissionPolicyEngine.Verdict.ASK
            // 插件自批只限低危白名单：非低危工具（Bash/写文件/终端/MCP 等）
            // 只要策略判定 ASK 就直接拒绝，由用户在聊天页亲自确认；
            // Shizuku 例外——它另有清单声明 + 用户逐插件授权作为真实边界。
            if (needsApproval && name != SHIZUKU_TOOL &&
                !com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
                    .isPluginApprovable(name)
            ) {
                throw PluginHostException(
                    "TOOL_DENIED",
                    "this call requires user confirmation in chat: $name"
                )
            }
            if (needsApproval) {
                awaitApproval(tool, name, arguments, eval, sessionId, timeoutMs, project, guard)
                // 等待审批期间使用者可能已在插件详情里收回 Shizuku 授权。
                requireShizukuGrant(name, pluginId)
            }

            guard.check()
            val result = try {
                withTimeoutOrNull(timeoutMs) {
                    // 工具后端仍动态选路；这里只保护调用边界，不能原子锁住后端内部的所有挂起点。
                    guard.check()
                    tool.executeWithContext(arguments, context)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PluginHostException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w("PluginToolService", "插件调用工具失败: $pluginId/$name", e)
                throw PluginHostException("TOOL_ERROR", e.message ?: e.javaClass.simpleName)
            } ?: throw PluginHostException("TOOL_TIMEOUT", "tool execution timed out: $name")
            guard.check()
            resultJson(result)
        }
    }

    /** 当前会话里由本插件发起的待审批请求；没有时 `approval` 为 null。 */
    fun pending(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val sessionId = resolveSessionId(pluginId, params)
        val approval = permissionManager.pendingForSession(sessionId)
            ?.takeIf { it.origin == PendingToolPermission.ORIGIN_PLUGIN }
        return buildJsonObject {
            put("approval", approval?.let(::approvalJson) ?: JsonNull)
        }
    }

    /** 回传使用者对 [pending] 请求的选择；只允许处理本插件会话里 origin=plugin 的请求。 */
    fun resolve(pluginId: String, params: JsonObject): JsonElement {
        ensureActive(pluginId)
        val requestId = PluginHostPaths.requireString(params, "requestId").trim()
        if (requestId.isEmpty()) throw paramInvalid("requestId is blank")
        val sessionId = approvalSessions[requestId] ?: defaultSessionId(pluginId)
        val baseSessionId = defaultSessionId(pluginId)
        if (sessionId != baseSessionId && !sessionId.startsWith("$baseSessionId:")) {
            throw PluginHostException("APPROVAL_NOT_FOUND", "tool approval not found: $requestId")
        }
        val pending = permissionManager.pendingForSession(sessionId)
            ?.takeIf { it.id == requestId && it.origin == PendingToolPermission.ORIGIN_PLUGIN }
            ?: throw PluginHostException("APPROVAL_NOT_FOUND", "tool approval not found: $requestId")
        val rawChoice = PluginHostPaths.requireString(params, "choice").trim().lowercase()
        // 纵深防御：非低危白名单工具不得由插件回传批准（Shizuku 授权例外），
        // 强确认/不可记忆同样不得代批。
        if (rawChoice != "reject" && pending.toolName != SHIZUKU_TOOL &&
            (pending.requiresInAppConfirmation ||
                pending.rememberablePatterns.isEmpty() ||
                !com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
                    .isPluginApprovable(pending.toolName))
        ) {
            throw PluginHostException(
                "APPROVAL_FORBIDDEN",
                "sensitive approvals must be confirmed by the user in the app"
            )
        }
        val choice = when (rawChoice) {
            "once" -> PermissionChoice.ONCE
            // always 降级单次：插件自批不得生成已信任的持久规则（见类注释）。
            "always" -> PermissionChoice.ONCE
            "reject" -> PermissionChoice.REJECT
            else -> throw paramInvalid("unknown approval choice")
        }
        permissionManager.resolve(requestId, choice)
        return buildJsonObject { put("ok", true) }
    }

    /** Shizuku 以 adb shell 身份直接操作宿主系统，与 `shizuku.exec` 共用同一道插件级授权闸。 */
    private suspend fun requireShizukuGrant(name: String, pluginId: String) {
        if (name != SHIZUKU_TOOL) return
        try {
            shizukuRunner.requireGrant(pluginId)
        } catch (e: PluginShizukuException) {
            throw PluginHostException(e.code, e.message.orEmpty())
        }
    }

    private suspend fun awaitApproval(
        tool: AgentTool,
        name: String,
        arguments: Map<String, JsonElement>,
        eval: ToolPermissionPolicyEngine.EvalResult,
        sessionId: String,
        timeoutMs: Long,
        project: PermissionRulesRepository.ProjectContext,
        guard: ExecutionGuard
    ) {
        val callId = "plugin-tool-${UUID.randomUUID()}"
        // 审批预览回传给插件呈现：先脱敏，env/headers/secret 明文不得借审批通道外发。
        val argsPreview = com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
            .redact(name, JsonObject(arguments)).toString().take(MAX_ARGS_PREVIEW_CHARS)
        // 用异步版：appControl 等工具的强确认详情（新旧值/插件权限来源）只在异步版生成，
        // 同步版会让插件侧审批只看到通用摘要。
        val request = tool.buildPermissionRequestAsync(callId, arguments, argsPreview).copy(
            rememberablePatterns = eval.rememberablePatterns,
            rememberDisabledReason = eval.rememberDisabledReason,
            sessionId = sessionId,
            origin = PendingToolPermission.ORIGIN_PLUGIN
        )
        guard.check()
        approvalSessions[callId] = sessionId
        val choice = try {
            withTimeoutOrNull(timeoutMs) {
                guard.check()
                permissionManager.awaitApproval(request)
            }
        } finally {
            approvalSessions.remove(callId)
        }
        guard.check()
        if (choice == null) {
            throw PluginHostException("TOOL_APPROVAL_TIMEOUT", "tool approval timed out: $name")
        }
        when (choice) {
            PermissionChoice.REJECT ->
                throw PluginHostException("TOOL_USER_REJECTED", "user rejected tool execution: $name")
            // 纵深防御：即便 ALWAYS 从其他入口到达此处也不记忆，持久授权只认 App 内确认。
            PermissionChoice.ALWAYS -> Unit
            PermissionChoice.ONCE -> Unit
        }
    }

    private inner class ExecutionGuard(
        private val pluginId: String,
        private val workspacePath: String,
        private val browserToken: BrowserWorkspaceToken?
    ) {
        private val backend = executionModeHolder.currentBackend()
        private val backendId = backend.id
        private val environmentKey = backend.environmentCacheKey()
        private val failure = AtomicReference<PluginHostException?>()
        private val invalidated = CompletableDeferred<PluginHostException>()

        private fun refresh(
            currentWorkspacePath: String? = workspaceRepository.current.value?.path,
            currentBackend: ExecutionBackend = executionModeHolder.currentBackend(),
            pluginActive: Boolean = pluginManager.plugins.value.any { it.id == pluginId && it.isActive }
        ) {
            if (failure.get() != null) return
            // 守卫检查本身抛错（含 Error）按失效关闭：记录并置 STALE，不让 watcher 死掉后继续放行。
            val error = try {
                when {
                    !pluginActive -> PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
                    currentWorkspacePath != workspacePath ||
                        (browserToken != null && workspaceRepository.browserWorkspaceToken.value !== browserToken) ||
                        currentBackend.id != backendId ||
                        currentBackend.environmentCacheKey() != environmentKey ->
                        PluginHostException("STALE_CONTEXT", "tool execution context has changed")
                    else -> null
                }
            } catch (e: Throwable) {
                FileLogger.w("PluginToolService", "插件工具执行守卫检查失败，按失效处理: $pluginId", e)
                PluginHostException("STALE_CONTEXT", "tool execution context check failed")
            }
            if (error != null && failure.compareAndSet(null, error)) invalidated.complete(error)
        }

        fun check() {
            refresh()
            failure.get()?.let { throw it }
        }

        suspend fun <T> run(block: suspend () -> T): T = supervisorScope {
            // Unconfined 让状态发布时立即留下失效标记，避免切走再切回恢复旧授权。
            // watcher 单项隔离：refresh 默认参数求值抛错也不能让 watcher 永久失效。
            fun refreshSafely(block: () -> Unit) {
                runCatching(block)
                    .onFailure { FileLogger.w("PluginToolService", "插件工具守卫 watcher 刷新失败: $pluginId", it) }
            }
            val watchers = listOf(
                launch(Dispatchers.Unconfined) {
                    workspaceRepository.current.collect { refreshSafely { refresh(currentWorkspacePath = it?.path) } }
                },
                launch(Dispatchers.Unconfined) {
                    executionModeHolder.activeBackend.collect { refreshSafely { refresh(currentBackend = it) } }
                },
                launch(Dispatchers.Unconfined) {
                    pluginManager.plugins.collect { plugins ->
                        refreshSafely { refresh(pluginActive = plugins.any { it.id == pluginId && it.isActive }) }
                    }
                },
                launch(Dispatchers.Unconfined) {
                    remoteSshConnection.connectionState.collect { refreshSafely { refresh() } }
                },
                browserToken?.let {
                    launch(Dispatchers.Unconfined) {
                        workspaceRepository.browserWorkspaceToken.collect { refreshSafely { refresh() } }
                    }
                },
                // config 只有同步快照，没有专门的身份流；连接状态之外补充有界检查。
                launch {
                    while (isActive) {
                        refreshSafely { refresh() }
                        delay(CONTEXT_CHECK_INTERVAL_MS)
                    }
                }
            ).filterNotNull()
            val execution = async {
                check()
                block()
            }
            try {
                select {
                    invalidated.onAwait { throw it }
                    execution.onAwait {
                        check()
                        it
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                check()
                throw e
            } finally {
                runCatching { execution.cancel() }
                    .onFailure { FileLogger.w("PluginToolService", "取消插件工具执行失败: $pluginId", it) }
                watchers.forEach { watcher ->
                    runCatching { watcher.cancel() }
                        .onFailure { FileLogger.w("PluginToolService", "取消插件工具守卫 watcher 失败: $pluginId", it) }
                }
            }
        }
    }

    private fun readArguments(params: JsonObject): Map<String, JsonElement> {
        val raw = params["arguments"] ?: return emptyMap()
        if (raw is JsonNull) return emptyMap()
        val arguments = raw as? JsonObject ?: throw paramInvalid("arguments must be an object")
        if (arguments.toString().length > MAX_ARGS_CHARS) {
            throw paramInvalid("arguments are too large")
        }
        return arguments
    }

    /** `plugin:<插件 ID>` 或它的 `:` 后缀子会话；其它会话一律拒绝。 */
    private fun resolveSessionId(pluginId: String, params: JsonObject): String {
        val requested = optionalString(params, "sessionId")?.trim().orEmpty()
        if (requested.isEmpty()) return defaultSessionId(pluginId)
        val base = defaultSessionId(pluginId)
        if (requested != base && !requested.startsWith("$base:")) {
            throw PluginHostException("SESSION_FORBIDDEN", "sessionId is outside the plugin namespace")
        }
        return requested
    }

    private fun defaultSessionId(pluginId: String): String = "$SESSION_PREFIX$pluginId"

    private fun readTimeoutMs(params: JsonObject): Long {
        val raw = params["timeoutMs"] ?: return DEFAULT_TIMEOUT_MS
        val value = (raw as? JsonPrimitive)?.longOrNull
            ?: throw paramInvalid("timeoutMs must be a number")
        return value.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
    }

    private fun buildContext(params: JsonObject, sessionId: String, bindBrowser: Boolean): AgentContext {
        val raw = params["context"]
        val context = when {
            raw == null || raw is JsonNull -> null
            else -> raw as? JsonObject ?: throw paramInvalid("context must be an object")
        }
        val workspace = workspaceRepository.current.value?.takeIf { it.path.isNotBlank() }
            ?: throw PluginHostException("WORKSPACE_UNAVAILABLE", "no active workspace")
        val browserToken = if (bindBrowser) {
            workspaceRepository.bindBrowserWorkspace(workspace.ref)
                ?: throw PluginHostException("STALE_CONTEXT", "browser workspace is changing")
        } else null
        return AgentContext(
            currentFile = context?.let { optionalString(it, "path") },
            selectedCode = context?.let { optionalString(it, "selection") },
            projectRoot = workspace.path,
            language = context?.let { optionalString(it, "language") },
            sessionId = sessionId,
            mode = AgentMode.BUILD,
            browserWorkspaceToken = browserToken
        )
    }

    private fun resultJson(result: ToolResult): JsonElement = when (result) {
        is ToolResult.Success -> buildJsonObject {
            put("status", "success")
            putData(result.data)
            if (result.images.isNotEmpty()) putImages(result.images)
        }
        is ToolResult.Error -> buildJsonObject {
            put("status", "error")
            put("message", result.message)
            put("code", result.code)
        }
        is ToolResult.Partial -> buildJsonObject {
            put("status", "partial")
            putData(result.data)
            put("message", result.message)
        }
    }

    /** 结果数据超过 [MAX_DATA_BYTES] 时改为截断后的字符串，并标记 dataTruncated。 */
    private fun JsonObjectBuilder.putData(data: JsonElement) {
        val encoded = data.toString()
        if (encoded.toByteArray(Charsets.UTF_8).size <= MAX_DATA_BYTES) {
            put("data", data)
        } else {
            put("data", truncateUtf8(encoded, MAX_DATA_BYTES))
            put("dataTruncated", true)
        }
    }

    /** 单图 base64 与总量都有上限；放不下的图整张省略，并标记 imagesTruncated。 */
    private fun JsonObjectBuilder.putImages(images: List<AgentImage>) {
        val kept = mutableListOf<JsonObject>()
        var total = 0
        var truncated = false
        images.forEach { image ->
            val size = image.base64Data.length
            if (size > MAX_IMAGE_BASE64_BYTES || total + size > MAX_TOTAL_IMAGE_BASE64_BYTES) {
                truncated = true
                return@forEach
            }
            total += size
            kept += buildJsonObject {
                put("mimeType", image.mimeType)
                put("base64", image.base64Data)
                image.path.takeIf { it.isNotBlank() }?.let { put("path", it) }
            }
        }
        if (kept.isNotEmpty()) put("images", JsonArray(kept))
        if (truncated) put("imagesTruncated", true)
    }

    /** 按 UTF-8 字节上限截断，且不切断多字节字符。 */
    private fun truncateUtf8(value: String, maxBytes: Int): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return value
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun approvalJson(pending: PendingToolPermission): JsonObject = buildJsonObject {
        val redact = com.hulicode.feature.agent.domain.permission.SensitiveToolArguments::redactInlineSecrets
        put("id", pending.id)
        put("toolName", pending.toolName)
        put("title", redact(pending.title))
        put("summary", redact(pending.summary))
        put("details", redact(pending.details).take(MAX_APPROVAL_DETAIL_CHARS))
        put("argsPreview", redact(pending.argsPreview).take(MAX_APPROVAL_DETAIL_CHARS))
        put("sessionId", pending.sessionId)
        put("rememberablePatterns", JsonArray(pending.rememberablePatterns.map { JsonPrimitive(it) }))
        pending.rememberDisabledReason?.let { put("rememberDisabledReason", it) }
    }

    private fun ensureActive(pluginId: String): com.hulicode.feature.plugin.domain.InstalledPlugin {
        pluginManager.ensureLoaded()
        return pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
    }

    /** 工具所需的额外插件能力（tool_execution 之外）；null 表示不额外要求。 */
    private fun requiredCapability(
        name: String,
        plugin: InstalledPlugin
    ): PluginCapability? = when {
        name in setOf("Bash", "terminal") -> PluginCapability.RUNTIME
        name in setOf("writeFile", "editFile", "generateImage", "deleteFile", "moveFile") ->
            PluginCapability.FILE_ACCESS
        name.startsWith("mcp__") ->
            if (isStdioMcpTool(name, plugin)) PluginCapability.MCP_STDIO
            else PluginCapability.MCP
        else -> null
    }

    /**
     * mcp__ 工具所属 server 是否为本地 stdio：先查宿主注册表（覆盖用户、
     * 项目与其它插件的 server），查不到再按本插件声明的 server 名前缀
     * 判定；仍未知按远程处理（fail-closed 到旧的 mcp 能力，不放宽）。
     */
    private fun isStdioMcpTool(name: String, plugin: InstalledPlugin): Boolean {
        mcpManager?.toolServerIsStdio(name)?.let { return it }
        return plugin.content.mcp.any { server ->
            server.config.isStdio && name.startsWith("mcp__${server.config.name}__")
        }
    }

    private fun optionalString(params: JsonObject, key: String): String? {
        val raw = params[key] ?: return null
        return (raw as? JsonPrimitive)?.contentOrNull
            ?: throw paramInvalid("$key must be a string")
    }

    private fun paramInvalid(message: String): PluginHostException =
        PluginHostException("PARAM_INVALID", message)

    private companion object {
        const val SESSION_PREFIX = "plugin:"
        const val PLUGIN_TOOL_PREFIX = "plugin__"
        const val SHIZUKU_TOOL = "Shizuku"
        const val CONTEXT_CHECK_INTERVAL_MS = 100L
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val MIN_TIMEOUT_MS = 1_000L
        const val MAX_TIMEOUT_MS = 600_000L
        const val MAX_ARGS_PREVIEW_CHARS = 500
        const val MAX_APPROVAL_DETAIL_CHARS = 4_000
        const val MAX_DATA_BYTES = 256 * 1024
        const val MAX_ARGS_CHARS = 2 * 1024 * 1024
        const val MAX_IMAGE_BASE64_BYTES = 1536 * 1024
        const val MAX_TOTAL_IMAGE_BASE64_BYTES = 2 * 1024 * 1024

        /** 凭据/配置/设备/外发类敏感工具：插件可自批审批，故整类拒绝经 host API 执行。 */
        val PLUGIN_FORBIDDEN_TOOLS = setOf(
            "manageCredentials", "githubRepo", "manageMcp", "appControl", "androidCli", "Root", "PhoneControl",
            "ImBridgeSend", "remoteConnection", "browser"
        )

        /** 依赖聊天会话/Agent 上下文的工具，插件侧无法提供对应上下文，直接拒绝。 */
        val SESSION_BOUND_TOOLS = setOf(
            "askUserQuestion",
            "planMode",
            "goalStatus",
            "todo",
            "task",
            "messageParent"
        )
    }
}
