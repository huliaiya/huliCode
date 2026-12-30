package com.hulicode.feature.agent.domain.tool

import com.hulicode.feature.agent.domain.model.AgentImage
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

@Serializable
sealed class ToolResult {
    @Serializable
    @SerialName("success")
    data class Success(
        val data: JsonElement,
        val images: List<AgentImage> = emptyList()
    ) : ToolResult()

    @Serializable
    @SerialName("error")
    data class Error(val message: String, val code: String = "UNKNOWN") : ToolResult()

    @Serializable
    @SerialName("partial")
    data class Partial(val data: JsonElement, val message: String) : ToolResult()
}

private val ToolResultTransportJson = Json {
    classDiscriminator = "status"
    encodeDefaults = true
}

fun ToolResult.toTransportString(): String {
    return ToolResultTransportJson.encodeToString(this)
}

data class ToolParameter(
    val name: String,
    val type: ParameterType,
    val description: String,
    val required: Boolean = true,
    val enum: List<String>? = null,
    /**
     * 当 [type] 为 [ParameterType.ARRAY] 时，描述数组元素的 JSON Schema（原样并入
     * function-calling 的 items 字段）。例如元素是对象时传
     * `{"type":"object","properties":{...},"required":[...]}`。为空则兜底为字符串数组 schema
     * 以满足 Gemini / OpenAPI 对 array 必须有 items 字段的要求。
     */
    val itemsSchema: Map<String, Any>? = null
)

enum class ParameterType {
    STRING, INTEGER, BOOLEAN, ARRAY, OBJECT
}

enum class ToolPermissionPolicy {
    AUTO_APPROVE, ASK
}

/**
 * appControl 只读 action 的单一事实源：工具的能力判定、审批展示与权限引擎的
 * AUTO 白名单共用同一份清单，新增只读 action 只改这里，避免各处清单漂移
 * （漏登记会让只读查询在 AUTO 下也被当敏感写逐次确认）。
 */
object AppControlActions {
    /** 纯本地只读：能力只有 READ_AGENT_CONFIG，引擎直接放行。 */
    val LOCAL_READ = setOf(
        "list_settings", "get_setting", "get_session_reasoning",
        "list_plugins", "list_providers", "list_skills", "list_tools",
        "list_subagents", "list_permission_rules", "list_container_profiles", "list_models",
        "list_theme_packs", "list_prompts", "list_group_agents",
        "get_session_repo", "list_sessions",
        "list_im_bridges", "list_remote_connections", "list_backup_targets",
        "list_memories", "list_group_chats", "get_storage_usage",
        "get_token_usage", "list_logs"
    )

    /** 联网只读（插件商店索引）：AUTO 下放行，非 AUTO 仍按网络读确认。 */
    val NETWORK_READ = setOf("search_plugins", "fetch_model_config")

    val READ_ONLY: Set<String> = LOCAL_READ + NETWORK_READ

    /**
     * 普通写 action：只改会话级/可逆状态，AUTO（及禁用安全拦截的 BUILD）
     * 直接放行，不再与凭据/端点类敏感写一刀切逐次确认。
     */
    val ORDINARY_WRITE = setOf(
        "set_session_reasoning", "rename_session", "set_session_pinned",
        "set_session_mode", "set_session_goal"
    )

    /** 仅「开启」方向敏感（启用插件/工具/技能/子代理/提供商）；关闭直接放行。 */
    val ENABLE_ONLY_SENSITIVE = setOf(
        "set_provider_enabled", "set_plugin_enabled", "set_skill_enabled",
        "set_tool_enabled", "set_subagent_enabled"
    )

    /**
     * 敏感写 action：凭据/端点/插件代码/实体删除等持久化提权或不可逆面，
     * AUTO 下仍逐次强确认。未登记的新 action 按敏感处理（fail-closed），
     * 新增 action 时须在此或 [ORDINARY_WRITE] 明确归类。
     */
    val SENSITIVE_WRITE = setOf(
        "create_provider", "delete_provider", "add_model", "update_model",
        "delete_model", "install_plugin", "uninstall_plugin",
        "save_prompt", "delete_prompt", "save_group_agent", "delete_group_agent",
        "set_session_repo", "delete_session", "set_session_model",
        "save_im_bridge", "delete_im_bridge", "set_im_bridge_enabled",
        "save_remote_connection", "delete_remote_connection",
        "test_remote_connection", "save_container_profile",
        "delete_container_profile", "save_backup_target", "delete_backup_target",
        "save_memory", "delete_memory", "save_skill_definition",
        "delete_skill_definition", "save_subagent_definition",
        "delete_subagent_definition", "save_group_chat", "delete_group_chat",
        "clear_storage_cache", "clear_logs"
    )

