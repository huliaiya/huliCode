package com.hulicode.feature.settings.runtime

import android.content.Context
import android.net.Uri
import com.hulicode.core.util.LogLevel
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.agent.data.repository.CompactionModelSettingsRepository
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ImageGenModelSettingsRepository
import com.hulicode.feature.agent.data.repository.SubagentTierSettingsRepository
import com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository
import com.hulicode.feature.agent.data.repository.VisionModelSettingsRepository
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.KeyRotationStrategy
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.prompt.PromptFragmentCatalog
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.core.net.ProxyType
import com.hulicode.feature.execution.data.ContainerSettingsRepository
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.subagent.SubagentModelTier
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.agent.domain.permission.PermissionDecision
import com.hulicode.feature.agent.domain.permission.PermissionRule
import com.hulicode.feature.agent.domain.permission.PermissionRulesRepository
import com.hulicode.feature.agent.domain.permission.PermissionScope
import com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
import com.hulicode.feature.agent.domain.permission.isUserToggleableTool
import com.hulicode.feature.agent.domain.skill.SkillRepository
import com.hulicode.feature.agent.domain.skill.SkillScope
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.plugin.data.index.PluginIndexClient
import com.hulicode.feature.plugin.data.index.PluginIndexPlugin
import com.hulicode.feature.plugin.data.index.PluginIndexSource
import com.hulicode.feature.plugin.data.index.PluginIndexSourceRepository
import com.hulicode.feature.plugin.domain.PluginError
import com.hulicode.feature.plugin.domain.PluginInstallOrigin
import com.hulicode.feature.plugin.domain.PluginInstallResult
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.domain.PluginPreviewResult
import com.hulicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.hulicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.hulicode.feature.settings.data.repository.GeneralSettingsRepository
import com.hulicode.feature.settings.data.repository.GitHubMirrorSettingsRepository
import com.hulicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.hulicode.feature.settings.data.repository.LanguageSettingsRepository
import com.hulicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.LogSettingsRepository
import com.hulicode.feature.settings.data.repository.ProxySettingsRepository
import com.hulicode.feature.settings.data.repository.ReasoningLoopSettingsRepository
import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import com.hulicode.feature.settings.data.repository.PushEmailSecurity
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.PushWebhookType
import com.hulicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.hulicode.feature.settings.data.repository.SyncSettingsRepository
import com.hulicode.feature.settings.data.repository.FontSettingsRepository
import com.hulicode.feature.settings.data.repository.ThemeSettingsRepository
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.settings.data.repository.ToolSafetySettingsRepository
import com.hulicode.feature.settings.data.repository.UpdateChannel
import com.hulicode.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.settings.domain.model.DefaultSessionMode
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import com.hulicode.feature.terminal.data.repository.TerminalSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 软件控制工具：让 AI 读取/修改 HuliCode 的偏好设置、模型选择、主题外观、网络、通知、
 * 更新、安全与同步设置，以及查询/安装/启停/卸载插件。
 *
 * 密码类设置只写不读；插件安装走与设置页相同的 PluginManager 校验与安装事务。
 */
class AppControlTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val generalSettings: GeneralSettingsRepository,
    private val themeSettings: ThemeSettingsRepository,
    private val fontSettings: FontSettingsRepository,
    private val backgroundSettings: BackgroundSettingsRepository,
    private val terminalSettings: TerminalSettingsRepository,
    private val keepaliveSettings: KeepaliveSettingsRepository,
    private val screenOnSettings: ScreenOnSettingsRepository,
    private val agentSoundSettings: AgentSoundSettingsRepository,
    private val liveNotificationSettings: LiveNotificationSettingsRepository,
    private val approvalNotificationSettings: ApprovalNotificationSettingsRepository,
    private val languageSettings: LanguageSettingsRepository,
    private val logSettings: LogSettingsRepository,
    private val githubMirrorSettings: GitHubMirrorSettingsRepository,
    private val updateCheckSettings: UpdateCheckSettingsRepository,
    private val proxySettings: ProxySettingsRepository,
    private val toolSafetySettings: ToolSafetySettingsRepository,
    private val reasoningLoopSettings: ReasoningLoopSettingsRepository,
    private val pushNotificationSettings: PushNotificationSettingsRepository,
    private val syncSettings: SyncSettingsRepository,
    private val defaultModelSettings: DefaultModelSettingsRepository,
    private val visionModelSettings: VisionModelSettingsRepository,
    private val compactionModelSettings: CompactionModelSettingsRepository,
    private val titleModelSettings: TitleModelSettingsRepository,
    private val imageGenModelSettings: ImageGenModelSettingsRepository,
    private val subagentTierSettings: SubagentTierSettingsRepository,
    private val providerRepository: AIProviderRepository,
    private val pluginManager: PluginManager,
    private val pluginIndexSourceRepository: PluginIndexSourceRepository,
    private val pluginIndexClient: PluginIndexClient,
    private val fileAccess: FileAccessProvider,
    private val httpClient: OkHttpClient,
    private val sessionUseCase: SessionUseCase,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val promptFragmentCatalog: PromptFragmentCatalog,
    private val containerSettings: ContainerSettingsRepository,
    private val skillRepository: dagger.Lazy<SkillRepository>,
    private val permissionRulesRepository: dagger.Lazy<PermissionRulesRepository>,
    private val toolRegistry: dagger.Lazy<ToolRegistry>
) : AgentTool() {

    override val name = "appControl"
    override val description =
        "控制 HuliCode 软件内的全部设置、当前会话深度思考配置与插件。可列出/读取/修改应用偏好设置（主题外观、终端、语言、日志、网络代理、更新、通知、后台保活、模型默认选择、提供商配置、容器配置、安全与同步等），调整当前聊天会话的思考强度，也可搜索/安装/启停/卸载插件。安装插件支持本地 zip 路径、HTTP(S) URL 或插件商店 ID。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.MODIFY_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        // 与 execute 一致地规范化 action（trim+小写）：否则 " Set_Setting " 的能力判定
        // 与审批展示会和实际执行不一致。
        return when (args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
            "list_settings", "get_setting", "get_session_reasoning", "list_plugins", "list_providers", "search_plugins", "list_skills", "list_tools" ->
                setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.NETWORK_READ)
            "install_plugin" -> setOf(ToolCapability.MODIFY_AGENT_CONFIG, ToolCapability.NETWORK_WRITE, ToolCapability.NETWORK_READ)
            else -> setOf(ToolCapability.MODIFY_AGENT_CONFIG)
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作：list_settings=列出全部设置；get_setting=读取一项；set_setting=修改一项；get_session_reasoning=读取当前会话思考强度；set_session_reasoning=调整当前会话思考强度；update_provider=修改提供商配置（不含 API Key）；list_plugins=列出已安装插件；search_plugins=搜索插件商店；install_plugin=安装插件；set_plugin_enabled=启停插件；uninstall_plugin=卸载插件；list_providers=列出模型提供商；set_provider_enabled=启停提供商",
            enum = listOf(
                "list_settings", "get_setting", "set_setting",
                "get_session_reasoning", "set_session_reasoning", "update_provider",
                "list_plugins", "search_plugins", "install_plugin",
                "set_plugin_enabled", "uninstall_plugin",
                "list_providers", "set_provider_enabled",
                "list_skills", "set_skill_enabled",
                "list_tools", "set_tool_enabled"
            )
        ),
        "key" to ToolParameter(
            name = "key",
            type = ParameterType.STRING,
            description = "设置键名（get_setting / set_setting 用），例如 general.maxNetworkRetries、theme.mode、models.defaultProviderId",
            required = false
        ),
        "value" to ToolParameter(
            name = "value",
            type = ParameterType.STRING,
            description = "设置值（set_setting 用）；布尔值写 true/false，枚举写名称",
            required = false
        ),
        "plugin_id" to ToolParameter(
            name = "plugin_id",
            type = ParameterType.STRING,
            description = "插件 ID（商店安装或启停/卸载时使用）",
            required = false
        ),
        "plugin_path" to ToolParameter(
            name = "plugin_path",
            type = ParameterType.STRING,
            description = "本地插件 zip 路径（容器路径，如 ~/workspace/xxx.zip）；与 plugin_id/plugin_url 三选一",
            required = false
        ),
        "plugin_url" to ToolParameter(
            name = "plugin_url",
            type = ParameterType.STRING,
            description = "插件 zip 的 HTTP(S) 下载地址；与 plugin_id/plugin_path 三选一",
            required = false
        ),
        "query" to ToolParameter(
            name = "query",
            type = ParameterType.STRING,
            description = "搜索插件商店的关键词（可留空列出全部）",
            required = false
        ),
        "enabled" to ToolParameter(
            name = "enabled",
            type = ParameterType.BOOLEAN,
            description = "启用/停用（set_plugin_enabled / set_provider_enabled / set_skill_enabled / set_tool_enabled）或安装后是否启用（install_plugin，默认 true）",
            required = false
        ),
        "skill_name" to ToolParameter(
            name = "skill_name",
            type = ParameterType.STRING,
            description = "技能名（list_skills 返回；set_skill_enabled 时必填）",
            required = false
        ),
        "skill_scope" to ToolParameter(
            name = "skill_scope",
            type = ParameterType.STRING,
            description = "作用域（set_skill_enabled / set_tool_enabled 用）：global=全局，project=当前工作区",
            enum = listOf("global", "project"),
            required = false
        ),
        "tool_name" to ToolParameter(
            name = "tool_name",
            type = ParameterType.STRING,
            description = "工具名（list_tools 返回；set_tool_enabled 时必填）",
            required = false
        ),
        "force" to ToolParameter(
            name = "force",
            type = ParameterType.BOOLEAN,
            description = "search_plugins 是否强制刷新索引，默认 false",
            required = false
        ),
        "provider_id" to ToolParameter(
            name = "provider_id",
            type = ParameterType.STRING,
            description = "模型提供商 ID（set_provider_enabled / update_provider 用）",
            required = false
        ),
        "config" to ToolParameter(
            name = "config",
            type = ParameterType.STRING,
            description = "提供商配置 JSON 对象（update_provider 用，如 {\"baseUrl\":\"...\",\"useFullUrl\":true}；apiKey 可传新 Key，不回显",
            required = false
        ),
        "session_id" to ToolParameter(
            name = "session_id",
            type = ParameterType.STRING,
            description = "会话 ID（get_session_reasoning / set_session_reasoning 用；省略时作用于当前聊天会话）",
            required = false
        ),
        "effort" to ToolParameter(
            name = "effort",
            type = ParameterType.STRING,
            description = "思考强度（set_session_reasoning 用）：none/minimal/low/medium/high/xhigh/max；none 为关闭深度思考",
            required = false
        )
    )

    override suspend fun buildPermissionRequestAsync(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val base = buildPermissionRequest(callId, args, argsPreview)
        val extra = runCatching { sensitiveChangeDetail(args) }.getOrNull() ?: return base
        return base.copy(
            title = "⚠ 敏感变更确认",
            summary = base.summary,
            details = base.details + "\n\n" + extra
        )
    }

    /**
     * 敏感变更的新旧值对照（审批弹窗必须看得见改什么）：代理/推送端点、默认模式、
     * 提供商端点与密钥、插件安装等持久化提权面。密钥类只显示掩码与是否已设置。
     */
    private suspend fun sensitiveChangeDetail(args: Map<String, JsonElement>): String? {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        return when (action) {
            "set_setting" -> {
                val key = args.stringArg("key")?.lowercase() ?: return null
                if (!isSensitiveSettingKey(key)) return null
                val old = settingsSnapshot()[key]?.let { displaySettingValue(key, it) } ?: "（未设置）"
                val newRaw = (args["value"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val new = if (isSecretSettingKey(key) || key.startsWith("push.")) {
                    if (newRaw.isBlank()) "（清空）" else "••••（新密钥）"
                } else {
                    displaySafeValue(newRaw)
                }
                "⚠ 敏感设置变更\n键：$key\n当前值：$old\n新值：$new\n确认后立即持久化生效。"
            }
            "update_provider" -> {
                val id = args.stringArg("provider_id") ?: return null
                val obj = runCatching { Json.parseToJsonElement(args.stringArg("config").orEmpty()).jsonObject }
                    .getOrNull() ?: return null
                val sensitiveFields = obj.keys.filter { it in SENSITIVE_PROVIDER_FIELDS }
                if (sensitiveFields.isEmpty()) return null
                val provider = providerRepository.getProviderById(id)
                val lines = sensitiveFields.map { field ->
                    val newRaw = obj[field]?.jsonPrimitive?.contentOrNull ?: obj[field].toString()
                    val new = when {
                        field in SECRET_PROVIDER_FIELDS ->
                            if (newRaw.isBlank()) "（清空）" else "••••（新密钥）"
                        // customHeaders/scriptParams 的值常含 Authorization/令牌，只报键名。
                        field == "customHeaders" || field == "scriptParams" -> {
                            val keys = runCatching {
                                Json.parseToJsonElement(newRaw).jsonObject.keys
                            }.getOrNull().orEmpty()
                            if (keys.isEmpty()) "••••（已隐藏）" else "字段 [${keys.joinToString(", ")}]（值已隐藏）"
                        }
                        else -> displaySafeValue(newRaw)
                    }
                    val old = when (field) {
                        "baseUrl" -> displaySafeValue(provider?.baseUrl.orEmpty())
                        "apiKey" -> if (provider?.hasUsableApiKey == true) "••••（已设置）" else "（未设置）"
                        "proxyHost" -> displaySafeValue(provider?.proxyHost.orEmpty())
                        "proxyPort" -> provider?.proxyPort?.toString().orEmpty()
                        "proxyUsername" -> provider?.proxyUsername.orEmpty()
                        "proxyPassword" -> if (provider?.proxyPassword.isNullOrBlank()) "（未设置）" else "••••（已设置）"
                        "dashboardScriptPath" -> provider?.dashboardScriptPath.orEmpty()
                        "customHeaders" -> provider?.customHeaders?.keys?.joinToString(", ").orEmpty()
                        else -> ""
                    }
                    "$field：$old → $new"
                }
                "⚠ 提供商敏感配置变更（${provider?.name ?: id}）\n" + lines.joinToString("\n") +
                    "\n改端点/密钥会让后续请求（含对话内容）发往新地址。"
            }
            "install_plugin" -> {
                // 来源优先级与 installPlugin 执行一致：path > url > id，
                // 展示不能报商店 ID、实际却装本地/URL 包。
                val source = args.stringArg("plugin_path") ?: args.stringArg("plugin_url")
                    ?: args.stringArg("plugin_id") ?: return null
                "⚠ 安装插件等于授予其代码执行能力\n来源：$source\n安装后启用：${args.boolArg("enabled") ?: true}"
            }
            "uninstall_plugin" -> "⚠ 卸载插件 ${args.stringArg("plugin_id").orEmpty()}（含其数据）"
            "set_plugin_enabled" ->
                if (args.boolArg("enabled") == true) {
                    "⚠ 启用插件 ${args.stringArg("plugin_id").orEmpty()} 后其代码将运行"
                } else {
                    null
                }
            "set_tool_enabled" ->
                if (args.boolArg("enabled") == true) {
                    "⚠ 重新开启工具 ${args.stringArg("tool_name").orEmpty()}（作用域 ${args.stringArg("skill_scope") ?: "global"}）"
                } else {
                    null
                }
            else -> null
        }
    }

    /**
     * 审批回显安全值：审批摘要会外发到桥接对端，URL 的 userinfo/查询串、
     * 内嵌 token 等不得原样出现。URL 只保留 scheme://host/path。
     */
    private fun displaySafeValue(raw: String, maxChars: Int = 200): String {
        val trimmed = raw.trim()
        val urlSafe = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            runCatching {
                val uri = java.net.URI(trimmed)
                buildString {
                    append(uri.scheme).append("://").append(uri.host.orEmpty())
                    if (uri.port > 0) append(":").append(uri.port)
                    append(uri.path.orEmpty())
                    if (!uri.query.isNullOrBlank()) append("?…")
                }
            }.getOrDefault(SensitiveToolArguments.redactInlineSecrets(trimmed))
        } else {
            SensitiveToolArguments.redactInlineSecrets(trimmed)
        }
        return urlSafe.take(maxChars)
    }

    private fun displaySettingValue(key: String, value: JsonElement): String {
        val raw = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
        return if (isSecretSettingKey(key) || key.startsWith("push.")) {
            if (raw.isBlank() || raw == "******") "••••（已设置）" else "••••"
        } else {
            displaySafeValue(raw)
        }
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        // 与 execute 一致规范化：大小写/空白变体不能让写操作在审批里显示成只读查询。
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: "unknown"
        val detail = when (action) {
            "set_setting" -> {
                val key = args["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val value = (args["value"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val shown = if (isSecretSettingKey(key.lowercase()) || key.lowercase().startsWith("push.")) "••••" else displaySafeValue(value, 120)
                "修改设置 $key = $shown"
            }
            "set_session_reasoning" -> {
                val sid = args.stringArg("session_id") ?: sessionUseCase.currentSessionId
                "调整会话思考强度 ${args["effort"]?.jsonPrimitive?.contentOrNull.orEmpty()}" + if (sid != null) "（会话 $sid）" else ""
            }
            "update_provider" -> {
                val changed = runCatching {
                    Json.parseToJsonElement(args.stringArg("config").orEmpty()).jsonObject.keys
                }.getOrNull().orEmpty()
                "修改提供商配置 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}" +
                    (if (changed.isEmpty()) "" else "（字段：${changed.joinToString(", ")}）")
            }
            "install_plugin" -> "安装插件 ${args.stringArg("plugin_path") ?: args.stringArg("plugin_url") ?: args.stringArg("plugin_id") ?: ""}（安装后${if (args.boolArg("enabled") ?: true) "启用" else "不启用"}）"
            "set_plugin_enabled" -> "${if (args.boolArg("enabled") == true) "启用" else "停用"}插件 ${args["plugin_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "uninstall_plugin" -> "卸载插件 ${args["plugin_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_provider_enabled" -> "${if (args.boolArg("enabled") == true) "启用" else "停用"}提供商 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_tool_enabled" -> "${if (args.boolArg("enabled") == true) "开启" else "关闭"}工具 ${args["tool_name"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_skill_enabled" -> "${if (args.boolArg("enabled") == true) "开启" else "关闭"}技能 ${args["skill_name"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "list_settings", "get_setting", "get_session_reasoning", "list_plugins",
            "search_plugins", "list_providers", "list_skills", "list_tools" -> "读取/查询应用信息"
            else -> "未知操作：$action"
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认控制 HuliCode",
            summary = detail,
            details = "操作：$action\n$detail\n该工具可以修改应用设置或安装/移除插件。",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return ToolResult.Error("缺少必需参数：action")
        return try {
            when (action) {
                "list_settings" -> ToolResult.Success(buildJsonObject { put("settings", JsonObject(settingsSnapshot())) })
                "get_setting" -> {
                    val key = args.stringArg("key") ?: return ToolResult.Error("get_setting 缺少 key")
                    val snapshot = settingsSnapshot()
                    val value = snapshot[key.lowercase()]
                        ?: return ToolResult.Error("未知设置键：$key")
                    ToolResult.Success(buildJsonObject { put("key", key); put("value", value) })
                }
                "set_setting" -> setSetting(args)
                "get_session_reasoning" -> getSessionReasoning(args)
                "set_session_reasoning" -> setSessionReasoning(args)
                "update_provider" -> updateProvider(args)
                "list_plugins" -> ToolResult.Success(buildJsonObject { put("plugins", pluginsJson()) })
                "search_plugins" -> searchPlugins(args)
                "install_plugin" -> installPlugin(args)
                "set_plugin_enabled" -> setPluginEnabled(args)
                "uninstall_plugin" -> uninstallPlugin(args)
                "list_providers" -> listProviders()
                "set_provider_enabled" -> setProviderEnabled(args)
                "list_skills" -> listSkills()
                "set_skill_enabled" -> setSkillEnabled(args)
                "list_tools" -> listTools()
                "set_tool_enabled" -> setToolEnabled(args)
                else -> ToolResult.Error("未知 action：$action")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Error("appControl 失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun listSkills(): ToolResult {
        val disabled = skillRepository.get().disabledNames()
        val entries = skillRepository.get().listAllSkills()
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "skills",
                    buildJsonArray {
                        entries.forEach { entry ->
                            add(
                                buildJsonObject {
                                    put("name", entry.skill.name)
                                    put("description", entry.skill.description)
                                    put("scope", entry.scope.name.lowercase())
                                    put("enabled", entry.skill.name.lowercase() !in disabled)
                                }
                            )
                        }
                    }
                )
            }
        )
    }

    private suspend fun setSkillEnabled(args: Map<String, JsonElement>): ToolResult {
        val name = args.stringArg("skill_name")?.trim().orEmpty()
        if (name.isEmpty()) return ToolResult.Error("set_skill_enabled 缺少 skill_name")
        val enabled = args.boolArg("enabled")
            ?: return ToolResult.Error("set_skill_enabled 需要 enabled 参数（true/false）")
        val scope = when (args.stringArg("skill_scope")?.trim()?.lowercase()) {
            "project" -> SkillScope.PROJECT
            else -> SkillScope.GLOBAL
        }
        val entry = skillRepository.get().listAllSkills().firstOrNull {
            it.skill.name.equals(name, ignoreCase = true)
        } ?: return ToolResult.Error("未找到技能：$name")
        if (entry.scope != scope) {
            return ToolResult.Error("技能 $name 不属于 ${scope.name.lowercase()} 作用域（实际为 ${entry.scope.name.lowercase()}）")
        }
        skillRepository.get().setSkillDisabled(entry.skill.name, !enabled, scope)
        skillRepository.get().refreshDirectoryCache()
        return ToolResult.Success(
            buildJsonObject {
                put("skillName", entry.skill.name)
                put("scope", scope.name.lowercase())
                put("enabled", enabled)
            }
        )
    }

    private suspend fun listTools(): ToolResult {
        val tools = toolRegistry.get().getAvailableTools().filter { isUserToggleableTool(it.name) }
        val disabled = permissionRulesRepository.get().globalRulesFlow.first()
            .filter { it.decision == PermissionDecision.DENY && it.pattern == PermissionRule.WHOLE_TOOL }
            .mapTo(HashSet()) { it.toolName }
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "tools",
                    buildJsonArray {
                        tools.forEach { tool ->
                            add(
                                buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("enabled", tool.name !in disabled)
                                }
                            )
                        }
                    }
                )
            }
        )
    }

    private suspend fun setToolEnabled(args: Map<String, JsonElement>): ToolResult {
        val name = args.stringArg("tool_name")?.trim().orEmpty()
        if (name.isEmpty()) return ToolResult.Error("set_tool_enabled 缺少 tool_name")
        val enabled = args.boolArg("enabled")
            ?: return ToolResult.Error("set_tool_enabled 需要 enabled 参数（true/false）")
        if (toolRegistry.get().getAvailableTools().none { it.name == name }) {
            return ToolResult.Error("未找到工具：$name")
        }
        if (!isUserToggleableTool(name)) return ToolResult.Error("工具 $name 不支持开关")
        val rule = PermissionRule(name, PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        when (args.stringArg("skill_scope")?.trim()?.lowercase()) {
            "project" -> if (enabled) {
                permissionRulesRepository.get().currentProjectNameFlow.first()?.let {
                    permissionRulesRepository.get().removeProjectRule(it, rule)
                }
            } else {
                permissionRulesRepository.get().add(PermissionScope.PROJECT, rule)
            }
            else -> if (enabled) {
                permissionRulesRepository.get().removeGlobalRule(rule)
            } else {
                permissionRulesRepository.get().add(PermissionScope.GLOBAL, rule)
            }
        }
        return ToolResult.Success(
            buildJsonObject {
                put("toolName", name)
                put("enabled", enabled)
            }
        )
    }

    private suspend fun settingsSnapshot(): Map<String, JsonElement> {
        val result = LinkedHashMap<String, JsonElement>()
        fun put(key: String, value: Boolean) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: Int) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: Float) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: String?) { result[key.lowercase()] = if (value == null) JsonNull else JsonPrimitive(value) }

        put("general.autoRemoveStaleModels", generalSettings.autoRemoveStaleModelsSnapshot())
        put("general.startupSessionMode", generalSettings.startupSessionModeSnapshot())
        put("general.defaultSessionMode", generalSettings.defaultSessionModeSnapshot())
        put("general.firstByteTimeoutSec", generalSettings.firstByteTimeoutSecSnapshot())
        put("general.streamIdleTimeoutSec", generalSettings.streamIdleTimeoutSecSnapshot())
        put("general.maxNetworkRetries", generalSettings.maxNetworkRetriesSnapshot())
        put("general.retryBaseDelaySec", generalSettings.retryBaseDelaySecSnapshot())
        put("general.retryMaxDelaySec", generalSettings.retryMaxDelaySecSnapshot())
        put("general.sftpChannelLimit", generalSettings.sftpChannelLimitFlow.first())
        put("general.subagentMaxRunning", generalSettings.subagentMaxRunningFlow.first())
        put("general.enterToSend", generalSettings.enterToSendSnapshot())
        put("general.superIslandEnabled", generalSettings.superIslandEnabledSnapshot())
        put("general.autoExpandReasoning", generalSettings.autoExpandReasoningFlow.first())
        put("general.autoCollapseReasoningDone", generalSettings.autoCollapseReasoningDoneFlow.first())
        put("general.compactionThresholdPercent", generalSettings.compactionThresholdPercentSnapshot())
        put("general.sendFileMaxSizeMb", generalSettings.sendFileMaxSizeMbSnapshot())
        put("general.goalMaxTurns", generalSettings.goalMaxTurnsFlow.first())
        put("general.goalMaxTokens", generalSettings.goalMaxTokensFlow.first())
        put("general.goalProMode", generalSettings.goalProModeFlow.first())
        put("general.maxIterationsPerRun", generalSettings.maxIterationsPerRunFlow.first())
        put("reasoning.detectionEnabled", reasoningLoopSettings.detectionEnabledFlow.first())
        put("reasoning.detectionMode", reasoningLoopSettings.detectionModeFlow.first().name)
        put("reasoning.judgeProviderId", reasoningLoopSettings.judgeProviderIdFlow.first())
        put("reasoning.judgeModel", reasoningLoopSettings.judgeModelFlow.first())
        put("reasoning.maxDurationSec", reasoningLoopSettings.maxReasoningDurationSecFlow.first())
        put("reasoning.maxTokens", reasoningLoopSettings.maxReasoningTokensFlow.first())
        put("reasoning.toolLoopRepeatLimit", reasoningLoopSettings.toolLoopRepeatLimitFlow.first())
        put("general.deleteExternalWorkspaceSessions", generalSettings.deleteExternalWorkspaceSessionsSnapshot())
        put("general.runMessageDeliveryMode", generalSettings.runMessageDeliveryModeSnapshot())
        put("general.sidebarSessionGroupExpansion", generalSettings.sidebarSessionGroupExpansionFlow.first().joinToString(",") { it.name })
        put("prompts.disableBuiltin", promptFragmentCatalog.isBuiltinDisabled())
        put("container.activeProfileId", containerSettings.activeProfileIdFlow.first())
        put("container.defaultContainerId", containerSettings.defaultContainerIdFlow.first())

        put("keepalive.enabled", keepaliveSettings.snapshot())
        put("screenOn.enabled", screenOnSettings.snapshot())
        put("notifications.agentSound", agentSoundSettings.snapshot())
        put("notifications.live", liveNotificationSettings.snapshot())
        put("notifications.approval", approvalNotificationSettings.snapshot())
        val push = pushNotificationSettings.config.first()
        put("push.enabled", push.enabled)
        put("push.notifyOnComplete", push.notifyOnComplete)
        put("push.notifyOnFailure", push.notifyOnFailure)
        put("push.notifyOnApproval", push.notifyOnApproval)
        put("push.webhookEnabled", push.webhookEnabled)
        put("push.webhookType", push.webhookType.name)
        // webhook URL 路径段常即令牌（钉钉/飞书/Telegram bot），与密码同级掩码，不回显明文。
        put("push.webhookUrl", if (push.webhookUrl.isBlank()) "" else "******")
        put("push.emailEnabled", push.emailEnabled)
        put("push.smtpHost", push.smtpHost)
        put("push.smtpPort", push.smtpPort)
        put("push.smtpUsername", push.smtpUsername)
        put("push.smtpPassword", if (push.smtpPassword.isBlank()) "" else "******")
        put("push.smtpFrom", push.smtpFrom)
        put("push.smtpTo", push.smtpTo)
        put("push.smtpSecurity", push.smtpSecurity.name)

        put("theme.mode", themeSettings.snapshot())
        put("theme.presetId", themeSettings.presetSnapshot())
        put("theme.dynamicColor", themeSettings.dynamicColorSnapshot())
        val font = fontSettings.snapshot()
        put("appearance.fontMode", font.mode.name)
        put("appearance.customFontName", font.customFontName)
        put("appearance.fontScale", font.fontScale)
        put("appearance.lineHeightScale", font.lineHeightScale)
        put("appearance.backgroundImage", backgroundSettings.imagePathFlow.first())
        put("appearance.backgroundAlpha", backgroundSettings.alphaFlow.first())
        val terminal = terminalSettings.settingsFlow.first()
        put("terminal.themeId", terminal.themeId)
        put("terminal.fontSizeSp", terminal.fontSizeSp)
        put("terminal.cursorStyle", terminal.cursorStyle)
        put("terminal.fontPath", terminal.fontPath)
        put("terminal.showPluginTabs", terminal.showPluginTabs)

        put("language.tag", languageSettings.snapshot())
        put("log.level", logSettings.snapshot())
        put("network.githubMirror", githubMirrorSettings.mirror.first())
        put("update.autoCheck", updateCheckSettings.autoCheckEnabled)
        put("update.channel", updateCheckSettings.channel.name)
        val proxy = proxySettings.config.value
        put("proxy.enabled", proxy.enabled)
        put("proxy.type", proxy.type.name)
        put("proxy.host", proxy.host)
        put("proxy.port", proxy.port)
        put("proxy.username", proxy.username)
        put("proxy.password", if (proxy.password.isBlank()) "" else "******")
        put("proxy.noProxy", proxy.noProxy)
        put("safety.disableSafetyInterception", toolSafetySettings.isSafetyInterceptionDisabled())
        val sync = syncSettings.snapshot()
        put("sync.ignoredPatterns", sync.ignoredPatterns)
        put("sync.useGitIgnore", sync.useGitIgnore)
        put("sync.maxSyncBatchSize", sync.maxSyncBatchSize)

        put("models.defaultProviderId", defaultModelSettings.getDefaultProviderId())
        put("models.defaultModel", defaultModelSettings.getDefaultModel())
        put("models.visionProviderId", visionModelSettings.getVisionProviderId())
        put("models.visionModel", visionModelSettings.getVisionModel())
        put("models.compactionProviderId", compactionModelSettings.getCompactionProviderId())
        put("models.compactionModel", compactionModelSettings.getCompactionModel())
        put("models.titleProviderId", titleModelSettings.getTitleProviderId())
        put("models.titleModel", titleModelSettings.getTitleModel())
        put("models.imageGenProviderId", imageGenModelSettings.getImageGenProviderId())
        put("models.imageGenModel", imageGenModelSettings.getImageGenModel())
        subagentTierSettings.snapshot().forEach { (tier, selection) ->
            put("models.subagent.${tier.apiValue}.providerId", selection.providerId)
            put("models.subagent.${tier.apiValue}.model", selection.model)
        }
        return result
    }

    private suspend fun setSetting(args: Map<String, JsonElement>): ToolResult {
        val key = args.stringArg("key")?.lowercase() ?: return ToolResult.Error("set_setting 缺少 key")
        val value = (args["value"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: return ToolResult.Error("set_setting 缺少 value")
        fun bool(): Boolean = parseBool(value) ?: throw IllegalArgumentException("需要布尔值 true/false：$value")
        fun int(): Int = value.toIntOrNull() ?: throw IllegalArgumentException("需要整数：$value")
        when (key) {
            "general.autoremovestalemodels" -> generalSettings.setAutoRemoveStaleModels(bool())
            "general.startupsessionmode" -> generalSettings.setStartupSessionMode(enumValue<StartupSessionMode>(value))
            "general.defaultsessionmode" -> generalSettings.setDefaultSessionMode(enumValue<DefaultSessionMode>(value))
            "general.firstbytetimesec" -> generalSettings.setFirstByteTimeoutSec(int())
            "general.streamidletimesec" -> generalSettings.setStreamIdleTimeoutSec(int())
            "general.maxnetworkretries" -> generalSettings.setMaxNetworkRetries(int())
            "general.retrybasedelaysec" -> generalSettings.setRetryBaseDelaySec(int())
            "general.retrymaxdelaysec" -> generalSettings.setRetryMaxDelaySec(int())
            "general.sftpchannellimit" -> generalSettings.setSftpChannelLimit(int())
            "general.subagentmaxrunning" -> generalSettings.setSubagentMaxRunning(int())
            "general.entertosend" -> generalSettings.setEnterToSend(bool())
            "general.superislandenabled" -> generalSettings.setSuperIslandEnabled(bool())
            "general.autoexpandreasoning" -> generalSettings.setAutoExpandReasoning(bool())
            "general.autocollapsereasoningdone" -> generalSettings.setAutoCollapseReasoningDone(bool())
            "general.compactionthresholdpercent" -> generalSettings.setCompactionThresholdPercent(int())
            "general.sendfilemaxsizemb" -> generalSettings.setSendFileMaxSizeMb(int())
            "general.goalmaxturns" -> generalSettings.setGoalMaxTurns(int())
            "general.goalmaxtokens" -> generalSettings.setGoalMaxTokens(int())
            "general.goalpromode" -> generalSettings.setGoalProMode(bool())
            "general.maxiterationsperrun" -> generalSettings.setMaxIterationsPerRun(int())
            "reasoning.detectionenabled" -> reasoningLoopSettings.setDetectionEnabled(bool())
            "reasoning.detectionmode" -> reasoningLoopSettings.setDetectionMode(enumValue<LoopDetectionMode>(value))
            "reasoning.judgeproviderid" -> reasoningLoopSettings.setJudgeModel(value, reasoningLoopSettings.judgeModelFlow.first())
            "reasoning.judgemodel" -> reasoningLoopSettings.setJudgeModel(reasoningLoopSettings.judgeProviderIdFlow.first(), value)
            "reasoning.maxdurationsec" -> reasoningLoopSettings.setMaxReasoningDurationSec(int())
            "reasoning.maxtokens" -> reasoningLoopSettings.setMaxReasoningTokens(int())
            "reasoning.toollooprepeatlimit" -> reasoningLoopSettings.setToolLoopRepeatLimit(int())
            "general.deleteexternalworkspacesessions" -> generalSettings.setDeleteExternalWorkspaceSessions(bool())
            "general.runmessagedeliverymode" -> generalSettings.setRunMessageDeliveryMode(enumValue<RunMessageDeliveryMode>(value))
            "general.sidebarsessiongroupexpansion" -> {
                val groups = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    .map { name -> enumValue<SidebarSessionGroupPreference>(name) }.toSet()
                generalSettings.setSidebarSessionGroupExpansion(groups)
            }
            "prompts.disablebuiltin" -> promptFragmentCatalog.setBuiltinDisabled(bool())
            "container.activeprofileid" -> containerSettings.setActiveProfile(value)
            "container.defaultcontainerid" -> containerSettings.setDefaultContainerId(value)

            "keepalive.enabled" -> keepaliveSettings.setEnabled(bool())
            "screenon.enabled" -> screenOnSettings.setEnabled(bool())
            "notifications.agentsound" -> agentSoundSettings.setEnabled(bool())
            "notifications.live" -> liveNotificationSettings.setEnabled(bool())
            "notifications.approval" -> approvalNotificationSettings.setEnabled(bool())

            "push.enabled" -> pushNotificationSettings.setEnabled(bool())
            "push.notifyoncomplete" -> pushNotificationSettings.setNotifyOnComplete(bool())
            "push.notifyonfailure" -> pushNotificationSettings.setNotifyOnFailure(bool())
            "push.notifyonapproval" -> pushNotificationSettings.setNotifyOnApproval(bool())
            "push.webhookenabled" -> pushNotificationSettings.setWebhookEnabled(bool())
            "push.webhooktype" -> pushNotificationSettings.setWebhookType(enumValue<PushWebhookType>(value))
            "push.webhookurl" -> pushNotificationSettings.setWebhookUrl(value)
            "push.emailenabled" -> pushNotificationSettings.setEmailEnabled(bool())
            "push.smtphost" -> pushNotificationSettings.setSmtpHost(value)
            "push.smtpport" -> pushNotificationSettings.setSmtpPort(int())
            "push.smtpusername" -> pushNotificationSettings.setSmtpUsername(value)
            "push.smtppassword" -> pushNotificationSettings.setSmtpPassword(value)
            "push.smtpfrom" -> pushNotificationSettings.setSmtpFrom(value)
            "push.smtpto" -> pushNotificationSettings.setSmtpTo(value)
            "push.smtpsecurity" -> pushNotificationSettings.setSmtpSecurity(enumValue<PushEmailSecurity>(value))

            "theme.mode" -> themeSettings.setThemeMode(enumValue<AppThemeMode>(value))
            "theme.presetid" -> if (value.isBlank()) themeSettings.setThemePresetId("") else themeSettings.setThemePresetId(value)
            "theme.dynamiccolor" -> themeSettings.setDynamicColorEnabled(bool())
            "appearance.fontmode" -> fontSettings.setMode(enumValue<FontMode>(value))
            "appearance.fontscale" -> fontSettings.setFontScale(value.toFloatOrNull() ?: throw IllegalArgumentException("需要数字"))
            "appearance.lineheightscale" -> fontSettings.setLineHeightScale(value.toFloatOrNull() ?: throw IllegalArgumentException("需要数字"))
            "appearance.backgroundimage" -> {
                if (value.isBlank()) {
                    backgroundSettings.clearBackground()
                } else {
                    val file = File(value)
                    if (!file.isFile) return ToolResult.Error("背景图片不存在：$value")
                    backgroundSettings.setBackgroundImage(Uri.fromFile(file))
                }
            }
            "appearance.backgroundalpha" -> backgroundSettings.setBackgroundAlpha(value.toFloatOrNull() ?: throw IllegalArgumentException("需要 0~0.2 的数字"))
            "terminal.themeid" -> terminalSettings.setThemeId(value)
            "terminal.fontsizesp" -> terminalSettings.setFontSizeSp(int())
            "terminal.cursorstyle" -> terminalSettings.setCursorStyle(int())
            "terminal.fontpath" -> terminalSettings.setFontPath(value)
            "terminal.showplugintabs" -> terminalSettings.setShowPluginTabs(bool())

            "language.tag" -> languageSettings.setLanguage(value.takeIf { it.isNotBlank() })
            "log.level" -> logSettings.setLevel(enumValue<LogLevel>(value))
            "network.githubmirror" -> githubMirrorSettings.setMirror(value)
            "update.autocheck" -> updateCheckSettings.autoCheckEnabled = bool()
            "update.channel" -> updateCheckSettings.channel = enumValue<UpdateChannel>(value)
            "proxy.enabled" -> proxySettings.setEnabled(bool())
            "proxy.type" -> proxySettings.setType(enumValue<ProxyType>(value))
            "proxy.host" -> proxySettings.setHost(value)
            "proxy.port" -> proxySettings.setPort(int())
            "proxy.username" -> proxySettings.setUsername(value)
            "proxy.password" -> proxySettings.setPassword(value)
            "proxy.noproxy" -> proxySettings.setNoProxy(value)
            "safety.disablesafetyinterception" -> {
                // AI 不得自行关闭灾难性操作拦截，只能恢复开启拦截（false）。
                if (bool()) throw IllegalArgumentException("关闭安全拦截只能由用户在设置中手动操作")
                toolSafetySettings.setDisableSafetyInterception(false)
            }
            "sync.ignoredpatterns" -> syncSettings.setIgnoredPatterns(value)
            "sync.usegitignore" -> syncSettings.setUseGitIgnore(bool())
            "sync.maxsyncbatchsize" -> syncSettings.setMaxSyncBatchSize(int())

            "models.defaultproviderid" -> defaultModelSettings.setDefaultModel(value, defaultModelSettings.getDefaultModel())
            "models.defaultmodel" -> defaultModelSettings.setDefaultModel(defaultModelSettings.getDefaultProviderId(), value)
            "models.visionproviderid" -> visionModelSettings.setVisionModel(value, visionModelSettings.getVisionModel())
            "models.visionmodel" -> visionModelSettings.setVisionModel(visionModelSettings.getVisionProviderId(), value)
            "models.compactionproviderid" -> compactionModelSettings.setCompactionModel(value, compactionModelSettings.getCompactionModel())
            "models.compactionmodel" -> compactionModelSettings.setCompactionModel(compactionModelSettings.getCompactionProviderId(), value)
            "models.titleproviderid" -> titleModelSettings.setTitleModel(value, titleModelSettings.getTitleModel())
            "models.titlemodel" -> titleModelSettings.setTitleModel(titleModelSettings.getTitleProviderId(), value)
            "models.imagegenproviderid" -> imageGenModelSettings.setImageGenModel(value, imageGenModelSettings.getImageGenModel())
            "models.imagegenmodel" -> imageGenModelSettings.setImageGenModel(imageGenModelSettings.getImageGenProviderId(), value)
            else -> {
                val tierPart = key.removePrefix("models.subagent.").split(".")
                if (key.startsWith("models.subagent.") && tierPart.size == 2) {
                    val tier = SubagentModelTier.fromToken(tierPart[0])
                        ?: return ToolResult.Error("未知子代理档位：${tierPart[0]}")
                    val current = subagentTierSettings.snapshot()[tier] ?: return ToolResult.Error("读取子代理档位失败")
                    when (tierPart[1]) {
                        "providerid" -> subagentTierSettings.setSelection(tier, value, current.model)
                        "model" -> subagentTierSettings.setSelection(tier, current.providerId, value)
                        else -> return ToolResult.Error("未知设置键：$key")
                    }
                } else {
                    return ToolResult.Error("未知设置键：$key")
                }
            }
        }
        val safeMessage = if (key == "proxy.password" || key == "push.smtppassword") "已修改 $key" else "已设置 $key = $value"
        return ToolResult.Success(JsonPrimitive(safeMessage))
    }

    private suspend fun pluginsJson(): JsonArray {
        pluginManager.ensureLoaded()
        val language = Locale.getDefault().toLanguageTag()
        return buildJsonArray {
            pluginManager.plugins.value.forEach { plugin ->
                add(buildJsonObject {
                    put("id", plugin.id)
                    put("name", plugin.manifest?.name?.resolve(language) ?: plugin.id)
                    put("version", plugin.record.version)
                    put("enabled", plugin.record.enabled)
                    put("active", plugin.isActive)
                    put("status", plugin.status.name)
                    put("description", plugin.manifest?.description?.resolve(language).orEmpty())
                    put("source", plugin.record.origin)
                })
            }
        }
    }

    private suspend fun searchPlugins(args: Map<String, JsonElement>): ToolResult {
        val query = args.stringArg("query").orEmpty().trim().lowercase()
        val force = args.boolArg("force") ?: false
        val matches = findStorePlugins(query, force).map { (source, plugin) ->
            val installed = pluginManager.plugins.value.firstOrNull { it.id == plugin.id }
            buildJsonObject {
                put("id", plugin.id)
                put("name", plugin.name.resolve(Locale.getDefault().toLanguageTag()))
                put("description", plugin.description.resolve(Locale.getDefault().toLanguageTag()))
                put("version", plugin.version.orEmpty())
                put("author", plugin.author)
                put("repository", plugin.repository)
                put("sourceId", source.id)
                put("sourceName", source.name)
                put("official", source.official)
                put("compatible", pluginIndexClient.isCompatible(plugin))
                put("installedVersion", installed?.record?.version)
            }
        }
        return ToolResult.Success(buildJsonObject {
            put("query", query)
            put("count", matches.size)
            put("plugins", JsonArray(matches.take(30)))
        })
    }

    private suspend fun findStorePlugins(query: String, force: Boolean): List<Pair<PluginIndexSource, PluginIndexPlugin>> {
        val sources = pluginIndexSourceRepository.sources.first()
        val results = mutableListOf<Pair<PluginIndexSource, PluginIndexPlugin>>()
        for (source in sources) {
            val snapshot = runCatching { pluginIndexClient.fetchIndex(source, force) }.getOrNull() ?: continue
            snapshot.index.plugins.forEach { plugin ->
                if (query.isBlank() ||
                    plugin.id.lowercase().contains(query) ||
                    plugin.name.resolve(Locale.getDefault().toLanguageTag()).lowercase().contains(query) ||
                    plugin.description.resolve(Locale.getDefault().toLanguageTag()).lowercase().contains(query) ||
                    plugin.author.lowercase().contains(query) ||
                    plugin.tags.any { it.lowercase().contains(query) }
                ) {
                    results += source to plugin
                }
            }
        }
        return results.sortedWith(compareByDescending<Pair<PluginIndexSource, PluginIndexPlugin>> { it.first.official }.thenBy { it.second.id })
    }

    private suspend fun installPlugin(args: Map<String, JsonElement>): ToolResult {
        val pluginPath = args.stringArg("plugin_path")?.trim().orEmpty()
        val pluginUrl = args.stringArg("plugin_url")?.trim().orEmpty()
        val pluginId = args.stringArg("plugin_id")?.trim().orEmpty()
        val enable = args.boolArg("enabled") ?: true
        if (listOf(pluginPath, pluginUrl, pluginId).all { it.isBlank() }) {
            return ToolResult.Error("install_plugin 需要 plugin_id、plugin_path 或 plugin_url")
        }
        val origin: PluginInstallOrigin
        val previewResult: PluginPreviewResult
        if (pluginPath.isNotBlank()) {
            val bytes = fileAccess.readBytes(pluginPath, MAX_PLUGIN_BYTES)
            previewResult = ByteArrayInputStream(bytes).use { pluginManager.preview(it) }
            origin = PluginInstallOrigin(kind = PluginInstallOrigin.KIND_LOCAL, sourceName = "AI 本地安装")
        } else if (pluginUrl.isNotBlank()) {
            val bytes = downloadPlugin(pluginUrl)
            previewResult = ByteArrayInputStream(bytes).use { pluginManager.preview(it) }
            origin = PluginInstallOrigin(kind = PluginInstallOrigin.KIND_LOCAL, sourceName = "AI URL 安装")
        } else {
            val candidates = findStorePlugins(pluginId.lowercase(), force = false)
            val exact = candidates.filter { it.second.id.equals(pluginId, ignoreCase = true) }
            val chosen = exact.firstOrNull { it.first.official } ?: exact.firstOrNull()
                ?: return ToolResult.Error("插件商店中未找到插件：$pluginId")
            val (source, plugin) = chosen
            if (!pluginIndexClient.isCompatible(plugin)) return ToolResult.Error("插件与当前版本不兼容：$pluginId")
            val asset = pluginIndexClient.resolveRelease(plugin)
            val downloaded = pluginIndexClient.download(asset)
            previewResult = downloaded.file.inputStream().use { pluginManager.preview(it) }
            origin = PluginInstallOrigin(
                kind = PluginInstallOrigin.KIND_INDEX,
                sourceId = source.id,
                sourceName = source.name,
                indexUrl = source.indexUrl,
                repository = plugin.repository,
                official = source.official
            )
        }
        when (previewResult) {
            is PluginPreviewResult.Failed -> return ToolResult.Error("插件包校验失败：${previewResult.errors.joinToString("；") { pluginErrorText(it) }}")
            is PluginPreviewResult.Ready -> {
                val preview = previewResult.preview
                if (pluginId.isNotBlank() && preview.manifest.id != pluginId) {
                    pluginManager.discard(preview.token)
                    return ToolResult.Error("插件 ID 不匹配：期望 $pluginId，实际 ${preview.manifest.id}")
                }
                when (val installed = pluginManager.install(preview.token, origin)) {
                    is PluginInstallResult.Failed -> return ToolResult.Error("安装失败：${pluginErrorText(installed.error)}")
                    is PluginInstallResult.Installed -> {
                        if (enable) pluginManager.setEnabled(installed.pluginId, true)
                        val plugin = pluginManager.plugins.value.firstOrNull { it.id == installed.pluginId }
                        return ToolResult.Success(buildJsonObject {
                            put("installed", true)
                            put("pluginId", installed.pluginId)
                            put("version", plugin?.record?.version ?: preview.manifest.version.toString())
                            put("enabled", enable)
                            put("replacedVersion", preview.installedVersion)
                        })
                    }
                }
            }
        }
    }

    private suspend fun downloadPlugin(url: String): ByteArray = withContext(Dispatchers.IO) {
        require(url.startsWith("https://") || url.startsWith("http://")) { "插件 URL 必须是 HTTP(S)" }
        // SSRF 防护：拒绝内网/本机目标，重定向逐跳复检；流式限长防超大响应 OOM。
        val client = httpClient.newBuilder().followRedirects(false).build()
        var current = url
        repeat(6) { hop ->
            val pinned = try {
                com.hulicode.core.util.UrlSafety.pinnedClient(client, current)
            } catch (e: java.io.IOException) {
                throw IllegalStateException(e.message)
            }
            val request = Request.Builder().url(current).get().build()
            pinned.newCall(request).execute().use { response ->
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw IllegalStateException("下载插件重定向缺少 Location")
                    current = try {
                        java.net.URI(current).resolve(location).toString()
                    } catch (e: Exception) {
                        throw IllegalStateException("下载插件重定向地址非法")
                    }
                    return@use
                }
                if (!response.isSuccessful) throw IllegalStateException("下载插件失败 HTTP ${response.code}")
                val body = response.body ?: throw IllegalStateException("下载插件响应为空")
                if (body.contentLength() > MAX_PLUGIN_BYTES) throw IllegalStateException("插件包过大")
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (out.size() + read > MAX_PLUGIN_BYTES) throw IllegalStateException("插件包过大")
                        out.write(buffer, 0, read)
                    }
                }
                return@withContext out.toByteArray()
            }
            if (hop == 5) throw IllegalStateException("下载插件重定向次数过多")
        }
        throw IllegalStateException("下载插件重定向次数过多")
    }

    private suspend fun setPluginEnabled(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("plugin_id") ?: return ToolResult.Error("set_plugin_enabled 缺少 plugin_id")
        val enabled = args.boolArg("enabled") ?: return ToolResult.Error("set_plugin_enabled 缺少 enabled")
        pluginManager.ensureLoaded()
        if (pluginManager.plugins.value.none { it.id == id }) return ToolResult.Error("未找到插件：$id")
        val ok = pluginManager.setEnabled(id, enabled)
        return if (ok) ToolResult.Success(JsonPrimitive("插件 $id 已${if (enabled) "启用" else "停用"}"))
        else ToolResult.Error("插件 $id 状态切换失败")
    }

    private suspend fun uninstallPlugin(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("plugin_id") ?: return ToolResult.Error("uninstall_plugin 缺少 plugin_id")
        pluginManager.ensureLoaded()
        if (pluginManager.plugins.value.none { it.id == id }) return ToolResult.Error("未找到插件：$id")
        val ok = pluginManager.uninstall(id)
        return if (ok) ToolResult.Success(JsonPrimitive("已卸载插件：$id")) else ToolResult.Error("卸载插件失败：$id")
    }

    private suspend fun resolveSessionId(args: Map<String, JsonElement>): String =
        args.stringArg("session_id") ?: sessionUseCase.currentSessionId
            ?: throw IllegalArgumentException("没有当前会话，请先用 session_id 指定")

    private suspend fun getSessionReasoning(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val session = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        return ToolResult.Success(buildJsonObject {
            put("sessionId", session.id)
            put("effort", session.reasoningEffort.apiValue)
            put("effortName", session.reasoningEffort.name)
            put("fastMode", session.fastMode)
        })
    }

    private suspend fun setSessionReasoning(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val raw = args.stringArg("effort")
            ?: return ToolResult.Error("set_session_reasoning 缺少 effort")
        val effort = ReasoningEffort.entries.firstOrNull {
            it.name.equals(raw, ignoreCase = true) || it.apiValue.equals(raw, ignoreCase = true)
        } ?: return ToolResult.Error("无效 effort：$raw，可选：${ReasoningEffort.entries.joinToString { it.apiValue }}")
        val before = sessionUseCase.getSessionById(sid)
        if (before == null) return ToolResult.Error("未找到会话：$sid（可能已被删除）")
        sessionUseCase.updateReasoningEffort(sid, effort.name)
        val session = sessionUseCase.getSessionById(sid)
        if (session == null) return ToolResult.Error("会话 $sid 写入失败（可能已被删除）")
        if (!session.providerId.isNullOrBlank() && !session.model.isNullOrBlank()) {
            modelReasoningEffortRepository.set(session.providerId, session.model, effort.name)
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("effort", effort.apiValue)
            put("message", "会话思考强度已设为 ${effort.apiValue}（并同步记忆到该模型默认档位）")
        })
    }

    private suspend fun updateProvider(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("provider_id")
            ?: return ToolResult.Error("update_provider 缺少 provider_id")
        val configJson = args.stringArg("config")
            ?: return ToolResult.Error("update_provider 缺少 config")
        val obj = runCatching { Json.parseToJsonElement(configJson).jsonObject }
            .getOrNull() ?: return ToolResult.Error("config 不是合法 JSON 对象")
        val provider = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("未找到提供商：$id")
        fun bool(key: String): Boolean? = obj[key]?.jsonPrimitive?.contentOrNull?.let(::parseBool)
        fun int(key: String): Int? = obj[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        fun string(key: String): String? = obj[key]?.jsonPrimitive?.contentOrNull
        fun strings(key: String): List<String>? {
            val array = obj[key] as? JsonArray ?: return null
            val out = array.mapNotNull { it.jsonPrimitive.contentOrNull }
            // 数组存在但无一是字符串：按非法类型报错，避免静默清空原模型列表。
            if (out.isEmpty() && array.isNotEmpty()) {
                throw IllegalArgumentException("$key 数组元素必须都是字符串")
            }
            return out
        }
        fun stringMap(key: String): Map<String, String>? {
            val map = obj[key] as? JsonObject ?: return null
            // 值必须是字符串标量；嵌套对象/数组一律报错，不静默保留旧值。
            return map.mapValues { (k, v) ->
                v.jsonPrimitive.contentOrNull ?: throw IllegalArgumentException("$key.$k 的值必须是字符串")
            }
        }
        val proxyPort = int("proxyPort")
            ?: provider.proxyPort
        if (proxyPort != provider.proxyPort && (proxyPort <= 0 || proxyPort > 65535)) {
            return ToolResult.Error("proxyPort 必须在 1..65535：$proxyPort")
        }
        val cooldown = int("keyCooldownMinutes") ?: provider.keyCooldownMinutes
        if (cooldown < 0) return ToolResult.Error("keyCooldownMinutes 不能为负：$cooldown")
        val refresh = int("dashboardRefreshInterval") ?: provider.dashboardRefreshInterval
        if (refresh < 0) return ToolResult.Error("dashboardRefreshInterval 不能为负：$refresh")
        val updated = provider.copy(
            name = string("name") ?: provider.name,
            type = string("type")?.let { enumValue<ProviderType>(it) } ?: provider.type,
            baseUrl = string("baseUrl") ?: provider.baseUrl,
            defaultModel = string("defaultModel") ?: provider.defaultModel,
            selectedModel = string("selectedModel") ?: provider.selectedModel,
            models = strings("models") ?: provider.models,
            isEnabled = bool("isEnabled") ?: provider.isEnabled,
            multiKeyEnabled = bool("multiKeyEnabled") ?: provider.multiKeyEnabled,
            keyRotationStrategy = string("keyRotationStrategy")?.let { enumValue<KeyRotationStrategy>(it) } ?: provider.keyRotationStrategy,
            keyCooldownMinutes = int("keyCooldownMinutes") ?: provider.keyCooldownMinutes,
            keySwitchStatusCodes = strings("keySwitchStatusCodes")?.mapNotNull { it.toIntOrNull() } ?: provider.keySwitchStatusCodes,
            maxConcurrentRequests = int("maxConcurrentRequests") ?: provider.maxConcurrentRequests,
            useFullUrl = bool("useFullUrl") ?: provider.useFullUrl,
            useResponseApi = bool("useResponseApi") ?: provider.useResponseApi,
            useResponseWebSocket = bool("useResponseWebSocket") ?: provider.useResponseWebSocket,
            anthropicCacheBreakpoints = bool("anthropicCacheBreakpoints") ?: provider.anthropicCacheBreakpoints,
            openaiChatCacheKey = bool("openaiChatCacheKey") ?: provider.openaiChatCacheKey,
            dashboardScriptPath = string("dashboardScriptPath") ?: provider.dashboardScriptPath,
            dashboardRefreshInterval = int("dashboardRefreshInterval") ?: provider.dashboardRefreshInterval,
            customHeaders = stringMap("customHeaders") ?: provider.customHeaders,
            scriptParams = stringMap("scriptParams") ?: provider.scriptParams,
            proxyEnabled = bool("proxyEnabled") ?: provider.proxyEnabled,
            proxyType = string("proxyType")?.let { enumValue<ProxyType>(it) } ?: provider.proxyType,
            proxyHost = string("proxyHost") ?: provider.proxyHost,
            proxyPort = proxyPort,
            proxyUsername = string("proxyUsername") ?: provider.proxyUsername,
            proxyPassword = string("proxyPassword") ?: provider.proxyPassword,
            apiKey = string("apiKey") ?: provider.apiKey
        )
        providerRepository.saveProvider(updated)
        return ToolResult.Success(JsonPrimitive("提供商 ${updated.name} 配置已更新"))
    }

    private suspend fun listProviders(): ToolResult {
        val providers = providerRepository.getAllProviders().first()
        return ToolResult.Success(buildJsonObject {
            put("providers", JsonArray(providers.map { providerJson(it) }))
        })
    }

    private suspend fun setProviderEnabled(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("provider_id") ?: return ToolResult.Error("set_provider_enabled 缺少 provider_id")
        val enabled = args.boolArg("enabled") ?: return ToolResult.Error("set_provider_enabled 缺少 enabled")
        val provider = providerRepository.getProviderById(id) ?: return ToolResult.Error("未找到提供商：$id")
        providerRepository.setProviderEnabled(provider.id, enabled)
        return ToolResult.Success(JsonPrimitive("提供商 ${provider.name} 已${if (enabled) "启用" else "停用"}"))
    }

    private fun providerJson(provider: AIProviderConfig): JsonObject = buildJsonObject {
        put("id", provider.id)
        put("name", provider.name)
        put("type", provider.type.name)
        put("enabled", provider.isEnabled)
        put("baseUrl", provider.baseUrl)
        put("selectedModel", provider.effectiveModel)
        put("models", JsonArray(provider.models.map { JsonPrimitive(it) }))
        put("hasApiKey", provider.hasUsableApiKey)
    }

    private fun pluginErrorText(error: PluginError): String =
        if (error.detail.isBlank()) error.code.name else "${error.code.name}: ${error.detail}"

    private fun Map<String, JsonElement>.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun Map<String, JsonElement>.boolArg(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: (this[key] as? JsonPrimitive)?.contentOrNull?.let(::parseBool)

    private fun parseBool(value: String): Boolean? = when (value.trim().lowercase()) {
        "true", "1", "yes", "on", "开启", "是" -> true
        "false", "0", "no", "off", "关闭", "否" -> false
        else -> null
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String): T =
        enumValues<T>().firstOrNull { it.name == value.uppercase().replace('-', '_') }
            ?: throw IllegalArgumentException("无效选项：$value，可选：${enumValues<T>().joinToString("/") { it.name }}")

    private companion object {
        const val MAX_PLUGIN_BYTES = 200L * 1024 * 1024

        /** 敏感设置键（小写）：改动即持久化提权/流量改道，审批必须展示新旧值。 */
        val SENSITIVE_SETTING_PREFIXES = listOf("proxy.", "push.", "safety.", "container.")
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
            "reasoning.judgeproviderid"
        )

        fun isSensitiveSettingKey(keyLowercase: String): Boolean =
            keyLowercase in SENSITIVE_SETTING_KEYS ||
                SENSITIVE_SETTING_PREFIXES.any { keyLowercase.startsWith(it) } ||
                (keyLowercase.startsWith("models.subagent.") && keyLowercase.endsWith(".providerid"))

        fun isSecretSettingKey(keyLowercase: String): Boolean =
            keyLowercase.contains("password") || keyLowercase.contains("secret") ||
                keyLowercase.contains("token") || keyLowercase.contains("apikey") ||
                keyLowercase.contains("api_key") || keyLowercase.contains("credential") ||
                keyLowercase.contains("auth") || keyLowercase.contains("cookie") ||
                keyLowercase.contains("webhook")

        val SENSITIVE_PROVIDER_FIELDS = setOf(
            "baseUrl", "apiKey", "proxyEnabled", "proxyType", "proxyHost", "proxyPort",
            "proxyUsername", "proxyPassword", "customHeaders", "dashboardScriptPath",
            "scriptParams", "type"
        )
        val SECRET_PROVIDER_FIELDS = setOf("apiKey", "proxyPassword")
    }
}
