package com.hulicode.feature.plugin.runtime

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.CommandEngine
import com.hulicode.feature.plugin.domain.PluginHostException
import com.hulicode.feature.plugin.domain.PluginHostPaths
import com.hulicode.feature.plugin.domain.PluginCapability
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.domain.declaredCapabilities
import com.hulicode.feature.plugin.domain.hasCapability
import com.hulicode.feature.plugin.overlay.PluginOverlayException
import com.hulicode.feature.plugin.overlay.PluginOverlayManager
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.execution.domain.PathHomeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/** 宿主 API 的传输来源；来源决定可见能力和模型句柄的生命周期归属。 */
enum class PluginHostApiOrigin {
    PAGE,
    PROCESS,
    OVERLAY
}

/**
 * 页面、插件进程和浮层共用的宿主能力分发器。
 *
 * 各传输桥只负责协议编解码、生命周期和自身的窄权限能力；文件、会话、模型、工具、终端等
 * 公共能力在这里完成方法归一化、参数组装、业务服务调用和错误码转换。
 */
@Singleton
class PluginHostApiDispatcher @Inject constructor(
    private val pluginManager: PluginManager,
    private val fileAccess: FileAccessProvider,
    private val homeResolver: PathHomeResolver,
    private val commandEngine: CommandEngine,
    private val notifier: PluginNotifier,
    private val terminalRunner: PluginTerminalRunner,
    private val shizukuRunner: PluginShizukuRunner,
    private val tipManager: PluginTipManager,
    private val overlayManager: PluginOverlayManager,
    private val chatService: PluginChatService,
    private val modelService: PluginModelService,
    private val providerService: PluginProviderService,
    private val secretStore: PluginSecretStore,
    private val systemService: PluginSystemService,
    private val introspectionService: PluginIntrospectionService,
    private val toolService: PluginToolService,
    private val permissionService: PluginPermissionService,
    private val httpService: PluginHttpService,
    private val portService: PluginPortService,
    private val workspaceHostService: PluginWorkspaceHostService,
    private val externalSessionHostService: ExternalSessionHostService,
    private val externalSessionQuestionService: ExternalSessionQuestionService,
    private val workflowAttachmentRegistry: PluginWorkflowAttachmentRegistry
) {
    suspend fun dispatch(
        pluginId: String,
        method: String,
        params: JsonObject,
        origin: PluginHostApiOrigin,
        workspaceRoot: () -> String,
        modelOrigin: String = origin.name.lowercase()
    ): JsonElement {
        try {
            return dispatchInternal(pluginId, method, params, origin, workspaceRoot, modelOrigin)
        } catch (e: CancellationException) {
            throw e
        } catch (e: PluginHostException) {
            throw e
        } catch (e: PluginProcessException) {
            throw PluginHostException(e.code, e.message)
        } catch (e: PluginOverlayException) {
            throw PluginHostException(e.code, e.message.orEmpty())
        } catch (e: PluginTerminalException) {
            throw PluginHostException(e.code, e.message)
        } catch (e: PluginShizukuException) {
            throw PluginHostException(e.code, e.message.orEmpty())
        } catch (e: PluginTipException) {
            throw PluginHostException(e.code, e.message.orEmpty())
        } catch (e: Throwable) {
            // 宿主 API 总边界：未分类 Exception/Error 一律转 HOST_ERROR 回给插件，
            // 只降级本次调用，不冒泡打死整进程；取消已在上方重抛。
            FileLogger.e("PluginHostApiDispatcher", "宿主 API 调用失败: $pluginId/$method", e)
            throw PluginHostException("HOST_ERROR", e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun dispatchInternal(
        pluginId: String,
        method: String,
        params: JsonObject,
        origin: PluginHostApiOrigin,
        workspaceRoot: () -> String,
        modelOrigin: String
    ): JsonElement {
        val name = method.removePrefix("host.")
        // 能力分级（中央门禁，各服务自身的 ensureActive/授权校验仍保留）：
        // 1) 停用/卸载后常驻进程与缓存页面不得再调任何宿主 API；
        // 2) 按方法映射逐能力授权 fail-closed：高危能力（模型/外部会话/
        //    工作流/MCP/代审核）未在启用确认或详情里单独获授一律拒绝，
        //    启用本身不再等于全信任；bash/终端/Shizuku 要求清单真实声明
        //    运行时能力，纯声明式（主题/技能/UI）插件页面不得调用；
        // 3) OVERLAY 只给最低档；4) PAGE（WebView JS）不得自批审批、不得写
        //    provider API key。
        pluginManager.ensureLoaded()
        val plugin = pluginManager.plugins.value
            .firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
        // 自有数据目录的 fs 访问是低危面，不要求 FILE_ACCESS；其余 fs 路径
        // （工作区、容器、其它插件文件）必须逐项获授。
        val ownDataOnly = name.startsWith("fs.") && run {
            val paths = PluginHostPaths(fileAccess, homeResolver, workspaceRoot, pluginId)
            listOf("path", "from", "to").mapNotNull {
                (params[it] as? JsonPrimitive)?.contentOrNull
            }.let { it.isNotEmpty() && it.all(paths::isOwnDataPath) }
        }
        // mcp.status 是只读状态面：远程与 stdio 分开授权后，任一形态获授
        // 即可查看；纯 stdio 插件只声明 mcp_stdio，旧映射只认 mcp 时
        // 永远授不了、恒被拒。
        if (name == "mcp.status") {
            if (!plugin.hasCapability(PluginCapability.MCP) &&
                !plugin.hasCapability(PluginCapability.MCP_STDIO)
            ) {
                throw PluginHostException(
                    "CAPABILITY_NOT_GRANTED",
                    "capability not granted: ${PluginCapability.MCP.key} or " +
                        "${PluginCapability.MCP_STDIO.key} for $method"
                )
            }
        } else {
            requiredCapability(name)?.takeUnless { ownDataOnly }?.let { capability ->
                if (!plugin.hasCapability(capability)) {
                    throw PluginHostException(
                        "CAPABILITY_NOT_GRANTED",
                        "capability not granted: ${capability.key} for $method"
                    )
                }
            }
        }
        if (name in RUNTIME_METHODS &&
            PluginCapability.RUNTIME !in declaredCapabilities(plugin.content)
        ) {
            throw PluginHostException(
                "CAPABILITY_NOT_GRANTED",
                "runtime capability not declared for $method"
            )
        }
        if (origin == PluginHostApiOrigin.OVERLAY &&
            name !in setOf("app.isForeground", "permissions.request", "permissions.cancel")
        ) {
            throw PluginHostException("METHOD_UNKNOWN", "method is not available to overlay pages: $method")
        }
        if (origin == PluginHostApiOrigin.PAGE && name in PAGE_FORBIDDEN_METHODS) {
            throw PluginHostException(
                "METHOD_FORBIDDEN",
                "method is not available to plugin pages: $method"
            )
        }
        val paths = PluginHostPaths(fileAccess, homeResolver, workspaceRoot, pluginId)
        return when (name) {
            "fs.read" -> paths.read(PluginHostPaths.requireString(params, "path"))
            "fs.write" -> paths.write(
                PluginHostPaths.requireString(params, "path"),
                PluginHostPaths.requireString(params, "content")
            )
            "fs.list" -> paths.list(PluginHostPaths.requireString(params, "path"))
            "fs.delete" -> paths.delete(PluginHostPaths.requireString(params, "path"))
            "fs.stat" -> paths.stat(PluginHostPaths.requireString(params, "path"))
            "fs.mkdir" -> paths.mkdir(PluginHostPaths.requireString(params, "path"))
            "fs.rename" -> paths.rename(
                PluginHostPaths.requireString(params, "from"),
                PluginHostPaths.requireString(params, "to")
            )
            "fs.copy" -> paths.copy(
                PluginHostPaths.requireString(params, "from"),
                PluginHostPaths.requireString(params, "to"),
                (params["overwrite"] as? JsonPrimitive)?.booleanOrNull ?: false
            )
            "fs.append" -> paths.append(
                PluginHostPaths.requireString(params, "path"),
                PluginHostPaths.requireString(params, "content")
            )
            "fs.readBinary" -> paths.readBinary(PluginHostPaths.requireString(params, "path"))
            "fs.writeBinary" -> paths.writeBinary(
                PluginHostPaths.requireString(params, "path"),
                PluginHostPaths.requireString(params, "base64")
            )

            "app.isForeground" -> JsonPrimitive(overlayManager.isAppForeground())
            "app.info" -> systemService.appInfo(pluginId)
            "bash" -> bash(params, workspaceRoot)
            "shizuku.exec" -> shizukuRunner.exec(
                pluginId,
                PluginHostPaths.requireString(params, "command"),
                (params["timeout"] as? JsonPrimitive)?.longOrNull ?: DEFAULT_SHIZUKU_TIMEOUT_SECONDS
            ).toJson()
            "notify" -> processOnly(origin, name) { notifier.notify(pluginId, params) }
            "tip" -> tipManager.show(pluginId, params)

            "overlay.create" -> overlayCreate(pluginId, params)
            "overlay.update" -> overlayManager.update(
                pluginId,
                PluginHostPaths.requireString(params, "overlayId"),
                params
            )
            "overlay.close" -> overlayClose(pluginId, params, origin)
            "overlay.postMessage" -> overlayPostMessage(pluginId, params, origin)

            "terminal.run" -> terminalRun(pluginId, params)
            "terminal.poll" -> terminalPoll(pluginId, params)
            "terminal.stop" -> terminalStop(pluginId, params, close = false)
            "terminal.close" -> terminalStop(pluginId, params, close = true)
            "terminal.write" -> terminalWrite(pluginId, params)
            "terminal.list" -> terminalRunner.list(pluginId)

            "chat.listSessions" -> chatService.listSessions(pluginId, params)
            "chat.createSession" -> chatService.createSession(pluginId, params)
            "chat.listMessages" -> chatService.listMessages(pluginId, params)
            "chat.sendMessage" -> chatService.sendMessage(pluginId, params)
            "chat.setDraft" -> chatService.setDraft(pluginId, params)
            "chat.stop" -> chatService.stop(pluginId, params)
            "chat.openSession" -> chatService.openSession(pluginId, params)
            "chat.getSession" -> chatService.getSession(pluginId, params)
            "chat.renameSession" -> chatService.renameSession(pluginId, params)
            "chat.pinSession" -> chatService.pinSession(pluginId, params)
            "chat.deleteSession" -> chatService.deleteSession(pluginId, params)
            "chat.getRunState" -> chatService.getRunState(pluginId, params)
            "chat.waitForRun" -> chatService.waitForRun(pluginId, params)
            "chat.listApprovals" -> chatService.listApprovals(pluginId, params)
            "chat.resolveToolApproval" -> chatService.resolveToolApproval(pluginId, params)
            "chat.resolveQuestion" -> chatService.resolveQuestion(pluginId, params)
            "chat.resolvePlanApproval" -> chatService.resolvePlanApproval(pluginId, params)

            "model.listProviders" -> modelService.listProviders(pluginId)
            "model.listModels" -> modelService.listModels(pluginId, params)
            "model.create" -> modelService.create(pluginId, params)
            "model.close" -> modelService.close(pluginId, params)
            "model.start" -> modelService.start(pluginId, params, modelOrigin)
            "model.read" -> modelService.read(pluginId, params)
            "model.cancel" -> modelService.cancel(pluginId, params)

            "providers.register" -> providerService.register(pluginId, params)
            "providers.unregister" -> providerService.unregister(pluginId, params)
            "providers.setBaseUrl" -> providerService.setBaseUrl(pluginId, params)
            "providers.listModels" -> providerService.listModels(pluginId, params)
            "providers.addModel" -> providerService.addModel(pluginId, params)
            "providers.deleteModel" -> providerService.deleteModel(pluginId, params)
            "providers.setModelContext" -> providerService.setModelContext(pluginId, params)
            "providers.setApiKey" -> providerService.setApiKey(pluginId, params)

            "clipboard.read" -> systemService.clipboardRead(pluginId)
            "clipboard.write" -> systemService.clipboardWrite(
                pluginId,
                PluginHostPaths.requireString(params, "text")
            )
            "share.text" -> systemService.shareText(
                pluginId,
                PluginHostPaths.requireString(params, "text"),
                (params["title"] as? JsonPrimitive)?.contentOrNull
            )
            "ui.openUrl" -> systemService.openUrl(
                pluginId,
                PluginHostPaths.requireString(params, "url")
            )
            "log", "log.write" -> systemService.log(
                pluginId,
                PluginHostPaths.requireString(params, "level"),
                PluginHostPaths.requireString(params, "message"),
                (params["tag"] as? JsonPrimitive)?.contentOrNull
            )

            "secrets.get" -> secretStore.get(pluginId, PluginHostPaths.requireString(params, "key"))
            "secrets.set" -> secretStore.set(
                pluginId,
                PluginHostPaths.requireString(params, "key"),
                PluginHostPaths.requireString(params, "value")
            )
            "secrets.delete" -> secretStore.delete(pluginId, PluginHostPaths.requireString(params, "key"))
            "secrets.list" -> secretStore.list(pluginId)

            "tools.list" -> introspectionService.listTools(
                pluginId,
                includeSchema = (params["includeSchema"] as? JsonPrimitive)?.booleanOrNull ?: false
            )
            "permissions.request" -> permissionService.request(pluginId, params)
            "permissions.cancel" -> permissionService.cancel(pluginId, params)
            "tools.execute" -> toolService.execute(pluginId, params)
            "tools.pending" -> toolService.pending(pluginId, params)
            "tools.resolve" -> toolService.resolve(pluginId, params)
            "mcp.status" -> introspectionService.mcpStatus(pluginId)
            "http.request" -> httpService.request(pluginId, params)

            "ports.forward" -> processOnly(origin, name) { portService.forward(pluginId, params) }
            "ports.close" -> processOnly(origin, name) { portService.close(pluginId, params) }
            "ports.list" -> processOnly(origin, name) { portService.list(pluginId) }
            "workspaces.upsert" -> processOnly(origin, name) { workspaceHostService.upsert(pluginId, params) }
            "workspaces.remove" -> processOnly(origin, name) { workspaceHostService.remove(pluginId, params) }
            "workspaces.set" -> processOnly(origin, name) { workspaceHostService.set(pluginId, params) }
            "sessions.upsert" -> processOnly(origin, name) { externalSessionHostService.upsert(pluginId, params) }
            "sessions.remove" -> processOnly(origin, name) {
                externalSessionHostService.remove(pluginId, params).also {
                    externalSessionQuestionService.revokeMissingSessions()
                }
            }
            "sessions.replaceAll" -> processOnly(origin, name) {
                externalSessionHostService.replaceAll(pluginId, params).also {
                    externalSessionQuestionService.revokeMissingSessions()
                }
            }
            "sessions.setLoading" -> processOnly(origin, name) { externalSessionHostService.setLoading(pluginId, params) }
            "sessions.setError" -> processOnly(origin, name) { externalSessionHostService.setError(pluginId, params) }
            "sessions.setThinking" -> processOnly(origin, name) { externalSessionHostService.setThinking(pluginId, params) }
            "sessions.requestQuestion" -> processOnly(origin, name) {
                externalSessionQuestionService.requestQuestion(pluginId, params)
            }
            "sessions.cancelQuestion" -> processOnly(origin, name) {
                externalSessionQuestionService.cancelQuestion(pluginId, params)
            }
            "workflows.readAttachment" -> processOnly(origin, name) {
                workflowAttachmentRegistry.read(pluginId, params)
            }

            else -> throw PluginHostException("METHOD_UNKNOWN", "unknown host method: $method")
        }
    }

    private suspend fun bash(params: JsonObject, workspaceRoot: () -> String): JsonObject {
        val command = PluginHostPaths.requireString(params, "command")
        if (command.isBlank()) throw PluginHostException("PARAM_INVALID", "empty command")
        if (command.length > PluginHostPaths.MAX_COMMAND_CHARS) {
            throw PluginHostException("PARAM_INVALID", "command too long")
        }
        val timeoutSeconds = (params["timeout"] as? JsonPrimitive)?.longOrNull
            ?: PluginHostPaths.DEFAULT_BASH_TIMEOUT_SECONDS
        val timeoutMs = timeoutSeconds.coerceIn(1L, PluginHostPaths.MAX_BASH_TIMEOUT_SECONDS) * 1000L
        // 插件路径不走 AI 工具链的限幅：输出原样返回，只在硬上限处截断。
        val result = commandEngine.runCommandSyncUnbounded(command, workspaceRoot(), timeoutMs)
        return buildJsonObject {
            put("output", result.output)
            put("exitCode", result.exitCode)
            put("truncated", result.outputTruncated)
        }
    }

    private suspend fun overlayCreate(pluginId: String, params: JsonObject): JsonElement =
        overlayManager.create(pluginId, (params["surface"] as? JsonPrimitive)?.contentOrNull, params)

    private fun overlayClose(
        pluginId: String,
        params: JsonObject,
        origin: PluginHostApiOrigin
    ): JsonElement {
        val overlayId = (params["overlayId"] as? JsonPrimitive)?.contentOrNull
        val surfaceId = (params["surface"] as? JsonPrimitive)?.contentOrNull
        return when {
            !overlayId.isNullOrBlank() -> overlayManager.close(pluginId, overlayId)
            origin == PluginHostApiOrigin.PROCESS && !surfaceId.isNullOrBlank() ->
                overlayManager.closeBySurface(pluginId, surfaceId)
            else -> throw PluginHostException("PARAM_INVALID", "overlayId is required")
        }
    }

    private fun overlayPostMessage(
        pluginId: String,
        params: JsonObject,
        origin: PluginHostApiOrigin
    ): JsonElement {
        val overlayId = (params["overlayId"] as? JsonPrimitive)?.contentOrNull
        val surfaceId = (params["surface"] as? JsonPrimitive)?.contentOrNull
        val payload = params["payload"] ?: kotlinx.serialization.json.JsonNull
        return when {
            !overlayId.isNullOrBlank() -> overlayManager.postMessage(pluginId, overlayId, payload)
            origin == PluginHostApiOrigin.PROCESS && !surfaceId.isNullOrBlank() ->
                overlayManager.postMessageBySurface(pluginId, surfaceId, payload)
            else -> throw PluginHostException("PARAM_INVALID", "overlayId is required")
        }
    }

    private suspend fun terminalRun(pluginId: String, params: JsonObject): JsonObject {
        val command = PluginHostPaths.requireString(params, "command").trim()
        val title = (params["title"] as? JsonPrimitive)?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_TERMINAL_TITLE_CHARS)
        val tabId = terminalRunner.start(pluginId, command, title)
        return buildJsonObject {
            put("tabId", tabId)
            put("state", "running")
        }
    }

    private suspend fun terminalPoll(pluginId: String, params: JsonObject): JsonObject {
        val tabId = PluginHostPaths.requireString(params, "tabId")
        val offset = (params["offset"] as? JsonPrimitive)?.longOrNull ?: 0L
        val poll = terminalRunner.poll(pluginId, tabId, offset)
        return buildJsonObject {
            put("output", poll.output)
            put("offset", poll.offset)
            put("state", poll.state)
            poll.exitCode?.let { put("exitCode", it) }
            put("truncated", poll.truncated)
        }
    }

    private suspend fun terminalStop(pluginId: String, params: JsonObject, close: Boolean): JsonObject {
        val tabId = PluginHostPaths.requireString(params, "tabId")
        if (close) terminalRunner.close(pluginId, tabId) else terminalRunner.stop(pluginId, tabId)
        return buildJsonObject { put("ok", true) }
    }

    private suspend fun terminalWrite(pluginId: String, params: JsonObject): JsonObject {
        val tabId = PluginHostPaths.requireString(params, "tabId")
        val text = PluginHostPaths.requireString(params, "text")
        val appendNewline = (params["appendNewline"] as? JsonPrimitive)?.booleanOrNull ?: true
        val written = terminalRunner.write(pluginId, tabId, text, appendNewline)
        return buildJsonObject { put("ok", written) }
    }

    private suspend fun <T> processOnly(
        origin: PluginHostApiOrigin,
        method: String,
        block: suspend () -> T
    ): T {
        if (origin != PluginHostApiOrigin.PROCESS) {
            throw PluginHostException("METHOD_UNKNOWN", "method is not available to this host API: $method")
        }
        return block()
    }

    private fun PluginShizukuResult.toJson(): JsonObject = buildJsonObject {
        put("output", output)
        put("exitCode", exitCode)
        put("truncated", truncated)
    }

    // 方法到必需能力的中央映射。未列出的方法只剩低危面：自有 secrets、
    // app.info、log、tip、notify、share.text、ui.openUrl、permissions
    // 请求（仍弹用户确认）与 overlay（另有悬浮窗授权闸）。未知方法在
    // when 分发处默认拒绝，不存在启用即全开的默认面。
    private fun requiredCapability(name: String): PluginCapability? = when {
        // 代决审批属 review 能力：未获授 hook_transform 的插件进程也不能自批。
        name in setOf(
            "chat.resolveToolApproval", "chat.resolveQuestion",
            "chat.resolvePlanApproval", "tools.resolve"
        ) -> PluginCapability.HOOK_TRANSFORM
        name.startsWith("fs.") -> PluginCapability.FILE_ACCESS
        name.startsWith("chat.") -> PluginCapability.CHAT_ACCESS
        name.startsWith("clipboard.") -> PluginCapability.CLIPBOARD
        name.startsWith("tools.") -> PluginCapability.TOOL_EXECUTION
        name == "http.request" -> PluginCapability.NETWORK
        name.startsWith("providers.") -> PluginCapability.PROVIDER_MANAGEMENT
        name.startsWith("ports.") -> PluginCapability.PORT_FORWARDING
        name.startsWith("workspaces.") -> PluginCapability.EXECUTION_BACKEND
        name in RUNTIME_METHODS -> PluginCapability.RUNTIME
        name.startsWith("model.") -> PluginCapability.MODEL_ACCESS
        name.startsWith("sessions.") -> PluginCapability.EXTERNAL_SESSION
        name.startsWith("workflows.") -> PluginCapability.WORKFLOW
        // mcp.status 在分发处按 MCP / MCP_STDIO 任一获授单独判定。
        else -> null
    }

    private companion object {
        /** 要求清单声明运行时能力的方法（命令执行面）。 */
        val RUNTIME_METHODS = setOf(
            "bash", "shizuku.exec",
            "terminal.run", "terminal.poll", "terminal.stop",
            "terminal.close", "terminal.write", "terminal.list"
        )
        /** 页面 JS 不可调用的最高危方法：自批工具/计划/问题审批、代决工具审批、写 provider key。 */
        val PAGE_FORBIDDEN_METHODS = setOf(
            "chat.resolveToolApproval",
            "chat.resolveQuestion",
            "chat.resolvePlanApproval",
            "tools.resolve",
            "providers.setApiKey"
        )
        const val MAX_TERMINAL_TITLE_CHARS = 120
        const val DEFAULT_SHIZUKU_TIMEOUT_SECONDS = 120L
    }
}