    /** 敏感设置键前缀（小写）：改动即持久化提权/流量改道，审批须展示新旧值。 */
    val SENSITIVE_SETTING_PREFIXES = listOf(
        "proxy.", "push.", "safety.", "container.", "backup.", "plugins.",
        // 超级岛/小狐狸非开关项（大小/透明度/位置/贴边等）也要新旧值对照。
        "floatingwindow.", "superisland.",
        // 执行后端切换决定命令/文件去向；FTP 决定局域网暴露面；
        // 浏览器 UA 是身份伪装面；主题包是插件提供的外观内容。
        "execution.", "ftp.", "browser.", "themepack."
    )

    val SENSITIVE_SETTING_KEYS = setOf(
        "general.defaultsessionmode",
        "general.startupsessionmode",
        "general.deleteexternalworkspacesessions",
        "network.githubmirror",
        "update.channel",
        "prompts.disablebuiltin",
        "sync.ignoredpatterns",
        "appearance.backgroundimage",
        "appearance.customfontname",
        "terminal.fontpath",
        "models.defaultproviderid",
        "models.visionproviderid",
        "models.compactionproviderid",
        "models.titleproviderid",
        "models.imagegenproviderid",
        "reasoning.judgeproviderid",
        // 开启悬浮窗/超级岛涉及系统级展示与权限面；群聊默认模型决定请求去向。
        "floatingwindow.enabled",
        "superisland.enabled",
        "general.superislandenabled",
        "groupchat.defaultselection",
        "editor.shortcutbarconfig",
        "network.githubmirrormode",
        // 实时通知与超级岛是两个开关，改动都要新旧值+权限区分。
        "notifications.live",
        "general.goalmaxturns",
        "general.goalmaxtokens",
        "appearance.personalbackgroundhidden"
    )

    fun isSensitiveSettingKey(keyLowercase: String): Boolean =
        keyLowercase in SENSITIVE_SETTING_KEYS ||
            SENSITIVE_SETTING_PREFIXES.any { keyLowercase.startsWith(it) } ||
            (keyLowercase.startsWith("models.subagent.") && keyLowercase.endsWith(".providerid"))

    /**
     * 方向敏感：关审批通知、开 goalProMode 只在危险方向强确认，
     * 反方向（恢复通知/关 Pro）不打扰。
     */
    fun isSensitiveSettingChange(keyLowercase: String, newRaw: String): Boolean {
        val newBool = when (newRaw.trim().lowercase()) {
            "true", "1", "yes", "on", "开启", "是" -> true
            "false", "0", "no", "off", "关闭", "否" -> false
            else -> null
        }
        return when (keyLowercase) {
            "notifications.approval", "push.notifyonapproval" -> newBool == false
            // 关禁止截屏录屏是降保护方向，AI 工具改动须 App 内强确认；
            // 重新开启保护不打扰。
            "screencapture.blocked" -> newBool == false
            "general.goalpromode" -> newBool == true
            else -> isSensitiveSettingKey(keyLowercase)
        }
    }

    /** update_provider 中决定请求去向/凭据面的字段；只改其余字段不算敏感写。 */
    val SENSITIVE_PROVIDER_FIELDS = setOf(
        "baseUrl", "apiKey", "proxyEnabled", "proxyType", "proxyHost", "proxyPort",
        "proxyUsername", "proxyPassword", "customHeaders", "dashboardScriptPath",
        "scriptParams", "type",
        // 启用/换模型/改请求形态同样决定请求去向与计费面。
        "isEnabled", "defaultModel", "selectedModel", "models",
        "multiKeyEnabled", "useFullUrl", "useResponseApi", "useResponseWebSocket",
        // 多 Key 决定凭据面（只报数量），厂商档案决定思考方言注入。
        "apiKeys", "vendorProfileId"
    )

    /**
     * 本次 appControl 调用是否属敏感写（AUTO 下仍逐次确认）。
     * 只读（fetch_model_config 带密钥联网除外）、普通写、关闭方向与
     * 非敏感设置键返回 false；未知 action 返回 true（fail-closed）。
     * 判定口径与 AppControlTool 的强确认详情（sensitiveChangeDetail）一致：
     * 详情非空的调用这里必须为 true，否则 AUTO 会静默放行强确认面。
     */
    fun isSensitiveWrite(args: Map<String, JsonElement>): Boolean {
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull
            ?.trim()?.lowercase() ?: return true
        return when {
            action == "fetch_model_config" -> true
            action in READ_ONLY || action in ORDINARY_WRITE -> false
            action in ENABLE_ONLY_SENSITIVE -> boolArg(args, "enabled") != false
            action == "set_setting" -> {
                val key = (args["key"] as? JsonPrimitive)?.contentOrNull
                    ?.trim()?.lowercase() ?: return true
                val newRaw = (args["value"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                isSensitiveSettingChange(key, newRaw)
            }
            action == "update_provider" -> {
                val obj = configObject(args) ?: return true
                obj.keys.any { it in SENSITIVE_PROVIDER_FIELDS }
            }
            else -> true
        }
    }

    private fun boolArg(args: Map<String, JsonElement>, key: String): Boolean? {
        val primitive = args[key] as? JsonPrimitive ?: return null
        return primitive.booleanOrNull ?: when (primitive.contentOrNull?.trim()?.lowercase()) {
            "true", "1", "yes", "on", "开启", "是" -> true
            "false", "0", "no", "off", "关闭", "否" -> false
            else -> null
        }
    }

    /** config 既接受 JSON 字符串，也接受模型直接传的 JSON 对象（与工具侧一致）。 */
    private fun configObject(args: Map<String, JsonElement>): JsonObject? =
        when (val raw = args["config"]) {
            is JsonObject -> raw
            is JsonPrimitive -> raw.contentOrNull?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            else -> null
        }
}

enum class ToolCapability {
    READ_WORKSPACE,
    WRITE_WORKSPACE,
    EXECUTE_COMMANDS,
    CONTROL_DEVICE,
    NETWORK_READ,
    NETWORK_WRITE,
    READ_AGENT_CONFIG,
    MODIFY_AGENT_CONFIG,
    MODIFY_CONTAINER_ENV,
    USER_INTERACTION,
    MODIFY_SESSION_STATE,
    MODIFY_TODO_STATE,
    EXTERNAL_TOOL
}

data class PendingToolPermission(
    val id: String,
    val toolName: String,
    val title: String = "",
    val summary: String = "",
    val details: String = "",
    val argsPreview: String,
    /**
     * 「始终允许」会记忆的模式列表（shell 命令为命令前缀：子命令分发器记 `git pull` 这类带子命令的
     * 前缀，普通程序记 `cat`/`ls`；非 shell 工具为 `*`）。
     * 为空表示该调用不可记忆（命令不可静态判定），UI 应禁用「始终允许」、只留单次放行。
     * 由 [com.hulicode.feature.agent.domain.permission.ToolPermissionPolicyEngine] 评估后填入。
     */
    val rememberablePatterns: List<String> = emptyList(),
    val rememberDisabledReason: String? = null,
    /** 发起该授权请求的会话 id。多会话并行时用于在 UI 上区分弹窗归属、点亮侧边栏等待授权指示。 */
    val sessionId: String = "",
    /**
     * 发起方：[ORIGIN_CHAT] 为聊天页 Agent 循环，[ORIGIN_PLUGIN] 为插件工具调用。
     * 插件发起的请求不进入聊天页弹窗队列，只通过插件侧的 pending/resolve 处理。
     */
    val origin: String = ORIGIN_CHAT,
    val pluginId: String? = null,
    val pluginName: String? = null,
    /**
     * 强确认：不可记忆、不可代批。本地审批通知带详情，解锁时可直接
     * 允许/拒绝；消息桥接 /allow、插件代批一律不得放行（拒绝不受限）。
     */
    val requiresInAppConfirmation: Boolean = false,
    /**
     * 本地化文案资源：工具无 Context 时只填 res + 参数，由
     * [ToolPermissionManager.awaitApproval] 入口统一解析成 title/summary/details，
     * 避免各工具硬编码中文 UI 文案。res 非空时覆盖对应文本字段。
     */
    val titleRes: Int? = null,
    val titleArgs: List<String> = emptyList(),
    val summaryRes: Int? = null,
    val summaryArgs: List<String> = emptyList(),
    val detailsRes: Int? = null,
    val detailsArgs: List<String> = emptyList()
) {
    companion object {
        const val ORIGIN_CHAT = "chat"
        const val ORIGIN_PLUGIN = "plugin"
        const val ORIGIN_PLUGIN_PERMISSION = "plugin_permission"
    }
}

abstract class AgentTool {
    abstract val name: String
    abstract val description: String
    abstract val parameters: Map<String, ToolParameter>
    /**
     * 默认 ASK（fail-closed）：新工具/外部工具忘记声明策略时走权限引擎
     * 逐次确认（可记忆），而不是默认自动批准。确属安全只读的工具
     * （readFile/list/search/viewImage/sendFile/loadSkill 等）须显式
     * 声明 AUTO_APPROVE；webfetch/websearch 等联网读不再默认放行，
     * BUILD 下确认一次可记忆，AUTO 模式仍由引擎直接放行。
     */
    open val permissionPolicy: ToolPermissionPolicy = ToolPermissionPolicy.ASK
    open val capabilities: Set<ToolCapability> = emptySet()

    open fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return capabilities
    }

    abstract suspend fun execute(args: Map<String, JsonElement>): ToolResult

    open suspend fun executeWithContext(args: Map<String, JsonElement>, context: com.hulicode.feature.agent.domain.model.AgentContext): ToolResult {
        return execute(args)
    }
    /** 异步版审批请求构建：需要读取当前配置展示新旧值的工具覆写此方法。 */
    open suspend fun buildPermissionRequestAsync(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission = buildPermissionRequest(callId, args, argsPreview)

    open fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = com.hulicode.R.string.tool_confirm_execute_title,
            summaryRes = com.hulicode.R.string.tool_confirm_execute_summary,
            summaryArgs = listOf(name),
            details = argsPreview,
            argsPreview = argsPreview
        )
    }

    /**
     * 生成符合 JSON Schema 的参数描述，用于真正传给大模型的 function-calling 接口
     * （OpenAI 的 function.parameters / Anthropic 的 input_schema）。
     *
     * 设为 open：MCP 等外部工具携带的是任意原始 inputSchema，无法用受限的 [ParameterType]
     * 枚举表达，需要覆写本方法直接透传服务端 schema。
     */
    open fun toJsonSchema(): Map<String, Any> {
        val properties = LinkedHashMap<String, Any>()
        val required = mutableListOf<String>()
        parameters.forEach { (key, param) ->
            val prop = LinkedHashMap<String, Any>()
            prop["type"] = param.type.name.lowercase()
            prop["description"] = param.description
            param.enum?.let { prop["enum"] = it }
            if (param.type == ParameterType.ARRAY) {
                prop["items"] = param.itemsSchema ?: mapOf("type" to "string")
            }
            properties[key] = prop
            if (param.required) required.add(key)
        }
        return mapOf(
            "type" to "object",
            "properties" to properties,
            "required" to required
        )
    }
}

@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: Map<String, JsonElement>
)

/**
 * 可流式执行的工具：在最终结果产生之前，逐步 emit 过程输出（如命令的逐行 stdout），
 * 让 UI 能实时显示「执行过程」而非只有最终结果。
 *
 * 实现类应同时实现 [AgentTool.execute] 作为非流式兜底；工作流优先走 [executeStream]。
 */
interface StreamingAgentTool {
    fun executeStream(args: Map<String, JsonElement>, context: com.hulicode.feature.agent.domain.model.AgentContext): Flow<ToolStreamEvent>
}

/** 流式工具执行过程中产生的事件。 */
sealed class ToolStreamEvent {
    /** 一段新的过程输出（通常是一行）。 */
    data class Progress(val chunk: String) : ToolStreamEvent()
    /** 执行结束，附最终聚合结果（喂回模型用）。 */
    data class Completed(val result: ToolResult) : ToolStreamEvent()
}
