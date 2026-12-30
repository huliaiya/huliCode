package com.hulicode.feature.settings.runtime

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.hulicode.core.util.LogLevel
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.agent.data.repository.CompactionModelSettingsRepository
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ImageGenModelSettingsRepository
import com.hulicode.feature.agent.data.repository.SubagentTierSettingsRepository
import com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository
import com.hulicode.feature.agent.data.repository.VisionModelSettingsRepository
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.KeyRotationStrategy
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.PluginProviderIds
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.feature.agent.domain.prompt.PromptFragmentCatalog
import com.hulicode.feature.agent.domain.prompt.PromptFragmentSource
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderProfiles
import com.hulicode.feature.agent.domain.provider.model.sanitized
import com.hulicode.feature.agent.domain.tool.browser.BrowserManager
import com.hulicode.feature.agent.domain.tool.browser.BrowserUserAgentPreset
import com.hulicode.feature.execution.domain.ActiveWorkspacePathSource
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.ExecutionModeStore
import com.hulicode.feature.groupchat.domain.GroupAgentProfile
import com.hulicode.feature.groupchat.domain.GroupSpeakFrequency
import com.hulicode.feature.settings.data.repository.ThemePackRepository
import com.hulicode.feature.workspace.domain.remote.ftp.FtpServerManager
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.agent.domain.session.SessionRepoAutoBinder
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.ProxyType
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionScope
import com.hulicode.feature.backup.data.AutoBackupScheduler
import com.hulicode.feature.backup.data.AutoBackupSettingsRepository
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.editor.data.EditorSettingsRepository
import com.hulicode.feature.editor.domain.model.EditorShortcutBarConfig
import com.hulicode.feature.execution.data.ContainerSettingsRepository
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupReplyMode
import com.hulicode.feature.plugin.data.PluginDevSettingsRepository
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.agent.domain.subagent.SubagentModelTier
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.AppControlActions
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
import com.hulicode.feature.plugin.presentation.PluginGrantsState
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
import com.hulicode.feature.settings.data.repository.ScreenCaptureSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.hulicode.feature.settings.data.repository.SyncSettingsRepository
import com.hulicode.feature.settings.data.repository.FontSettingsRepository
import com.hulicode.feature.settings.data.repository.NavBarStyleRepository
import com.hulicode.feature.settings.domain.model.NavBarStyle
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val navBarStyleSettings: NavBarStyleRepository,
    private val backgroundSettings: BackgroundSettingsRepository,
    private val terminalSettings: TerminalSettingsRepository,
    private val keepaliveSettings: KeepaliveSettingsRepository,
    private val screenOnSettings: ScreenOnSettingsRepository,
    private val screenCaptureSettings: ScreenCaptureSettingsRepository,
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
    private val toolRegistry: dagger.Lazy<ToolRegistry>,
    private val editorSettings: EditorSettingsRepository,
    private val autoBackupSettings: AutoBackupSettingsRepository,
    private val pluginDevSettings: PluginDevSettingsRepository,
    private val groupChatRepository: GroupChatRepository,
    private val agentDefinitionRepository: dagger.Lazy<AgentDefinitionRepository>,
    private val pluginGrants: dagger.Lazy<PluginGrantsState>,
    private val modelActions: AppControlModelActions,
    private val imRemoteActions: AppControlImRemoteActions,
    private val containerBackupActions: AppControlContainerBackupActions,
    private val memoryDefinitionActions: AppControlMemoryDefinitionActions,
    private val groupStorageActions: AppControlGroupStorageActions,
    // 以下全部 Lazy：FTP/浏览器管理器一实例化就有初始化副作用（加载配置、
    // autoStart 时启动服务、注册标签清理），只在对应键/action 被访问时才创建。
    private val executionModeStore: dagger.Lazy<ExecutionModeStore>,
    private val executionBackendRegistry: dagger.Lazy<ExecutionBackendRegistry>,
    private val ftpServerManager: dagger.Lazy<FtpServerManager>,
    private val browserManager: dagger.Lazy<BrowserManager>,
    private val themePackRepository: dagger.Lazy<ThemePackRepository>,
    private val workspacePathSource: dagger.Lazy<ActiveWorkspacePathSource>,
    private val sessionRepoBinder: dagger.Lazy<SessionRepoAutoBinder>
) : AgentTool() {

    override val name = "appControl"
    override val description =
        "控制 HuliCode 软件内的全部设置、当前会话深度思考配置与插件。可列出/读取/修改应用偏好设置（超级岛/流体云与小狐狸悬浮窗、主题外观与主题包槽位、编辑器、终端、语言、日志、网络代理、更新、通知、后台保活、自动备份、AI 群聊与群聊智能体、提示词片段、执行模式/后端、FTP 服务、浏览器 UA、模型默认选择、提供商配置、容器配置、安全与同步等），调整当前聊天会话的思考强度与快速模式，开关技能/工具/子代理，也可搜索/安装/启停/卸载插件。安装插件支持本地 zip 路径、HTTP(S) URL 或插件商店 ID。密钥类只写不回显；系统权限（通知/悬浮窗/流体云提升）只能查看状态、需用户在系统设置授予。另可管理 IM 桥接账号、远程连接档案、容器档案、网络备份目标、记忆、技能与子代理定义、群聊实体，并查询存储占用、Token 用量与日志、清理可再生缓存。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.MODIFY_AGENT_CONFIG)

    /**
     * 写操作全局串行：同批并行/多会话并发时读-改-写（提供商更新、悬浮窗 X/Y、
     * 群聊设置、安装+启用）不得互相覆盖。只读不进锁，避免搜索插件的网络等待堵住写。
     */
    private val writeMutex = Mutex()

    /** 审批阶段已预览的插件包暂存：执行时只装用户看过权限清单的那一份。 */
    private data class ApprovedInstall(
        val token: String,
        val origin: PluginInstallOrigin,
        val manifestId: String,
        val version: String,
        val installedVersion: String?,
        val expiresAtMs: Long
    )

    private val approvedInstalls = java.util.concurrent.ConcurrentHashMap<String, ApprovedInstall>()

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        // 与 execute 一致地规范化 action（trim+小写）：否则 " Set_Setting " 的能力判定
        // 与审批展示会和实际执行不一致。
        return when (args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
            // 本地只读只有 READ_AGENT_CONFIG，权限引擎据此直接放行；
            // 混入 NETWORK_READ 会让全部只读查询都逐次弹窗。
            in AppControlActions.LOCAL_READ -> setOf(ToolCapability.READ_AGENT_CONFIG)
            "fetch_model_config" ->
                setOf(ToolCapability.MODIFY_AGENT_CONFIG, ToolCapability.NETWORK_READ)
            in AppControlActions.NETWORK_READ ->
                setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.NETWORK_READ)
            "install_plugin" -> setOf(ToolCapability.MODIFY_AGENT_CONFIG, ToolCapability.NETWORK_WRITE, ToolCapability.NETWORK_READ)
            else -> setOf(ToolCapability.MODIFY_AGENT_CONFIG)
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作：list_settings=列出全部设置；get_setting=读取一项；set_setting=修改一项；get_session_reasoning=读取会话思考强度；set_session_reasoning=调整会话思考强度；list_providers=列出模型提供商；create_provider=新建提供商；update_provider=修改提供商配置；delete_provider=删除提供商；set_provider_enabled=启停提供商；list_models=列出供应商模型及配置；fetch_model_config=拉取模型配置预览自动填充；add_model=添加模型（自动拉取配置填充）；update_model=修改/重命名模型配置；delete_model=删除模型；list_plugins=列出已安装插件；search_plugins=搜索插件商店；install_plugin=安装插件；set_plugin_enabled=启停插件；uninstall_plugin=卸载插件；list_skills=列出技能；set_skill_enabled=开关技能；list_tools=列出工具；set_tool_enabled=开关工具；list_subagents=列出子代理；set_subagent_enabled=开关子代理；list_permission_rules=只读查看权限规则；list_container_profiles=只读查看容器档案；list_theme_packs=列出已装主题包与各槽位当前选择；list_prompts=列出提示词片段；save_prompt=保存提示词片段覆盖；delete_prompt=删除提示词片段覆盖；list_group_agents=列出群聊智能体；save_group_agent=新建/修改群聊智能体；delete_group_agent=删除群聊智能体；get_session_repo=查看会话绑定的全部仓库（一个对话可绑定多个，主仓库+附加仓库）；set_session_repo=切换主仓库/解除全部绑定（强确认，切换时旧主仓库保留为附加绑定）；list_sessions=列出根会话；rename_session=重命名会话；set_session_pinned=置顶/取消置顶会话；delete_session=删除会话（强确认，不能删当前会话）；set_session_model=切换会话模型（强确认）；set_session_mode=切换会话模式 BUILD/PLAN（AUTO 仅用户手动）；set_session_goal=设定/清除会话目标或改目标状态；list_im_bridges=列出 IM 桥接账号（脱敏）；save_im_bridge=新建/修改 IM 桥接账号（强确认）；delete_im_bridge=删除 IM 桥接账号（强确认）；set_im_bridge_enabled=启停 IM 桥接账号（强确认）；list_remote_connections=列出远程连接档案（脱敏）；save_remote_connection=新建/修改远程连接（强确认）；delete_remote_connection=删除远程连接（强确认）；test_remote_connection=用已存凭证测试远程登录（强确认）；save_container_profile=新建远程 SSH 容器档案/修改已有档案（强确认）；delete_container_profile=删除容器档案记录（强确认，不删 rootfs）；list_backup_targets=列出网络备份目标（脱敏）；save_backup_target=新建/修改备份目标（强确认）；delete_backup_target=删除备份目标（强确认，不删远端文件）；list_memories=列出记忆摘要（memory_name 读单条正文）；save_memory=新建/修改记忆（强确认）；delete_memory=删除记忆（强确认）；save_skill_definition=新建/修改技能定义（强确认）；delete_skill_definition=删除技能定义（强确认）；save_subagent_definition=新建/修改子代理定义（强确认）；delete_subagent_definition=删除子代理定义（强确认）；list_group_chats=列出群聊；save_group_chat=新建/修改群聊（强确认）；delete_group_chat=删除群聊（强确认）；get_storage_usage=查询存储占用；clear_storage_cache=清理可再生缓存（强确认）；get_token_usage=查询 Token 用量；list_logs=列出并读取四类日志尾部（config.source=all/app/ai/crash/jank，lines 行数，file 文件名，query 关键词；应用/AI请求/崩溃/卡顿都可读，脱敏有界）；clear_logs=清空日志（强确认）",
            enum = listOf(
                "list_settings", "get_setting", "set_setting",
                "get_session_reasoning", "set_session_reasoning", "update_provider",
                "list_plugins", "search_plugins", "install_plugin",
                "set_plugin_enabled", "uninstall_plugin",
                "list_providers", "set_provider_enabled",
                "list_skills", "set_skill_enabled",
                "list_tools", "set_tool_enabled",
                "list_subagents", "set_subagent_enabled",
                "list_permission_rules", "list_container_profiles",
                "create_provider", "delete_provider",
                "list_models", "fetch_model_config", "add_model",
                "update_model", "delete_model",
                "list_theme_packs",
                "list_prompts", "save_prompt", "delete_prompt",
                "list_group_agents", "save_group_agent", "delete_group_agent",
                "get_session_repo", "set_session_repo", "list_sessions",
                "rename_session", "set_session_pinned", "delete_session",
                "set_session_model", "set_session_mode", "set_session_goal",
                "list_im_bridges", "save_im_bridge", "delete_im_bridge",
                "set_im_bridge_enabled", "list_remote_connections",
                "save_remote_connection", "delete_remote_connection",
                "test_remote_connection", "save_container_profile",
                "delete_container_profile", "list_backup_targets",
                "save_backup_target", "delete_backup_target",
                "list_memories", "save_memory", "delete_memory",
                "save_skill_definition", "delete_skill_definition",
                "save_subagent_definition", "delete_subagent_definition",
                "list_group_chats", "save_group_chat", "delete_group_chat",
                "get_storage_usage", "clear_storage_cache", "get_token_usage",
                "list_logs", "clear_logs"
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
            description = "设置值（set_setting 用，一律传字符串）：布尔值写 true/false，枚举写大写名称，数字写十进制字符串；密钥类传新值、空串清除，掩码占位 ****** 会被拒绝",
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
            description = "搜索关键词：search_plugins 搜插件商店（可留空列全部）；list_memories 按名称/描述过滤；list_group_chats 按群名/id 过滤；get_storage_usage 可限定分类名；get_token_usage 可传周期 today/last7days/last30days/all；list_logs 为日志尾部关键词过滤",
            required = false
        ),
        "enabled" to ToolParameter(
            name = "enabled",
            type = ParameterType.BOOLEAN,
            description = "启用/停用（set_plugin_enabled / set_provider_enabled / set_skill_enabled / set_tool_enabled / set_subagent_enabled / set_im_bridge_enabled）或安装后是否启用（install_plugin，默认 true）",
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
            description = "作用域（set_skill_enabled / set_tool_enabled / set_subagent_enabled / list_memories / save_memory / delete_memory / save_skill_definition / delete_skill_definition / save_subagent_definition / delete_subagent_definition 用，参数名沿用 skill_scope）：global=全局，project=当前工作区；同名跨作用域时必须传对作用域，省略按 global（list_memories 省略列双作用域）",
            enum = listOf("global", "project"),
            required = false
        ),
        "tool_name" to ToolParameter(
            name = "tool_name",
            type = ParameterType.STRING,
            description = "工具名（list_tools 返回；set_tool_enabled 时必填）",
            required = false
        ),
        "subagent_name" to ToolParameter(
            name = "subagent_name",
            type = ParameterType.STRING,
            description = "子代理名（list_subagents 返回；set_subagent_enabled 时必填）",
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
            description = "模型提供商 ID（set_provider_enabled / update_provider / delete_provider 用，create_provider 可省略自动生成；set_session_model 必填且须与 model_id 成对传）",
            required = false
        ),
        "config" to ToolParameter(
            name = "config",
            type = ParameterType.STRING,
            description = "配置 JSON 字符串（update_provider / create_provider 用供应商字段，含 apiKeys 多 Key 数组（字符串或 {value,weight,baseUrl} 对象，只写不回显）、sortOrder、vendorProfileId、代理/customHeaders/scriptParams 等；save_group_agent 用智能体字段 id/name/avatar/description/systemPrompt/providerId/model/skills/enabled/proactive/speakFrequency/colorArgb；add_model / update_model 用模型字段 displayName/contextTokens/inputTokens/outputTokens/supportsVision/supportsTools/supportsReasoning/supportsImageOutput/reasoningLevels/reasoningCanDisable/inputCostUsdPerM/outputCostUsdPerM/setAsDefault/setAsSelected 等，省略则自动填充；如 \"{\\\"name\\\":\\\"...\\\",\\\"type\\\":\\\"OPENAI\\\",\\\"baseUrl\\\":\\\"https://...\\\",\\\"defaultModel\\\":\\\"...\\\"}\"；直接传 JSON 对象也可。create_provider 必填 name/type/baseUrl；apiKey/apiKeys 可传新 Key，不回显，掩码占位会被拒绝；未知字段会被拒绝）；实体类 action 同样用 config 传字段：save_im_bridge 用 kind/label/enabled/sessionId/sessionTitle 与各通道凭证字段；save_remote_connection 用 name/host/port/username/protocol/authType/password/token/privateKeyPath/passphrase；save_container_profile 用 name/mode/runtime/shellPath/extraBindings/extraArgs/env/connectionId/remoteWorkspacePath/setAsDefault；save_backup_target 用 name/type/endpoint/basePath/username/password/accessKey/secretKey/sessionToken/bucket/region/pathStyle；save_memory 用 name/description/content；save_skill_definition 用 name/description/instructions/requiredTools；save_subagent_definition 用 name/description/prompt/providerId/model/reasoningEffort/mode/allowedTools/disallowedTools/inject；save_group_chat 用 name/avatar/colorArgb/commanderId/memberIds/addMemberIds/removeMemberIds/announcement/rules；clear_storage_cache 用 kinds 数组；get_token_usage 用 period/providerId/model/kind/status/limit/includeTrend；list_logs/clear_logs 用 source/lines/file。密钥类字段只写不回显、掩码占位会被拒绝，不改密钥就不要给该字段",
            required = false
        ),
        "model_id" to ToolParameter(
            name = "model_id",
            type = ParameterType.STRING,
            description = "模型 ID（list_models 可省略；fetch_model_config / add_model / update_model / delete_model 必填，须同时传 provider_id；set_session_model 必填且须与 provider_id 成对传）",
            required = false
        ),
        "new_model_id" to ToolParameter(
            name = "new_model_id",
            type = ParameterType.STRING,
            description = "重命名后的模型 ID（update_model 用，省略则不改名）",
            required = false
        ),
        "auto_fetch" to ToolParameter(
            name = "auto_fetch",
            type = ParameterType.BOOLEAN,
            description = "add_model/update_model 是否先向供应商拉取模型配置自动填充（add 默认 true，update 默认 false）；config 显式字段优先",
            required = false
        ),
        "session_id" to ToolParameter(
            name = "session_id",
            type = ParameterType.STRING,
            description = "会话 ID（get/set_session_reasoning、get/set_session_repo、rename_session、set_session_pinned、delete_session、set_session_model、set_session_mode、set_session_goal 用；省略时作用于当前聊天会话，仓库绑定自动归到根会话；delete_session 不能删当前会话）",
            required = false
        ),
        "effort" to ToolParameter(
            name = "effort",
            type = ParameterType.STRING,
            description = "思考强度（set_session_reasoning 用）：none/minimal/low/medium/high/xhigh/max；none 为关闭深度思考；与 fast_mode 至少传一个",
            required = false
        ),
        "fast_mode" to ToolParameter(
            name = "fast_mode",
            type = ParameterType.BOOLEAN,
            description = "会话快速模式（set_session_reasoning 用，可选）：true 开启（OpenAI service_tier=fast，可能更快也更贵）；省略不改，可只传 fast_mode 不传 effort",
            required = false
        ),
        "repo_path" to ToolParameter(
            name = "repo_path",
            type = ParameterType.STRING,
            description = "要绑定到会话的本地仓库目录路径（set_session_repo 用，与 unbind=true 恰好传一个）；传本地目录路径，不要传 https:// 等远程地址，远程仓库请先克隆到本地目录再绑路径",
            required = false
        ),
        "unbind" to ToolParameter(
            name = "unbind",
            type = ParameterType.BOOLEAN,
            description = "解除会话仓库绑定（set_session_repo 用，true 时与 repo_path 恰好传一个；只解除绑定，不删除仓库文件）",
            required = false
        ),
        "title" to ToolParameter(
            name = "title",
            type = ParameterType.STRING,
            description = "会话新标题（rename_session 必填，非空且不超过 200 字）",
            required = false
        ),
        "pinned" to ToolParameter(
            name = "pinned",
            type = ParameterType.BOOLEAN,
            description = "是否置顶（set_session_pinned 必填：true 置顶，false 取消置顶）",
            required = false
        ),
        "mode" to ToolParameter(
            name = "mode",
            type = ParameterType.STRING,
            description = "会话模式（set_session_mode 必填）：BUILD=正常模式，PLAN=计划只读模式；AUTO 仅用户手动切换，AI 不能设置",
            enum = listOf("BUILD", "PLAN"),
            required = false
        ),
        "goal" to ToolParameter(
            name = "goal",
            type = ParameterType.STRING,
            description = "会话目标文本（set_session_goal 用，与 goal_status 至少传一个；非空设定/覆盖目标并置为 ACTIVE，空串清除目标）",
            required = false
        ),
        "goal_status" to ToolParameter(
            name = "goal_status",
            type = ParameterType.STRING,
            description = "会话目标状态（set_session_goal 用，与 goal 至少传一个）：ACTIVE/PAUSED/COMPLETED/BLOCKED/EXHAUSTED",
            required = false
        ),
        "prompt_number" to ToolParameter(
            name = "prompt_number",
            type = ParameterType.INTEGER,
            description = "提示词片段编号 0-99（save_prompt / delete_prompt 用，list_prompts 返回；编号决定注入顺序）",
            required = false
        ),
        "prompt_title" to ToolParameter(
            name = "prompt_title",
            type = ParameterType.STRING,
            description = "提示词片段标题（save_prompt 用，省略沿用现有标题或默认 fragment）",
            required = false
        ),
        "prompt_content" to ToolParameter(
            name = "prompt_content",
            type = ParameterType.STRING,
            description = "提示词片段完整正文（save_prompt 必填，覆盖该编号当前生效内容；开头 <!-- 摘要 --> 注释为列表摘要）",
            required = false
        ),
        "prompt_scope" to ToolParameter(
            name = "prompt_scope",
            type = ParameterType.STRING,
            description = "提示词写入层（save_prompt 用）：global=全局，project=当前工作区；省略写到当前生效的可写层、无则有工作区写项目层否则全局层",
            enum = listOf("global", "project"),
            required = false
        ),
        "agent_id" to ToolParameter(
            name = "agent_id",
            type = ParameterType.STRING,
            description = "群聊智能体 ID（delete_group_agent 必填；save_group_agent 改现有智能体时也可放 config.id，省略新建）",
            required = false
        ),
        "entity_id" to ToolParameter(
            name = "entity_id",
            type = ParameterType.STRING,
            description = "实体 ID（IM 桥接账号/远程连接/容器档案/备份目标/群聊的 save 改现有、delete、set_im_bridge_enabled、test_remote_connection、list_group_chats 查单个时用，先用对应 list 动作确认；save 省略则新建，也可放 config.id，两者冲突会被拒绝）",
            required = false
        ),
        "memory_name" to ToolParameter(
            name = "memory_name",
            type = ParameterType.STRING,
            description = "记忆名称（list_memories 传它读单条正文；save_memory 改现有/rename、delete_memory 必填，配合 skill_scope）",
            required = false
        ),
        "limit" to ToolParameter(
            name = "limit",
            type = ParameterType.INTEGER,
            description = "list_memories 返回条数上限（默认 50，最大 200，配合 offset 分页）",
            required = false
        ),
        "offset" to ToolParameter(
            name = "offset",
            type = ParameterType.INTEGER,
            description = "list_memories 分页偏移（默认 0）",
            required = false
        )
    )

    override suspend fun buildPermissionRequestAsync(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val base = buildPermissionRequest(callId, args, argsPreview)
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        val extra = try {
            sensitiveChangeDetail(args)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // 强确认详情生成失败绝不降级为普通确认（fail-open 盲批）：
            // 写操作一律按敏感变更处理并明示详情读取失败，须在 App 内核对参数。
            if (action == null || action in AppControlActions.READ_ONLY) return base
            return base.copy(
                title = "⚠ 敏感变更确认",
                details = base.details +
                    "\n\n⚠ 敏感变更详情读取失败（${e.javaClass.simpleName}），" +
                    "已按敏感变更处理：请在 App 内核对参数预览后再决定，不要在通知栏/桥接批准。",
                requiresInAppConfirmation = true
            )
        } ?: return base
        return base.copy(
            title = "⚠ 敏感变更确认",
            summary = base.summary,
            details = base.details + "\n\n" + extra,
            requiresInAppConfirmation = true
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
                val newRaw = (args["value"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (!isSensitiveSettingChange(key, newRaw)) return null
                // URL 型密钥（webhook/插件源）只报 scheme://host，路径/查询串即令牌不展示；
                // 此前整值掩码，用户看不到改到哪个 host（盲批）。
                val old = when (key) {
                    "push.webhookurl" -> hostOnlyUrl(pushNotificationSettings.config.first().webhookUrl)
                    "plugins.customindexurls" -> pluginIndexSourceRepository.customIndexUrls.first()
                        .joinToString(", ") { hostOnlyUrl(it) }.ifBlank { "（未设置）" }
                    "container.activeprofileid", "container.defaultcontainerid" -> {
                        val currentId = settingsSnapshot()[key]
                            ?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                        containerProfileLabel(currentId)
                    }
                    // 快照键为 screenCapture.blocked（驼峰），小写 key 查不到，单独取旧值。
                    "screencapture.blocked" -> screenCaptureSettings.snapshot().toString()
                    else -> settingsSnapshot()[key]?.let { displaySettingValue(key, it) }
                        ?: "（未设置）"
                }
                val new = when {
                    key == "push.webhookurl" ->
                        if (newRaw.isBlank()) "（清空）" else hostOnlyUrl(newRaw) + "（路径/令牌已隐藏）"
                    key == "plugins.customindexurls" -> newRaw.split(',', '\n')
                        .map { it.trim() }.filter { it.isNotEmpty() }
                        .joinToString(", ") { hostOnlyUrl(it) }
                        .ifBlank { "（清空）" } + "（路径/查询串已隐藏）"
                    key == "container.activeprofileid" || key == "container.defaultcontainerid" ->
                        containerProfileLabel(newRaw.trim())
                    isMaskedSettingKey(key) ->
                        if (newRaw.isBlank()) "（清空）" else "••••（新密钥）"
                    else -> displaySafeValue(newRaw)
                }
                buildString {
                    append("⚠ 敏感设置变更\n键：$key\n当前值：$old\n新值：$new")
                    // 超级岛/实时通知/悬浮窗三者区分：开关写成功不等于能显示。
                    when {
                        key == "superisland.enabled" || key == "general.superislandenabled" -> {
                            append(
                                "\n通知权限：${if (notificationsGranted()) "已授予" else "未授予（系统会静默丢弃）"}" +
                                    "\n流体云/实时更新提升权限（Android 16+）：${if (canPostPromotedNotifications()) "已授予" else "未授予/不适用"}" +
                                    "\n实时通知开关 notifications.live 当前：${liveNotificationSettings.snapshot()}（与超级岛开关相互独立）"
                            )
                        }
                        key == "notifications.live" -> append(
                            "\n超级岛开关 superIsland.enabled 当前：" +
                                "${generalSettings.superIslandEnabledSnapshot()}（与实时通知开关相互独立）" +
                                "\n通知权限：${if (notificationsGranted()) "已授予" else "未授予"}"
                        )
                        key.startsWith("floatingwindow.") -> append(
                            "\n悬浮窗权限：${if (Settings.canDrawOverlays(context)) "已授予" else "未授予（浮窗不会出现）"}" +
                                "\n悬浮窗开关当前：${generalSettings.floatingWindowSettingsFlow.first().enabled}"
                        )
                        key == "notifications.approval" || key == "push.notifyonapproval" ->
                            append("\n关闭后 AI 等待审批时不再发通知提醒，可能长时间挂起无人处理。")
                        key == "general.goalpromode" ->
                            append("\n目标 Pro 模式开启后，目标运行遇错将自动重试直到完成或手动停止（受 goal 预算上限约束）。")
                        key == "execution.mode" || key == "execution.activebackendid" ->
                            append("\n切换执行后端后，后续命令与文件读写将走新后端（远程 SSH 需已配置远程容器档案与连接）。")
                        key == "ftp.anonymous" && newRaw.trim().lowercase() in setOf("true", "1", "yes", "on") ->
                            append("\n开启匿名后，同一局域网内任何人无需口令即可访问 FTP 共享目录。")
                        key == "ftp.autostart" && newRaw.trim().lowercase() in setOf("true", "1", "yes", "on") ->
                            append("\n开启后每次打开软件都会自动启动 FTP 服务并监听局域网端口。")
                        key.startsWith("themepack.") ->
                            append("\n主题包来自已安装插件，应用后对应槽位（应用/图标/编辑器/终端/背景）外观立即切换；写 builtin 恢复内置。")
                    }
                    append("\n确认后立即持久化生效。")
                }
            }
            "update_provider" -> {
                val id = args.stringArg("provider_id") ?: return null
                val obj = args.configObject() ?: return null
                val sensitiveFields = obj.keys.filter { it in SENSITIVE_PROVIDER_FIELDS }
                if (sensitiveFields.isEmpty()) return null
                val provider = providerRepository.getProviderById(id)
                val lines = sensitiveFields.map { field ->
                    val newRaw = obj[field]?.jsonPrimitive?.contentOrNull ?: obj[field].toString()
                    val new = when {
                        // 多 Key 只报数量，Key 值永不进审批详情/回执。
                        field == "apiKeys" ->
                            "••••（新多 Key 共 ${(obj[field] as? JsonArray)?.size ?: 0} 条）"
                        field in SECRET_PROVIDER_FIELDS ->
                            if (newRaw.isBlank()) "（清空）" else "••••（新密钥）"
                        // customHeaders/scriptParams：敏感键名的值掩码，其余值脱敏展示。
                        // 此前只报键名，用户看不到 header 指向/参数内容（盲批）。
                        field == "customHeaders" || field == "scriptParams" -> {
                            val parsed = (obj[field] as? JsonObject) ?: runCatching {
                                Json.parseToJsonElement(newRaw).jsonObject
                            }.getOrNull()
                            val map = parsed?.mapValues { (_, v) ->
                                (v as? JsonPrimitive)?.contentOrNull.orEmpty()
                            }.orEmpty()
                            displayStringMap(map)
                        }
                        else -> displaySafeValue(newRaw)
                    }
                    val old = when (field) {
                        "baseUrl" -> displaySafeValue(provider?.baseUrl.orEmpty())
                        "apiKey" -> if (provider?.hasUsableApiKey == true) "••••（已设置）" else "（未设置）"
                        "apiKeys" -> "••••（现多 Key 共 ${provider?.apiKeys?.size ?: 0} 条）"
                        "vendorProfileId" -> provider?.vendorProfileId.orEmpty().ifBlank { "（未设置）" }
                        "sortOrder" -> provider?.sortOrder?.toString().orEmpty()
                        "proxyHost" -> displaySafeValue(provider?.proxyHost.orEmpty())
                        "proxyPort" -> provider?.proxyPort?.toString().orEmpty()
                        "proxyUsername" -> maskAccountName(provider?.proxyUsername.orEmpty())
                        "proxyPassword" -> if (provider?.proxyPassword.isNullOrBlank()) "（未设置）" else "••••（已设置）"
                        "dashboardScriptPath" -> provider?.dashboardScriptPath.orEmpty()
                        "customHeaders" -> displayStringMap(provider?.customHeaders.orEmpty())
                        "scriptParams" -> displayStringMap(provider?.scriptParams.orEmpty())
                        "isEnabled" -> provider?.isEnabled?.toString().orEmpty()
                        "type" -> provider?.type?.name.orEmpty()
                        "defaultModel" -> provider?.defaultModel.orEmpty()
                        "selectedModel" -> provider?.selectedModel.orEmpty()
                        "models" -> provider?.models?.joinToString(", ").orEmpty()
                        "multiKeyEnabled" -> provider?.multiKeyEnabled?.toString().orEmpty()
                        "useFullUrl" -> provider?.useFullUrl?.toString().orEmpty()
                        "useResponseApi" -> provider?.useResponseApi?.toString().orEmpty()
                        "useResponseWebSocket" -> provider?.useResponseWebSocket?.toString().orEmpty()
                        "proxyEnabled" -> provider?.proxyEnabled?.toString().orEmpty()
                        "proxyType" -> provider?.proxyType?.name.orEmpty()
                        else -> ""
                    }
                    "$field：$old → $new"
                }
                "⚠ 提供商敏感配置变更（${provider?.name ?: id}）\n" + lines.joinToString("\n") +
                    "\n改端点/密钥会让后续请求（含对话内容）发往新地址。"
            }
            "install_plugin" -> {
                // 审批阶段先下载/读取并预览插件包，把清单权限与来源展示给用户，
                // 执行时只装这份已预览的暂存包（见 installPlugin），防审批后换包。
                prepareInstallPreview(args)
            }
            "uninstall_plugin" -> {
                val id = args.stringArg("plugin_id").orEmpty()
                pluginManager.ensureLoaded()
                val plugin = pluginManager.plugins.value.firstOrNull { it.id == id }
                "⚠ 卸载插件 ${plugin?.manifest?.name?.resolve(Locale.getDefault().toLanguageTag()) ?: id}" +
                    "（$id，版本 ${plugin?.record?.version ?: "未知"}，来源 ${plugin?.record?.origin ?: "未知"}，" +
                    "当前${if (plugin?.record?.enabled == true) "已启用" else "未启用"}，含其数据，不可恢复）"
            }
            "set_plugin_enabled" ->
                if (args.boolArg("enabled") == true) {
                    val id = args.stringArg("plugin_id").orEmpty()
                    pluginManager.ensureLoaded()
                    val plugin = pluginManager.plugins.value.firstOrNull { it.id == id }
                    "⚠ 启用插件 ${plugin?.manifest?.name?.resolve(Locale.getDefault().toLanguageTag()) ?: id}" +
                        "（$id，版本 ${plugin?.record?.version ?: "未知"}，来源 ${plugin?.record?.origin ?: "未知"}，" +
                        "状态 ${plugin?.status?.name ?: "未知"}）后其代码将运行\n" +
                        (plugin?.manifest?.let { "贡献：${pluginContributionSummary(it)}" } ?: "清单不可读")
                } else {
                    null
                }
            "set_tool_enabled" ->
                if (args.boolArg("enabled") == true) {
                    "⚠ 重新开启工具 ${args.stringArg("tool_name").orEmpty()}（作用域 ${args.stringArg("skill_scope") ?: "global"}）"
                } else {
                    null
                }
            "set_skill_enabled" ->
                if (args.boolArg("enabled") == true) {
                    val name = args.stringArg("skill_name").orEmpty()
                    val scope = args.stringArg("skill_scope") ?: "global"
                    val entry = skillRepository.get().listAllSkillsByScope().firstOrNull {
                        it.skill.name.equals(name, ignoreCase = true) &&
                            it.scope.name.equals(scope, ignoreCase = true)
                    }
                    "⚠ 开启技能 ${entry?.skill?.name ?: name}（作用域 $scope）后，其指令将注入 AI 上下文" +
                        (entry?.skill?.description?.takeIf { it.isNotBlank() }
                            ?.let { "\n说明：${displaySafeValue(it, 200)}" } ?: "")
                } else {
                    null
                }
            "add_model", "update_model", "delete_model" -> {
                val providerId = args.stringArg("provider_id").orEmpty()
                val provider = providerRepository.getProviderById(providerId)
                "⚠ 模型配置变更（${displaySafeValue(provider?.name ?: providerId, 80)} / ${displaySafeValue(args.stringArg("model_id").orEmpty(), 120)}" +
                    (args.stringArg("new_model_id")?.let { " → ${displaySafeValue(it, 120)}" } ?: "") + "）\n" +
                    "端点：${displaySafeValue(provider?.baseUrl.orEmpty())}\n" +
                    "API Key：${if (provider?.hasUsableApiKey == true) "••••（已设置）" else "（未设置）"}" +
                    (args.configObject()?.takeIf { it.isNotEmpty() }
                        ?.let { obj -> "\n配置：" + obj.entries.joinToString(", ") { (k, v) -> "$k=${displaySafeValue(v.toString(), 80)}" } }
                        ?: "\n配置：自动拉取填充")
            }
            "set_provider_enabled" ->
                if (args.boolArg("enabled") == true) {
                    val id = args.stringArg("provider_id").orEmpty()
                    val provider = providerRepository.getProviderById(id)
                    "⚠ 启用模型提供商 ${provider?.name ?: id}（$id）\n" +
                        "端点：${displaySafeValue(provider?.baseUrl.orEmpty())}\n" +
                        "API Key：${if (provider?.hasUsableApiKey == true) "••••（已设置）" else "（未设置）"}\n" +
                        "启用后后续请求（含对话内容）可能发往该端点。"
                } else {
                    null
                }
            "set_subagent_enabled" ->
                if (args.boolArg("enabled") == true) {
                    "⚠ 重新开启子代理 ${args.stringArg("subagent_name").orEmpty()}（作用域 ${args.stringArg("skill_scope") ?: "global"}），其定义提示词与工具集将可被派发"
                } else {
                    null
                }
            "create_provider" -> {
                val obj = args.configObject() ?: return null
                val baseUrl = obj["baseUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val hasKey = !obj["apiKey"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
                val apiKeysCount = (obj["apiKeys"] as? JsonArray)?.size ?: 0
                val models = (obj["models"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val headerKeys = (obj["customHeaders"] as? JsonObject)?.keys.orEmpty()
                val proxyHost = obj["proxyHost"]?.jsonPrimitive?.contentOrNull.orEmpty()
                "⚠ 新建模型提供商\n名称：${obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()}\n" +
                    "ID：${args.stringArg("provider_id") ?: obj["id"]?.jsonPrimitive?.contentOrNull ?: "（自动生成）"}\n" +
                    "类型：${obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()}\n" +
                    "端点：${displaySafeValue(baseUrl)}\nAPI Key：${if (hasKey) "••••（新密钥）" else "（未设置）"}" +
                    (if (apiKeysCount > 0) "，多 Key 共 $apiKeysCount 条（值不展示）" else "") + "\n" +
                    "启用：${obj["isEnabled"]?.jsonPrimitive?.contentOrNull ?: "true"}" +
                    (if (models.isEmpty()) "" else "\n模型：${models.joinToString(", ")}") +
                    (if (proxyHost.isBlank()) "" else "\n代理：${displaySafeValue(proxyHost)}:${obj["proxyPort"]?.jsonPrimitive?.contentOrNull.orEmpty()}") +
                    (if (headerKeys.isEmpty()) "" else "\n自定义请求头键：${headerKeys.joinToString(", ")}（值不展示）") +
                    "\n后续请求（含对话内容）可能发往该端点。"
            }
            "delete_provider" -> {
                val id = args.stringArg("provider_id") ?: return null
                val provider = providerRepository.getProviderById(id)
                val refs = providerReferenceLabels(id)
                "⚠ 删除模型提供商 ${provider?.name ?: id}（含其 API Key 与模型列表，不可恢复）" +
                    if (refs.isEmpty()) "" else "\n将一并清除引用：${refs.joinToString("、")}"
            }
            "save_prompt" -> {
                val number = args.intArg("prompt_number")
                val content = (args["prompt_content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val existing = number?.let {
                    withContext(Dispatchers.IO) {
                        promptFragmentCatalog.fragment(it, workspacePathSource.get().currentPath())
                    }
                }
                "⚠ 保存提示词片段（编号 ${number ?: "缺失"}，作用域 ${args.stringArg("prompt_scope") ?: "当前生效层"}）\n" +
                    "标题：${args.stringArg("prompt_title") ?: existing?.title ?: "fragment"}\n" +
                    "当前来源：${existing?.source?.name ?: "（新建）"}，新正文 ${content.length} 字符\n" +
                    "正文摘要：${displaySafeValue(content.replace('\n', ' '), 200)}\n" +
                    "保存后该片段将注入后续会话的系统提示词；同编号其它可写层覆盖会被清掉。"
            }
            "delete_prompt" -> {
                val number = args.intArg("prompt_number")
                val existing = number?.let {
                    withContext(Dispatchers.IO) {
                        promptFragmentCatalog.fragment(it, workspacePathSource.get().currentPath())
                    }
                }
                "⚠ 删除提示词片段覆盖（编号 ${number ?: "缺失"}，标题 ${existing?.title ?: "未知"}，" +
                    "来源 ${existing?.source?.name ?: "未知"}）；删后回退到下一层（本地/内置）内容。"
            }
            "save_group_agent" -> {
                val obj = args.configObject()
                val id = args.stringArg("agent_id") ?: obj?.get("id")?.jsonPrimitive?.contentOrNull
                groupChatRepository.ensureLoaded()
                val existing = id?.let { aid ->
                    groupChatRepository.snapshot.value.agents.firstOrNull { it.id == aid }
                }
                val systemPrompt = obj?.get("systemPrompt")?.jsonPrimitive?.contentOrNull
                "⚠ ${if (existing == null) "新建" else "修改"}群聊智能体 " +
                    "${obj?.get("name")?.jsonPrimitive?.contentOrNull ?: existing?.name ?: "（未命名）"}" +
                    "（${existing?.id ?: id ?: "自动生成 ID"}${if (existing?.builtin == true) "，内置" else ""}）\n" +
                    "模型：${obj?.get("providerId")?.jsonPrimitive?.contentOrNull ?: existing?.providerId ?: "跟随默认"}" +
                    " / ${obj?.get("model")?.jsonPrimitive?.contentOrNull ?: existing?.model ?: "-"}\n" +
                    if (systemPrompt != null) {
                        "系统提示词（${systemPrompt.length} 字符）摘要：${displaySafeValue(systemPrompt.replace('\n', ' '), 200)}"
                    } else {
                        "系统提示词：不改（现 ${existing?.systemPrompt?.length ?: 0} 字符）"
                    }
            }
            "delete_group_agent" -> {
                val id = args.stringArg("agent_id") ?: args.configObject()
                    ?.get("id")?.jsonPrimitive?.contentOrNull
                groupChatRepository.ensureLoaded()
                val snapshot = groupChatRepository.snapshot.value
                val existing = snapshot.agents.firstOrNull { it.id == id }
                val memberGroups = snapshot.groups.count { id != null && id in it.memberIds }
                "⚠ 删除群聊智能体 ${existing?.name ?: id ?: "（缺失 ID）"}（${id ?: "-"}，" +
                    "${if (existing?.builtin == true) "内置，删除将被拒绝" else "非内置"}，" +
                    "现为 $memberGroups 个群的成员，删除后一并移出这些群，不可恢复）"
            }
            "set_session_repo" -> {
                val sid = resolveSessionId(args)
                val info = sessionRepoBinder.get().sessionRepoInfo(sid)
                val unbind = args.boolArg("unbind") == true
                val repoPath = args.stringArg("repo_path")?.trim()
                val oldName = info?.repoPath?.let { repoDisplayName(it) } ?: "（未绑定）"
                val newName = when {
                    unbind -> "（解除绑定）"
                    repoPath != null -> repoDisplayName(repoPath)
                    else -> "（未指定 repo_path / unbind，执行将被拒绝）"
                }
                buildString {
                    append("⚠ 切换会话绑定仓库\n")
                    append("会话：${info?.title ?: "（未找到）"}（${info?.sessionId ?: sid}）\n")
                    append("当前仓库：$oldName\n新仓库：$newName")
                    if (!unbind && repoPath != null) {
                        append("\n新仓库路径：${displaySafeValue(repoPath)}")
                    }
                    if ((info?.sharedCount ?: 0) > 0) {
                        append("\n当前仓库另有 ${info?.sharedCount} 个会话共享，切换只影响本会话的绑定。")
                    }
                    append("\n只改本会话的仓库绑定指向，不删除任何文件、不修改仓库 remote；")
                    append("确认后本会话后续的 Git 与文件操作将以新仓库为准。")
                }
            }
            "delete_session" -> {
                val sid = resolveSessionId(args)
                val session = sessionUseCase.getSessionById(sid)
                buildString {
                    append("⚠ 删除会话（不可恢复）\n")
                    append("会话：${session?.title ?: "（未找到）"}（$sid）")
                    if (session != null) {
                        append("\n模式：${session.mode.name}，绑定仓库：")
                        append(session.repoPath?.let { repoDisplayName(it) } ?: "（未绑定）")
                    }
                    append("\n该会话的消息记录与其子代理会话将一并删除，不可恢复；绑定的仓库文件不删除。")
                    if (sid == sessionUseCase.currentSessionId) {
                        append("\n注意：这是当前会话，执行将被拒绝，请先切到其他会话。")
                    }
                }
            }
            "set_session_model" -> {
                val sid = resolveSessionId(args)
                val session = sessionUseCase.getSessionById(sid)
                val providerId = args.stringArg("provider_id")?.trim().orEmpty()
                val modelId = args.stringArg("model_id")?.trim().orEmpty()
                val provider = providerId.takeIf { it.isNotBlank() }
                    ?.let { providerRepository.getProviderById(it) }
                buildString {
                    append("⚠ 切换会话模型\n")
                    append("会话：${session?.title ?: "（未找到）"}（$sid）\n")
                    append("当前模型：${session?.providerId ?: "（未设置）"} / ${session?.model ?: "（未设置）"}\n")
                    append("新模型：${provider?.name ?: providerId.ifBlank { "（缺失 provider_id）" }}")
                    append("（${providerId.ifBlank { "-" }}）/ ${modelId.ifBlank { "（缺失 model_id）" }}")
                    if (provider != null) {
                        append("\n端点：${displaySafeValue(provider.baseUrl)}")
                        append("\nAPI Key：${if (provider.hasUsableApiKey) "••••（已设置）" else "（未设置）"}")
                    } else if (providerId.isNotBlank()) {
                        append("\n注意：未找到该提供商，执行将被拒绝。")
                    }
                    append("\n确认后本会话后续请求（含对话内容）将发往该提供商端点并按其计费。")
                }
            }
            // 实体类写操作（IM/远程/容器/备份/记忆/定义/群聊/缓存/日志）：
            // 强确认详情由各 handler 生成，写 action 恒非空、只读恒 null。
            else -> imRemoteActions.sensitiveDetail(action.orEmpty(), args)
                ?: containerBackupActions.sensitiveDetail(action.orEmpty(), args)
                ?: memoryDefinitionActions.sensitiveDetail(action.orEmpty(), args)
                ?: groupStorageActions.sensitiveDetail(action.orEmpty(), args)
        }
    }

    /** URL 只报 scheme://host[:port]：webhook/插件源的路径与查询串常即令牌。 */
    private fun hostOnlyUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "（未设置）"
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
        if (uri == null || uri.host.isNullOrBlank()) return "••••（地址已隐藏）"
        return buildString {
            append(uri.scheme ?: "https").append("://").append(uri.host)
            if (uri.port > 0) append(":").append(uri.port)
        }
    }

    /** 账号名/邮箱掩码：保留首字符与域名，够用户辨认、不明文外发。 */
    private fun maskAccountName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "（未设置）"
        val at = trimmed.indexOf('@')
        return if (at > 0) {
            trimmed.first() + "***" + trimmed.substring(at)
        } else {
            trimmed.first() + "***"
        }
    }

    /**
     * customHeaders/scriptParams 对照展示：敏感键名（Authorization/token/key 等）
     * 的值只报掩码与长度，其余值脱敏后展示——只报键名等于盲批。
     */
    private fun displayStringMap(map: Map<String, String>): String {
        if (map.isEmpty()) return "（空）"
        return map.entries.take(12).joinToString("; ") { (key, value) ->
            val sensitive = Regex(
                "(?i)(authorization|cookie|token|secret|password|passwd|api[_-]?key|auth|credential|bearer|session)"
            ).containsMatchIn(key)
            if (sensitive) {
                "$key=••••（${value.length} 字符）"
            } else {
                "$key=${displaySafeValue(value, 80)}"
            }
        } + if (map.size > 12) " …共 ${map.size} 项" else ""
    }

    /** 容器档案展示名：只报 ID 用户无法判断切到哪个环境。 */
    private suspend fun containerProfileLabel(id: String): String {
        if (id.isBlank()) return "（未设置）"
        val profile = containerSettings.customProfilesFlow.first()
            .firstOrNull { it.id == id } ?: return "$id（档案不存在）"
        return "${profile.name}（$id，${profile.mode.name}/${profile.runtime.name}" +
            "${if (profile.isBuiltin) "，内置" else ""}，env 键 ${profile.env.keys.joinToString(",").ifBlank { "无" }}" +
            "，额外绑定 ${profile.extraBindings.size} 项，额外参数 ${profile.extraArgs.size} 项）"
    }

    /** 插件清单贡献摘要：审批时看得见它将获得哪些能力面。 */
    private fun pluginContributionSummary(
        manifest: com.hulicode.feature.plugin.domain.PluginManifest
    ): String {
        val parts = mutableListOf<String>()
        fun add(label: String, count: Int) {
            if (count > 0) parts += "$label×$count"
        }
        add("技能", manifest.skills.size)
        add("子代理", manifest.agents.size)
        add("AI工具", manifest.tools.size)
        add("工作区工具", manifest.workspaceTools.size)
        add("hooks", manifest.hooks.size)
        add("MCP", manifest.mcp.size)
        add("页面", manifest.uiEntries.size)
        add("执行后端", manifest.executionBackends.size)
        add("工作流", manifest.workflows.size)
        add("外部会话源", manifest.sessions.size)
        add("主题", manifest.themes.size)
        if (manifest.runtime != null) parts += "运行时代码"
        if (manifest.shizuku != null) parts += "Shizuku"
        if (manifest.overlay != null) parts += "系统浮层"
        if (manifest.backup != null) parts += "备份扩展"
        if (manifest.modelAccess != null) parts += "模型句柄"
        if (manifest.configPage != null) parts += "配置页"
        return parts.joinToString("、").ifBlank { "无声明贡献" }
    }

    /** 安装参数指纹：审批暂存与执行必须同源同参，换参即失效。 */
    private fun installFingerprint(args: Map<String, JsonElement>): String = listOf(
        args.stringArg("plugin_path").orEmpty(),
        args.stringArg("plugin_url").orEmpty(),
        args.stringArg("plugin_id").orEmpty(),
        (args.boolArg("enabled") ?: true).toString()
    ).joinToString("\u0000")

    /**
     * 审批阶段预览插件包并暂存：展示名称/版本/发布者/仓库/来源/贡献面，
     * 执行时只装这份暂存包。预览失败也返回强确认详情（不降级、不盲批），
     * 用户批准后执行会因无暂存而明确报错。
     */
    private suspend fun prepareInstallPreview(args: Map<String, JsonElement>): String {
        val pluginPath = args.stringArg("plugin_path")?.trim().orEmpty()
        val pluginUrl = args.stringArg("plugin_url")?.trim().orEmpty()
        val pluginId = args.stringArg("plugin_id")?.trim().orEmpty()
        val enable = args.boolArg("enabled") ?: true
        if (listOf(pluginPath, pluginUrl, pluginId).all { it.isBlank() }) {
            return "⚠ 安装插件参数不完整（缺 plugin_id/plugin_path/plugin_url），执行将报错。"
        }
        val origin: PluginInstallOrigin
        val sourceLabel: String
        val previewResult: PluginPreviewResult
        try {
            if (pluginPath.isNotBlank()) {
                val bytes = fileAccess.readBytes(pluginPath, MAX_PLUGIN_BYTES)
                previewResult = ByteArrayInputStream(bytes).use { pluginManager.preview(it) }
                origin = PluginInstallOrigin(kind = PluginInstallOrigin.KIND_LOCAL, sourceName = "AI 本地安装")
                sourceLabel = "本地文件 $pluginPath"
            } else if (pluginUrl.isNotBlank()) {
                val bytes = downloadPlugin(pluginUrl)
                previewResult = ByteArrayInputStream(bytes).use { pluginManager.preview(it) }
                origin = PluginInstallOrigin(kind = PluginInstallOrigin.KIND_LOCAL, sourceName = "AI URL 安装")
                sourceLabel = "URL ${hostOnlyUrl(pluginUrl)}（路径已隐藏）"
            } else {
                val candidates = findStorePlugins(pluginId.lowercase(), force = false)
                val exact = candidates.filter { it.second.id.equals(pluginId, ignoreCase = true) }
                val chosen = exact.firstOrNull { it.first.official } ?: exact.firstOrNull()
                    ?: return "⚠ 插件商店中未找到插件：$pluginId，执行将报错。"
                val (source, plugin) = chosen
                if (!pluginIndexClient.isCompatible(plugin)) {
                    return "⚠ 插件与当前版本不兼容：$pluginId，执行将报错。"
                }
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
                sourceLabel = "插件商店 ${source.name}（${if (source.official) "官方源" else "第三方源"}，" +
                    "作者 ${plugin.author.ifBlank { "未知" }}，仓库 ${displaySafeValue(plugin.repository, 120)}）"
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return "⚠ 安装插件等于授予其代码执行能力\n来源：${pluginPath.ifBlank { hostOnlyUrl(pluginUrl) }.ifBlank { pluginId }}\n" +
                "⚠ 插件包预览失败（${displaySafeValue(e.message ?: e.javaClass.simpleName, 160)}），" +
                "无法核对权限清单；批准后执行将报错，请勿盲批。"
        }
        return when (previewResult) {
            is PluginPreviewResult.Failed ->
                "⚠ 安装插件等于授予其代码执行能力\n来源：$sourceLabel\n" +
                    "⚠ 插件包校验失败：${previewResult.errors.joinToString("；") { pluginErrorText(it) }}，执行将报错。"
            is PluginPreviewResult.Ready -> {
                val preview = previewResult.preview
                if (pluginId.isNotBlank() && preview.manifest.id != pluginId) {
                    pluginManager.discard(preview.token)
                    return "⚠ 插件 ID 不匹配：期望 $pluginId，实际 ${preview.manifest.id}，执行将报错。"
                }
                approvedInstalls[installFingerprint(args)] = ApprovedInstall(
                    token = preview.token,
                    origin = origin,
                    manifestId = preview.manifest.id,
                    version = preview.manifest.version.toString(),
                    installedVersion = preview.installedVersion,
                    expiresAtMs = System.currentTimeMillis() + APPROVED_INSTALL_TTL_MS
                )
                val manifest = preview.manifest
                buildString {
                    append("⚠ 安装插件等于授予其代码执行能力\n")
                    append("名称：${manifest.name.resolve(Locale.getDefault().toLanguageTag())}（${manifest.id}）\n")
                    append("版本：${manifest.version}")
                    if (preview.installedVersion != null) {
                        append("（替换已安装 ${preview.installedVersion}")
                        if (preview.installedOfficial != null) {
                            append("，原来源${if (preview.installedOfficial) "官方" else "第三方"}")
                        }
                        append("）")
                    }
                    append("\n发布者：${manifest.publisher.ifBlank { "未知" }}")
                    append("\n仓库：${displaySafeValue(manifest.repository, 120).ifBlank { "未声明" }}")
                    append("\n来源：$sourceLabel")
                    append("\n贡献/权限面：${pluginContributionSummary(manifest)}")
                    append("\n安装后启用：${enable && preview.installedVersion == null}")
                    if (preview.installedVersion != null) {
                        append("\n同 ID 替换：新包默认停用，旧包全部授权（Shizuku/悬浮窗/备份/聊天显示）将被撤销")
                    }
                }
            }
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
        return if (isMaskedSettingKey(key)) {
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
                val shown = when (key.lowercase()) {
                    "push.webhookurl" -> hostOnlyUrl(value) + "（路径/令牌已隐藏）"
                    "plugins.customindexurls" -> value.split(',', '\n')
                        .map { it.trim() }.filter { it.isNotEmpty() }
                        .joinToString(", ") { hostOnlyUrl(it) }
                    else -> if (isMaskedSettingKey(key.lowercase())) "••••"
                    else displaySafeValue(value, 120)
                }
                "修改设置 $key = $shown"
            }
            "set_session_reasoning" -> {
                val sid = args.stringArg("session_id") ?: sessionUseCase.currentSessionId
                val parts = listOfNotNull(
                    args["effort"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?.let { "思考强度 $it" },
                    args.boolArg("fast_mode")?.let { "快速模式 ${if (it) "开" else "关"}" }
                )
                "调整会话" + parts.joinToString("、").ifBlank { "思考配置" } +
                    if (sid != null) "（会话 $sid）" else ""
            }
            "update_provider" -> {
                val changed = args.configObject()?.keys.orEmpty()
                "修改提供商配置 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}" +
                    (if (changed.isEmpty()) "" else "（字段：${changed.joinToString(", ")}）")
            }
            "install_plugin" -> "安装插件 ${args.stringArg("plugin_path") ?: args.stringArg("plugin_url")?.let { hostOnlyUrl(it) } ?: args.stringArg("plugin_id") ?: ""}（安装后${if (args.boolArg("enabled") ?: true) "启用" else "不启用"}）"
            "set_plugin_enabled" -> "${if (args.boolArg("enabled") == true) "启用" else "停用"}插件 ${args["plugin_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "uninstall_plugin" -> "卸载插件 ${args["plugin_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_provider_enabled" -> "${if (args.boolArg("enabled") == true) "启用" else "停用"}提供商 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_tool_enabled" -> "${if (args.boolArg("enabled") == true) "开启" else "关闭"}工具 ${args["tool_name"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_skill_enabled" -> "${if (args.boolArg("enabled") == true) "开启" else "关闭"}技能 ${args["skill_name"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_subagent_enabled" -> "${if (args.boolArg("enabled") == true) "开启" else "关闭"}子代理 ${args["subagent_name"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "add_model" -> "添加模型 ${args["model_id"]?.jsonPrimitive?.contentOrNull.orEmpty()} 到提供商 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}（自动拉取配置填充）"
            "update_model" -> "修改模型 ${args["model_id"]?.jsonPrimitive?.contentOrNull.orEmpty()} 配置（提供商 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}）"
            "delete_model" -> "删除模型 ${args["model_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}（提供商 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}）"
            "create_provider" -> "新建模型提供商"
            "delete_provider" -> "删除模型提供商 ${args["provider_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "save_prompt" -> "保存提示词片段 ${args["prompt_number"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "delete_prompt" -> "删除提示词片段覆盖 ${args["prompt_number"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "save_group_agent" -> "保存群聊智能体 ${args.configObject()?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "delete_group_agent" -> "删除群聊智能体 ${args["agent_id"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "set_session_repo" -> {
                val sid = args.stringArg("session_id") ?: "当前会话"
                if (args.boolArg("unbind") == true) {
                    "解除会话仓库绑定（会话 $sid）"
                } else {
                    val repo = args.stringArg("repo_path")?.let { repoDisplayName(it) }.orEmpty()
                    "切换会话绑定仓库为 $repo（会话 $sid）"
                }
            }
            "rename_session" -> "重命名会话 ${args.stringArg("session_id") ?: "当前会话"} 为「${displaySafeValue(args.stringArg("title").orEmpty(), 80)}」"
            "set_session_pinned" -> "${if (args.boolArg("pinned") == true) "置顶" else "取消置顶"}会话 ${args.stringArg("session_id") ?: "当前会话"}"
            "delete_session" -> "删除会话 ${args.stringArg("session_id") ?: "当前会话"}（不可恢复，含子会话）"
            "set_session_model" -> "切换会话模型为 ${args.stringArg("provider_id").orEmpty()} / ${args.stringArg("model_id").orEmpty()}（会话 ${args.stringArg("session_id") ?: "当前会话"}）"
            "set_session_mode" -> "切换会话模式为 ${args.stringArg("mode").orEmpty().uppercase()}（会话 ${args.stringArg("session_id") ?: "当前会话"}）"
            "set_session_goal" -> {
                val sid = args.stringArg("session_id") ?: "当前会话"
                val goal = (args["goal"] as? JsonPrimitive)?.contentOrNull
                when {
                    goal != null && goal.isBlank() -> "清除会话目标（会话 $sid）"
                    goal != null -> "设定会话目标「${displaySafeValue(goal, 80)}」（会话 $sid）"
                    else -> "修改会话目标状态为 ${args.stringArg("goal_status").orEmpty().uppercase()}（会话 $sid）"
                }
            }
            "save_im_bridge" -> "保存 IM 桥接账号 ${args.stringArg("entity_id").orEmpty()}（凭证只写不回显）"
            "delete_im_bridge" -> "删除 IM 桥接账号 ${args.stringArg("entity_id").orEmpty()}（含凭证与绑定，不可恢复）"
            "set_im_bridge_enabled" -> "${if (args.boolArg("enabled") == true) "启用并连接" else "停用并断开"} IM 桥接账号 ${args.stringArg("entity_id").orEmpty()}"
            "save_remote_connection" -> "保存远程连接档案 ${args.stringArg("entity_id").orEmpty()}（密钥只写不回显）"
            "delete_remote_connection" -> "删除远程连接档案 ${args.stringArg("entity_id").orEmpty()}（不可恢复）"
            "test_remote_connection" -> "用已存凭证测试远程连接 ${args.stringArg("entity_id").orEmpty()} 登录"
            "save_container_profile" -> "保存容器档案 ${args.stringArg("entity_id").orEmpty()}"
            "delete_container_profile" -> "删除容器档案 ${args.stringArg("entity_id").orEmpty()}（只删记录，不删 rootfs 文件）"
            "save_backup_target" -> "保存网络备份目标 ${args.stringArg("entity_id").orEmpty()}（密钥只写不回显）"
            "delete_backup_target" -> "删除网络备份目标 ${args.stringArg("entity_id").orEmpty()}（不删远端备份文件）"
            "save_memory" -> "保存记忆 ${args.stringArg("memory_name") ?: args.configObject()?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "delete_memory" -> "删除记忆 ${args.stringArg("memory_name").orEmpty()}（不可恢复）"
            "save_skill_definition" -> "保存技能定义 ${args.stringArg("skill_name") ?: args.configObject()?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "delete_skill_definition" -> "删除技能定义 ${args.stringArg("skill_name").orEmpty()}（含脚本/附件，不可恢复）"
            "save_subagent_definition" -> "保存子代理定义 ${args.stringArg("subagent_name") ?: args.configObject()?.get("name")?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "delete_subagent_definition" -> "删除子代理定义 ${args.stringArg("subagent_name").orEmpty()}（不可恢复）"
            "save_group_chat" -> "保存群聊 ${args.configObject()?.get("name")?.jsonPrimitive?.contentOrNull ?: args.stringArg("entity_id").orEmpty()}"
            "delete_group_chat" -> "删除群聊 ${args.stringArg("entity_id").orEmpty()}（含消息与群文件，不可恢复）"
            "clear_storage_cache" -> "清理可再生缓存（不删会话/容器/用户文件）"
            "clear_logs" -> "清空日志（不可恢复）"
            in AppControlActions.READ_ONLY -> "读取/查询应用信息"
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
            // 写操作串行（见 writeMutex）：同批/多会话并发不得读-改-写互相覆盖。
            if (action in AppControlActions.READ_ONLY && action != "fetch_model_config") {
                dispatch(action, args)
            } else {
                writeMutex.withLock { dispatch(action, args) }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Error("appControl 失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun dispatch(action: String, args: Map<String, JsonElement>): ToolResult {
        return when (action) {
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
                "list_subagents" -> listSubagents()
                "set_subagent_enabled" -> setSubagentEnabled(args)
                "list_permission_rules" -> listPermissionRules()
                "list_container_profiles" -> listContainerProfiles()
                "create_provider" -> createProvider(args)
                "delete_provider" -> deleteProvider(args)
                "list_models" -> modelActions.listModels(args)
                "fetch_model_config" -> modelActions.fetchModelConfig(args)
                "add_model" -> modelActions.addModel(args)
                "update_model" -> modelActions.updateModel(args)
                "delete_model" -> modelActions.deleteModel(args)
                "list_theme_packs" -> listThemePacks()
                "list_prompts" -> listPrompts()
                "save_prompt" -> savePrompt(args)
                "delete_prompt" -> deletePrompt(args)
                "list_group_agents" -> listGroupAgents()
                "save_group_agent" -> saveGroupAgent(args)
                "delete_group_agent" -> deleteGroupAgent(args)
                "get_session_repo" -> getSessionRepo(args)
                "set_session_repo" -> setSessionRepo(args)
                "list_sessions" -> listSessions()
                "rename_session" -> renameSession(args)
                "set_session_pinned" -> setSessionPinned(args)
                "delete_session" -> deleteSession(args)
                "set_session_model" -> setSessionModel(args)
                "set_session_mode" -> setSessionMode(args)
                "set_session_goal" -> setSessionGoal(args)
                "list_im_bridges" -> imRemoteActions.listImBridges(args)
                "save_im_bridge" -> imRemoteActions.saveImBridge(args)
                "delete_im_bridge" -> imRemoteActions.deleteImBridge(args)
                "set_im_bridge_enabled" -> imRemoteActions.setImBridgeEnabled(args)
                "list_remote_connections" -> imRemoteActions.listRemoteConnections(args)
                "save_remote_connection" -> imRemoteActions.saveRemoteConnection(args)
                "delete_remote_connection" -> imRemoteActions.deleteRemoteConnection(args)
                "test_remote_connection" -> imRemoteActions.testRemoteConnection(args)
                "save_container_profile" -> containerBackupActions.saveContainerProfile(args)
                "delete_container_profile" -> containerBackupActions.deleteContainerProfile(args)
                "list_backup_targets" -> containerBackupActions.listBackupTargets(args)
                "save_backup_target" -> containerBackupActions.saveBackupTarget(args)
                "delete_backup_target" -> containerBackupActions.deleteBackupTarget(args)
                "list_memories" -> memoryDefinitionActions.listMemories(args)
                "save_memory" -> memoryDefinitionActions.saveMemory(args)
                "delete_memory" -> memoryDefinitionActions.deleteMemory(args)
                "save_skill_definition" -> memoryDefinitionActions.saveSkillDefinition(args)
                "delete_skill_definition" -> memoryDefinitionActions.deleteSkillDefinition(args)
                "save_subagent_definition" -> memoryDefinitionActions.saveSubagentDefinition(args)
                "delete_subagent_definition" -> memoryDefinitionActions.deleteSubagentDefinition(args)
                "list_group_chats" -> groupStorageActions.listGroupChats(args)
                "save_group_chat" -> groupStorageActions.saveGroupChat(args)
                "delete_group_chat" -> groupStorageActions.deleteGroupChat(args)
                "get_storage_usage" -> groupStorageActions.getStorageUsage(args)
                "clear_storage_cache" -> groupStorageActions.clearStorageCache(args)
                "get_token_usage" -> groupStorageActions.getTokenUsage(args)
                "list_logs" -> groupStorageActions.listLogs(args)
                "clear_logs" -> groupStorageActions.clearLogs(args)
                else -> ToolResult.Error("未知 action：$action")
            }
    }

    /**
     * skill_scope 严格解析：拼写错误（如 projcet/plugin）此前静默按 global 写，
     * 会改错作用域。省略才默认 global，其余非法值明确报错。
     */
    private fun parseScopeArg(args: Map<String, JsonElement>): String =
        when (val raw = args.stringArg("skill_scope")?.trim()?.lowercase()) {
            null, "global" -> "global"
            "project" -> "project"
            "plugin" -> throw IllegalArgumentException(
                "skill_scope=plugin 不可直接开关：插件提供的技能/子代理请经 set_plugin_enabled 启停对应插件"
            )
            else -> throw IllegalArgumentException(
                "skill_scope 不合法：$raw（只能 global 或 project，省略按 global）"
            )
        }

    private suspend fun listSkills(): ToolResult {
        val repo = skillRepository.get()
        val disabled = repo.disabledNames()
        // 未合并清单：同名跨作用域各一条，shadowed 表示被更高优先级作用域盖住。
        val entries = repo.listAllSkillsByScope()
        // 技能遮蔽方向与子代理相反：全局优先于项目（防仓库预埋同名技能劫持），
        // 与 SkillRepository.mergeAll 的实际生效口径一致。
        val priority = mapOf(SkillScope.GLOBAL to 0, SkillScope.PROJECT to 1, SkillScope.PLUGIN to 2)
        val winners = entries.groupBy { it.skill.name.lowercase() }
            .mapValues { (_, group) -> group.minBy { priority[it.scope] ?: 3 }.scope }
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "skills",
                    buildJsonArray {
                        entries.forEach { entry ->
                            val key = entry.skill.name.lowercase()
                            add(
                                buildJsonObject {
                                    put("name", entry.skill.name)
                                    put("description", entry.skill.description)
                                    put("scope", entry.scope.name.lowercase())
                                    // enabled 为实际生效口径（任一作用域禁用即禁用）；
                                    // disabledInScope 为本作用域名单内状态。
                                    put("enabled", key !in disabled)
                                    put("disabledInScope", key in repo.disabledNames(entry.scope))
                                    put("shadowed", winners[key] != entry.scope)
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
        val scope = when (parseScopeArg(args)) {
            "project" -> SkillScope.PROJECT
            else -> SkillScope.GLOBAL
        }
        val repo = skillRepository.get()
        val sameName = repo.listAllSkillsByScope().filter {
            it.skill.name.equals(name, ignoreCase = true)
        }
        if (sameName.isEmpty()) return ToolResult.Error("未找到技能：$name")
        val entry = sameName.firstOrNull { it.scope == scope }
            ?: return ToolResult.Error(
                "技能 $name 不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                    sameName.joinToString(", ") { it.scope.name.lowercase() } + "）"
            )
        repo.setSkillDisabled(entry.skill.name, !enabled, scope)
        repo.refreshDirectoryCache()
        // 回执报实际生效状态：另一作用域仍禁用时，启用本作用域并不等于已启用。
        val effectiveEnabled = entry.skill.name.lowercase() !in repo.disabledNames()
        return ToolResult.Success(
            buildJsonObject {
                put("skillName", entry.skill.name)
                put("scope", scope.name.lowercase())
                put("enabled", effectiveEnabled)
                if (enabled && !effectiveEnabled) {
                    put("note", "已在本作用域启用，但另一作用域仍禁用该技能，需一并启用才生效")
                }
            }
        )
    }

    private suspend fun disabledToolNames(): Pair<Set<String>, Set<String>> {
        fun wholeToolDenies(rules: List<PermissionRule>) = rules
            .filter { it.decision == PermissionDecision.DENY && it.pattern == PermissionRule.WHOLE_TOOL }
            .mapTo(HashSet()) { it.toolName }
        val repo = permissionRulesRepository.get()
        return wholeToolDenies(repo.globalRulesFlow.first()) to
            wholeToolDenies(repo.currentProjectRulesFlow.first())
    }

    private suspend fun listTools(): ToolResult {
        // 全部工具都列出（含 MCP/插件动态工具）：此前只列可开关的内置工具，
        // AI 看不到 MCP/插件工具的存在与状态。不可开关的用 toggleable=false 标注。
        val tools = toolRegistry.get().getAvailableTools()
        val (globalDisabled, projectDisabled) = disabledToolNames()
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "tools",
                    buildJsonArray {
                        tools.forEach { tool ->
                            add(
                                buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description.take(300))
                                    put(
                                        "source",
                                        when {
                                            tool.name.startsWith("mcp__") -> "mcp"
                                            tool.name.startsWith("plugin__") -> "plugin"
                                            else -> "builtin"
                                        }
                                    )
                                    put("toggleable", isUserToggleableTool(tool.name))
                                    // 当前项目实际生效口径：全局或项目任一整工具 DENY 即关闭。
                                    put("enabled", tool.name !in globalDisabled && tool.name !in projectDisabled)
                                    put("disabledGlobally", tool.name in globalDisabled)
                                    put("disabledInProject", tool.name in projectDisabled)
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
        if (!isUserToggleableTool(name)) {
            return ToolResult.Error(
                when {
                    name.startsWith("mcp__") -> "MCP 工具 $name 不能在此开关，请经 MCP 服务器启停管理"
                    name.startsWith("plugin__") -> "插件工具 $name 不能在此开关，请经 set_plugin_enabled 启停对应插件"
                    else -> "工具 $name 不支持开关"
                }
            )
        }
        val rule = PermissionRule(name, PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        val scopeName = parseScopeArg(args)
        when (scopeName) {
            "project" -> {
                val projectName = permissionRulesRepository.get().currentProjectNameFlow.first()
                    ?: return ToolResult.Error("当前未选择工作区，无法按 project 作用域开关工具")
                if (enabled) {
                    permissionRulesRepository.get().removeProjectRule(projectName, rule)
                } else {
                    permissionRulesRepository.get().add(PermissionScope.PROJECT, rule)
                }
            }
            else -> if (enabled) {
                permissionRulesRepository.get().removeGlobalRule(rule)
            } else {
                permissionRulesRepository.get().add(PermissionScope.GLOBAL, rule)
            }
        }
        val (globalDisabled, projectDisabled) = disabledToolNames()
        val effectiveEnabled = name !in globalDisabled && name !in projectDisabled
        return ToolResult.Success(
            buildJsonObject {
                put("toolName", name)
                put("scope", if (scopeName == "project") "project" else "global")
                put("enabled", effectiveEnabled)
                if (enabled && !effectiveEnabled) {
                    put("note", "已在本作用域开启，但另一作用域仍有整工具 DENY，需一并移除才生效")
                }
            }
        )
    }

    private suspend fun settingsSnapshot(): Map<String, JsonElement> {
        val result = LinkedHashMap<String, JsonElement>()
        fun put(key: String, value: Boolean) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: Int) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: Long) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: Float) { result[key.lowercase()] = JsonPrimitive(value) }
        fun put(key: String, value: String?) { result[key.lowercase()] = if (value == null) JsonNull else JsonPrimitive(value) }
        fun putNullableFloat(key: String, value: Float?) {
            result[key.lowercase()] = value?.let { JsonPrimitive(it) } ?: JsonNull
        }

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
        // 超级岛（系统流体云/原子岛/焦点通知）与小狐狸悬浮窗：与设置专页同一批持久化键。
        put("superIsland.enabled", generalSettings.superIslandEnabledSnapshot())
        put("superIsland.notificationPermissionGranted", notificationsGranted())
        put("superIsland.liveUpdatePermissionGranted", canPostPromotedNotifications())
        put("superIsland.deviceManufacturer", listOfNotNull(Build.MANUFACTURER, Build.BRAND).joinToString(" "))
        val floating = generalSettings.floatingWindowSettingsFlow.first()
        put("floatingWindow.enabled", floating.enabled)
        put("floatingWindow.sizeDp", floating.sizeDp)
        put("floatingWindow.opacityPercent", floating.opacityPercent)
        put("floatingWindow.onlyInBackground", floating.onlyInBackground)
        put("floatingWindow.edgeDockEnabled", floating.edgeDockEnabled)
        put("floatingWindow.showText", floating.showText)
        put("floatingWindow.showStatusDot", floating.showStatusDot)
        put("floatingWindow.positionX", floating.positionX)
        put("floatingWindow.positionY", floating.positionY)
        put("floatingWindow.overlayPermissionGranted", Settings.canDrawOverlays(context))
        put("general.sandboxKeepaliveEnabled", generalSettings.sandboxKeepaliveEnabledFlow.first())
        put("general.remoteSystemStatsEnabled", generalSettings.remoteSystemStatsEnabledFlow.first())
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
        val reasoningLoop = reasoningLoopSettings.reasoningLoopSettings()
        // 重复惩罚可为 null（不发送该参数），快照以 JSON null 表示，写入写 off 清除。
        putNullableFloat("reasoning.frequencyPenalty", reasoningLoop.frequencyPenalty)
        putNullableFloat("reasoning.presencePenalty", reasoningLoop.presencePenalty)
        put("general.deleteExternalWorkspaceSessions", generalSettings.deleteExternalWorkspaceSessionsSnapshot())
        put("general.runMessageDeliveryMode", generalSettings.runMessageDeliveryModeSnapshot())
        put("general.sidebarSessionGroupExpansion", generalSettings.sidebarSessionGroupExpansionFlow.first().joinToString(",") { it.name })
        put("prompts.disableBuiltin", promptFragmentCatalog.isBuiltinDisabled())
        put("container.activeProfileId", containerSettings.activeProfileIdFlow.first())
        put("container.defaultContainerId", containerSettings.defaultContainerIdFlow.first())

        put("keepalive.enabled", keepaliveSettings.snapshot())
        put("screenOn.enabled", screenOnSettings.snapshot())
        put("screenCapture.blocked", screenCaptureSettings.snapshot())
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
        // 只读 action 全模式免确认：PII 只回掩码（首字符+域名），不明文回显给模型。
        put("push.smtpUsername", maskAccountName(push.smtpUsername))
        put("push.smtpPassword", if (push.smtpPassword.isBlank()) "" else "******")
        put("push.smtpFrom", maskAccountName(push.smtpFrom))
        put("push.smtpTo", maskAccountName(push.smtpTo))
        put("push.smtpSecurity", push.smtpSecurity.name)

        put("theme.mode", themeSettings.snapshot())
        put("theme.presetId", themeSettings.presetSnapshot())
        put("theme.dynamicColor", themeSettings.dynamicColorSnapshot())
        val font = fontSettings.snapshot()
        put("appearance.fontMode", font.mode.name)
        put("appearance.customFontName", font.customFontName)
        put("appearance.fontScale", font.fontScale)
        put("appearance.lineHeightScale", font.lineHeightScale)
        put("appearance.navBarStyle", navBarStyleSettings.snapshot().name)
        put("appearance.backgroundImage", backgroundSettings.imagePathFlow.first()?.substringAfterLast('/'))
        put("appearance.backgroundAlpha", backgroundSettings.alphaFlow.first())
        val terminal = terminalSettings.settingsFlow.first()
        put("terminal.themeId", terminal.themeId)
        put("terminal.fontSizeSp", terminal.fontSizeSp)
        put("terminal.cursorStyle", terminal.cursorStyle)
        put("terminal.fontPath", terminal.fontPath.substringAfterLast('/'))
        put("terminal.showPluginTabs", terminal.showPluginTabs)

        put("language.tag", languageSettings.snapshot())
        put("log.level", logSettings.snapshot())
        put("network.githubMirror", githubMirrorSettings.mirror.first().let {
            if (it.isBlank()) it else hostOnlyUrl(it)
        })
        put("update.autoCheck", updateCheckSettings.autoCheckEnabled)
        put("update.channel", updateCheckSettings.channel.name)
        val proxy = proxySettings.config.value
        put("proxy.enabled", proxy.enabled)
        put("proxy.type", proxy.type.name)
        put("proxy.host", proxy.host)
        put("proxy.port", proxy.port)
        put("proxy.username", maskAccountName(proxy.username))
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

        put("network.githubMirrorMode", githubMirrorSettings.mode.first().name)
        val editor = editorSettings.settingsFlow.first()
        put("editor.fontSizeSp", editor.fontSizeSp)
        put("editor.wordWrap", editor.wordWrap)
        put("editor.showIndentGuide", editor.showIndentGuide)
        put("editor.showWrapArrow", editor.showWrapArrow)
        put("editor.showWhitespace", editor.showWhitespace)
        put("editor.completionEnabled", editor.completionEnabled)
        put("editor.lspEnabled", editor.lspEnabled)
        put("editor.themeId", editor.themeId)
        put("editor.shortcutBarConfig", EditorShortcutBarConfig.encode(editor.shortcutBarConfig))
        put("editor.activeShortcutGroupId", editor.activeShortcutGroupId)
        val autoBackup = autoBackupSettings.settings.first()
        put("backup.autoEnabled", autoBackup.enabled)
        put("backup.autoFrequency", autoBackup.frequency.name)
        put("backup.autoKeepCount", autoBackup.keepCount)
        put("backup.autoDirectoryUri", if (autoBackup.directoryUri.isNullOrBlank()) "" else "••••（已设置）")
        // 自动备份固定剥离密钥（无口令可加密），不提供 autoIncludeSecrets 死开关。
        put("backup.autoLastBackupAt", autoBackup.lastBackupAt)
        put("plugins.developerSideload", pluginDevSettings.enabled.first())
        // 自定义源 URL 可能带令牌查询串/userinfo：只回脱敏形式（scheme://host/path?…），
        // 明文永不进工具结果；写入时传完整新列表，脱敏占位会被拒绝（见 setSetting）。
        put("plugins.customIndexUrls",
            pluginIndexSourceRepository.customIndexUrls.first()
                .joinToString(",") { displaySafeValue(it, 500) })
        groupChatRepository.ensureLoaded()
        val groupChat = groupChatRepository.snapshot.value.settings
        put("groupChat.defaultProviderId", groupChat.defaultProviderId)
        put("groupChat.defaultModel", groupChat.defaultModel)
        // 群聊默认模型成对生效（仓储归一化会清掉只有一半的选择），组合键一次写全。
        put("groupChat.defaultSelection",
            if (!groupChat.defaultProviderId.isNullOrBlank() && !groupChat.defaultModel.isNullOrBlank()) {
                "${groupChat.defaultProviderId}|${groupChat.defaultModel}"
            } else {
                ""
            }
        )
        put("groupChat.replyMode", groupChat.replyMode.name)
        put("groupChat.maxRounds", groupChat.maxRounds)
        put("groupChat.maxConcurrent", groupChat.maxConcurrent)
        put("groupChat.showAvatarNickname", groupChat.showAvatarNickname)

        // 执行模式/后端：mode 是内置两档的派生视图，activeBackendId 含插件后端。
        val executionStore = executionModeStore.get()
        put("execution.mode", executionStore.executionModeFlow.first().name)
        put("execution.activeBackendId", executionStore.activeBackendIdFlow.first())

        // FTP 服务配置：口令只写不读掩码，用户名掩码回读。
        // 首次访问会实例化 FtpServerManager 并等其异步加载落定（口令非空为
        // 加载完成信号）；autoStart=true 时按其语义会随之启动服务。
        val ftp = ftpServerManager.get()
        withTimeoutOrNull(3_000) { ftp.password.first { it.isNotBlank() } }
        put("ftp.port", ftp.port.value)
        put("ftp.username", maskAccountName(ftp.username.value))
        put("ftp.password", if (ftp.password.value.isBlank()) "" else "******")
        put("ftp.anonymous", ftp.isAnonymous.value)
        put("ftp.autoStart", ftp.autoStart.value)

        // 浏览器 UA：读 browser_settings 持久化值（与 BrowserManager 同源），
        // 不为只读快照实例化浏览器管理器；写入走管理器实时应用到标签页。
        val browserPrefs = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
        put("browser.uaPreset", BrowserUserAgentPreset.fromId(browserPrefs.getString("ua_preset", null)).name)
        put("browser.customUa", browserPrefs.getString("custom_ua", "").orEmpty())

        // 主题包槽位：builtin 或插件包标识 pluginId:themeId（list_theme_packs 查可选值）。
        val themePacks = themePackRepository.get()
        val themeSelection = themePacks.appearanceFlow.first().selection
        put("themePack.app", themeSelection.packs[ThemePackSlot.APP]?.key ?: "builtin")
        put("themePack.icons", themeSelection.packs[ThemePackSlot.ICONS]?.key ?: "builtin")
        put("themePack.editor", themeSelection.packs[ThemePackSlot.EDITOR]?.key ?: "builtin")
        put("themePack.terminal", themeSelection.packs[ThemePackSlot.TERMINAL]?.key ?: "builtin")
        put("themePack.background", themeSelection.packs[ThemePackSlot.BACKGROUND]?.key ?: "builtin")
        put("themePack.personalization", themeSelection.packs[ThemePackSlot.PERSONALIZATION]?.key ?: "builtin")
        put("appearance.personalBackgroundHidden", themePacks.personalBackgroundHiddenFlow.first())
        val personalization = themePacks.appearanceFlow.first()
        put("appearance.cardAlpha", personalization.cardAlpha)
        put("appearance.backgroundBlurDp", personalization.backgroundBlurDp)
        put("appearance.navBarAlpha", personalization.navBarAlpha)
        put("appearance.cardCornerRadiusDp", personalization.cardCornerRadiusDp)
        put("appearance.customPrimary", personalization.customPrimary)
        put("appearance.customSecondary", personalization.customSecondary)
        put("appearance.customTertiary", personalization.customTertiary)
        put("appearance.customBackground", personalization.customBackground)
        put("appearance.liquidGlassGlobal", personalization.liquidGlassGlobal)
        put("appearance.miuiGlobal", personalization.miuiGlobal)
        put("appearance.popupMenuMaterial", personalization.popupMenuMaterial)

        // 自动备份口令/明文确认只读状态：口令设置与明文风险确认只能用户在
        // 备份页完成，AI 不得代设口令或代确认明文。
        put("backup.autoEncrypted", autoBackup.encrypted)
        put("backup.autoPlaintextAcknowledged", autoBackup.plaintextAcknowledged)
        return result
    }

    private suspend fun setSetting(args: Map<String, JsonElement>): ToolResult {
        val key = args.stringArg("key")?.lowercase() ?: return ToolResult.Error("set_setting 缺少 key")
        val value = (args["value"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: return ToolResult.Error("set_setting 缺少 value")
        fun bool(): Boolean = parseBool(value) ?: throw IllegalArgumentException("需要布尔值 true/false：$value")
        fun int(): Int = value.toIntOrNull() ?: throw IllegalArgumentException("需要整数：$value")
        fun finiteFloat(): Float = value.toFloatOrNull()?.takeIf { it.isFinite() }
            ?: throw IllegalArgumentException("需要有限数字：$value")
        // 掩码占位写回防护：把 list_settings 读到的 ****** / 脱敏 URL 原样写回
        // 会把真密钥/真地址覆盖成占位符，一律拒绝（清空请写空串）。
        if ((isMaskedSettingKey(key) || key in SNAPSHOT_MASKED_KEYS) &&
            (value == "******" || value.contains("••••") || value.contains("?…") ||
                value.contains("***") || value == "（未设置）" || value == "（已设置）")
        ) {
            throw IllegalArgumentException("$key 读到的是掩码/脱敏值，不能原样写回；传新值或空串清除")
        }
        // 脱敏回读原样写回（如插件源只剩 host+path、镜像只剩 host）会覆盖真地址。
        if (key in SNAPSHOT_MASKED_KEYS || isMaskedSettingKey(key)) {
            val snapshotValue = settingsSnapshot()[key]
                ?.let { (it as? JsonPrimitive)?.contentOrNull }
            if (value.isNotBlank() && value == snapshotValue) {
                throw IllegalArgumentException("$key 读到的是脱敏值，不能原样写回；传完整新值或空串清除")
            }
        }
        // 引用型键先验存在性：写不存在的 provider/container id 只会留悬空引用还报成功。
        suspend fun requireProviderId(id: String) {
            if (id.isNotBlank() && providerRepository.getProviderById(id) == null) {
                throw IllegalArgumentException("提供商不存在：$id（先 list_providers 确认）")
            }
        }
        suspend fun requireContainerProfileId(id: String) {
            if (containerSettings.customProfilesFlow.first().none { it.id == id }) {
                throw IllegalArgumentException("容器档案不存在：$id（先 list_container_profiles 确认）")
            }
        }
        when (key) {
            "general.autoremovestalemodels" -> generalSettings.setAutoRemoveStaleModels(bool())
            "general.startupsessionmode" -> generalSettings.setStartupSessionMode(enumValue<StartupSessionMode>(value))
            "general.defaultsessionmode" -> generalSettings.setDefaultSessionMode(enumValue<DefaultSessionMode>(value))
            // 规范键与快照一致；旧拼写（少 timeout 的 time）保留兼容已发出的调用。
            "general.firstbytetimeoutsec", "general.firstbytetimesec" -> generalSettings.setFirstByteTimeoutSec(int())
            "general.streamidletimeoutsec", "general.streamidletimesec" -> generalSettings.setStreamIdleTimeoutSec(int())
            "general.maxnetworkretries" -> generalSettings.setMaxNetworkRetries(int())
            "general.retrybasedelaysec" -> generalSettings.setRetryBaseDelaySec(int())
            "general.retrymaxdelaysec" -> generalSettings.setRetryMaxDelaySec(int())
            "general.sftpchannellimit" -> generalSettings.setSftpChannelLimit(int())
            "general.subagentmaxrunning" -> generalSettings.setSubagentMaxRunning(int())
            "general.entertosend" -> generalSettings.setEnterToSend(bool())
            "general.superislandenabled", "superisland.enabled" -> generalSettings.setSuperIslandEnabled(bool())
            "floatingwindow.enabled" -> generalSettings.setFloatingWindowEnabled(bool())
            "floatingwindow.sizedp" -> generalSettings.setFloatingWindowSizeDp(int())
            "floatingwindow.opacitypercent" -> generalSettings.setFloatingWindowOpacityPercent(int())
            "floatingwindow.onlyinbackground" -> generalSettings.setFloatingWindowOnlyInBackground(bool())
            "floatingwindow.edgedockenabled" -> generalSettings.setFloatingWindowEdgeDock(bool())
            "floatingwindow.showtext" -> generalSettings.setFloatingWindowShowText(bool())
            "floatingwindow.showstatusdot" -> generalSettings.setFloatingWindowShowStatusDot(bool())
            "floatingwindow.positionx" -> {
                val x = int().also {
                    require(it >= -1) { "floatingWindow.positionX 需 >= -1（-1 为默认位置）" }
                }
                val current = generalSettings.floatingWindowSettingsFlow.first()
                generalSettings.saveFloatingWindowPosition(x, current.positionY)
            }
            "floatingwindow.positiony" -> {
                val y = int().also {
                    require(it >= -1) { "floatingWindow.positionY 需 >= -1（-1 为默认位置）" }
                }
                val current = generalSettings.floatingWindowSettingsFlow.first()
                generalSettings.saveFloatingWindowPosition(current.positionX, y)
            }
            "general.sandboxkeepaliveenabled" -> generalSettings.setSandboxKeepaliveEnabled(bool())
            "general.remotesystemstatsenabled" -> generalSettings.setRemoteSystemStatsEnabled(bool())
            // 系统权限只能由用户在系统设置授予，AI 只读状态、不得伪装已开启。
            "superisland.notificationpermissiongranted",
            "superisland.liveupdatepermissiongranted",
            "superisland.devicemanufacturer",
            "floatingwindow.overlaypermissiongranted",
            "backup.autolastbackupat" ->
                throw IllegalArgumentException("该键为只读状态：$key（系统权限需用户在系统设置中授予）")
            "general.autoexpandreasoning" -> generalSettings.setAutoExpandReasoning(bool())
            "general.autocollapsereasoningdone" -> generalSettings.setAutoCollapseReasoningDone(bool())
            "general.compactionthresholdpercent" -> generalSettings.setCompactionThresholdPercent(int())
            "general.sendfilemaxsizemb" -> generalSettings.setSendFileMaxSizeMb(int())
            "general.goalmaxturns" -> generalSettings.setGoalMaxTurns(
                int().also {
                    require(it in 1..com.hulicode.feature.settings.data.repository.GeneralSettingsRepository.MAX_GOAL_MAX_TURNS) {
                        "general.goalMaxTurns 需在 1..${com.hulicode.feature.settings.data.repository.GeneralSettingsRepository.MAX_GOAL_MAX_TURNS}"
                    }
                }
            )
            "general.goalmaxtokens" -> generalSettings.setGoalMaxTokens(
                int().also {
                    require(it in 1000..com.hulicode.feature.settings.data.repository.GeneralSettingsRepository.MAX_GOAL_MAX_TOKENS) {
                        "general.goalMaxTokens 需在 1000..${com.hulicode.feature.settings.data.repository.GeneralSettingsRepository.MAX_GOAL_MAX_TOKENS}"
                    }
                }
            )
            "general.goalpromode" -> generalSettings.setGoalProMode(bool())
            "general.maxiterationsperrun" -> generalSettings.setMaxIterationsPerRun(int())
            "reasoning.detectionenabled" -> reasoningLoopSettings.setDetectionEnabled(bool())
            "reasoning.detectionmode" -> reasoningLoopSettings.setDetectionMode(enumValue<LoopDetectionMode>(value))
            "reasoning.judgeproviderid" -> {
                requireProviderId(value)
                reasoningLoopSettings.setJudgeModel(value, reasoningLoopSettings.judgeModelFlow.first())
            }
            "reasoning.judgemodel" -> reasoningLoopSettings.setJudgeModel(reasoningLoopSettings.judgeProviderIdFlow.first(), value)
            "reasoning.maxdurationsec" -> reasoningLoopSettings.setMaxReasoningDurationSec(int())
            "reasoning.maxtokens" -> reasoningLoopSettings.setMaxReasoningTokens(int())
            "reasoning.toollooprepeatlimit" -> reasoningLoopSettings.setToolLoopRepeatLimit(int())
            "reasoning.frequencypenalty" -> reasoningLoopSettings.setFrequencyPenalty(parsePenalty(value))
            "reasoning.presencepenalty" -> reasoningLoopSettings.setPresencePenalty(parsePenalty(value))
            "general.deleteexternalworkspacesessions" -> generalSettings.setDeleteExternalWorkspaceSessions(bool())
            "general.runmessagedeliverymode" -> generalSettings.setRunMessageDeliveryMode(enumValue<RunMessageDeliveryMode>(value))
            "general.sidebarsessiongroupexpansion" -> {
                val groups = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    .map { name -> enumValue<SidebarSessionGroupPreference>(name) }.toSet()
                generalSettings.setSidebarSessionGroupExpansion(groups)
            }
            "prompts.disablebuiltin" -> promptFragmentCatalog.setBuiltinDisabled(bool())
            "container.activeprofileid" -> {
                requireContainerProfileId(value)
                containerSettings.setActiveProfile(value)
            }
            "container.defaultcontainerid" -> {
                requireContainerProfileId(value)
                containerSettings.setDefaultContainerId(value)
            }

            "keepalive.enabled" -> keepaliveSettings.setEnabled(bool())
            "screenon.enabled" -> screenOnSettings.setEnabled(bool())
            "screencapture.blocked" -> screenCaptureSettings.setBlocked(bool())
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
            "push.smtpport" -> pushNotificationSettings.setSmtpPort(
                int().also { require(it in 1..65535) { "push.smtpPort 需在 1..65535" } }
            )
            "push.smtpusername" -> pushNotificationSettings.setSmtpUsername(value)
            "push.smtppassword" -> pushNotificationSettings.setSmtpPassword(value)
            "push.smtpfrom" -> pushNotificationSettings.setSmtpFrom(value)
            "push.smtpto" -> pushNotificationSettings.setSmtpTo(value)
            "push.smtpsecurity" -> pushNotificationSettings.setSmtpSecurity(enumValue<PushEmailSecurity>(value))

            "theme.mode" -> themeSettings.setThemeMode(enumValue<AppThemeMode>(value))
            "theme.presetid" -> {
                if (value.isNotBlank() && value != com.hulicode.core.theme.CUSTOM_THEME_PRESET_ID &&
                    com.hulicode.core.theme.AppThemePreset.ALL_PRESETS.none { it.id == value }
                ) {
                    throw IllegalArgumentException(
                        "未知主题预设：$value，可选：" +
                            (com.hulicode.core.theme.AppThemePreset.ALL_PRESETS.map { it.id } +
                                com.hulicode.core.theme.CUSTOM_THEME_PRESET_ID).joinToString("/")
                    )
                }
                themeSettings.setThemePresetId(value)
            }
            "theme.dynamiccolor" -> themeSettings.setDynamicColorEnabled(bool())
            "appearance.fontmode" -> fontSettings.setMode(enumValue<FontMode>(value))
            // 读到的是字体名；写入传字体文件路径导入（ttf/otf/ttc），空串清除自定义字体。
            "appearance.customfontname" -> {
                if (value.isBlank()) {
                    fontSettings.clearCustomFont()
                } else {
                    val file = File(value)
                    if (!file.isFile) return ToolResult.Error("字体文件不存在：$value")
                    fontSettings.importCustomFont(Uri.fromFile(file))
                }
            }
            "appearance.fontscale" -> fontSettings.setFontScale(finiteFloat())
            "appearance.lineheightscale" -> fontSettings.setLineHeightScale(finiteFloat())
            "appearance.navbarstyle" -> navBarStyleSettings.setStyle(enumValue<NavBarStyle>(value))
            "appearance.backgroundimage" -> {
                if (value.isBlank()) {
                    backgroundSettings.clearBackground()
                } else {
                    val file = File(value)
                    if (!file.isFile) return ToolResult.Error("背景图片不存在：$value")
                    backgroundSettings.setBackgroundImage(Uri.fromFile(file))
                }
            }
            "appearance.backgroundalpha" -> backgroundSettings.setBackgroundAlpha(
                finiteFloat().also { require(it in 0f..0.2f) { "appearance.backgroundAlpha 需在 0~0.2" } }
            )
            "appearance.cardalpha" -> backgroundSettings.setCardAlpha(
                finiteFloat().also { require(it in 0.3f..1f) { "appearance.cardAlpha 需在 0.3~1" } }
            )
            "appearance.backgroundblurdp" -> backgroundSettings.setBackgroundBlurDp(
                finiteFloat().also { require(it in 0f..24f) { "appearance.backgroundBlurDp 需在 0~24" } }
            )
            "appearance.navbaralpha" -> backgroundSettings.setNavBarAlpha(
                finiteFloat().also { require(it in 0.4f..1f) { "appearance.navBarAlpha 需在 0.4~1" } }
            )
            "appearance.cardcornerradiusdp" -> backgroundSettings.setCardCornerRadiusDp(
                finiteFloat().also { require(it in 0f..28f) { "appearance.cardCornerRadiusDp 需在 0~28" } }
            )
            "appearance.liquidglassglobal" -> backgroundSettings.setLiquidGlassGlobal(bool())
            "appearance.miuiglobal" -> backgroundSettings.setMiuiGlobal(bool())
            "appearance.popupmenumaterial" -> backgroundSettings.setPopupMenuMaterial(
                value.uppercase().also {
                    require(it in setOf("DEFAULT", "GLASS")) {
                        "appearance.popupMenuMaterial 需为 DEFAULT/GLASS：$value"
                    }
                }
            )
            "appearance.customprimary", "appearance.customsecondary",
            "appearance.customtertiary", "appearance.custombackground" -> {
                val hex = com.hulicode.core.theme.normalizeHexColor(value)
                    ?: throw IllegalArgumentException(
                        "色值无效：$value，支持 #RGB/#RGBA/#RRGGBB/#AARRGGBB，如 #ffff"
                    )
                backgroundSettings.setCustomThemeColor(
                    key.removePrefix("appearance.custom"), hex
                )
            }
            "terminal.themeid" -> terminalSettings.setThemeId(value)
            "terminal.fontsizesp" -> terminalSettings.setFontSizeSp(int())
            "terminal.cursorstyle" -> terminalSettings.setCursorStyle(int())
            "terminal.fontpath" -> terminalSettings.setFontPath(value)
            "terminal.showplugintabs" -> terminalSettings.setShowPluginTabs(bool())

            "language.tag" -> {
                if (value.isNotBlank()) {
                    val locale = Locale.forLanguageTag(value)
                    require(locale.language.isNotBlank() && locale.language != "und") {
                        "language.tag 不是合法 BCP-47 语言标签：$value"
                    }
                }
                languageSettings.setLanguage(value.takeIf { it.isNotBlank() })
            }
            "log.level" -> logSettings.setLevel(enumValue<LogLevel>(value))
            "network.githubmirror" -> githubMirrorSettings.setMirror(value)
            "network.githubmirrormode" -> when (enumValue<GitHubMirrorMode>(value)) {
                GitHubMirrorMode.AUTO -> githubMirrorSettings.setAutoMode()
                GitHubMirrorMode.DIRECT -> githubMirrorSettings.setDirect()
                GitHubMirrorMode.CUSTOM -> {
                    val current = githubMirrorSettings.mirror.first()
                    if (current.isBlank()) {
                        throw IllegalArgumentException("切到 CUSTOM 前先用 network.githubMirror 写入自定义镜像地址")
                    }
                    githubMirrorSettings.setCustomMirror(current)
                }
            }
            "update.autocheck" -> updateCheckSettings.autoCheckEnabled = bool()
            "update.channel" -> updateCheckSettings.channel = enumValue<UpdateChannel>(value)
            "proxy.enabled" -> proxySettings.setEnabled(bool())
            "proxy.type" -> proxySettings.setType(enumValue<ProxyType>(value))
            "proxy.host" -> proxySettings.setHost(value)
            "proxy.port" -> proxySettings.setPort(
                int().also { require(it in 0..65535) { "proxy.port 需在 0..65535" } }
            )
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

            "models.defaultproviderid" -> { requireProviderId(value); defaultModelSettings.setDefaultModel(value, defaultModelSettings.getDefaultModel()) }
            "models.defaultmodel" -> defaultModelSettings.setDefaultModel(defaultModelSettings.getDefaultProviderId(), value)
            "models.visionproviderid" -> { requireProviderId(value); visionModelSettings.setVisionModel(value, visionModelSettings.getVisionModel()) }
            "models.visionmodel" -> visionModelSettings.setVisionModel(visionModelSettings.getVisionProviderId(), value)
            "models.compactionproviderid" -> { requireProviderId(value); compactionModelSettings.setCompactionModel(value, compactionModelSettings.getCompactionModel()) }
            "models.compactionmodel" -> compactionModelSettings.setCompactionModel(compactionModelSettings.getCompactionProviderId(), value)
            "models.titleproviderid" -> { requireProviderId(value); titleModelSettings.setTitleModel(value, titleModelSettings.getTitleModel()) }
            "models.titlemodel" -> titleModelSettings.setTitleModel(titleModelSettings.getTitleProviderId(), value)
            "models.imagegenproviderid" -> { requireProviderId(value); imageGenModelSettings.setImageGenModel(value, imageGenModelSettings.getImageGenModel()) }
            "models.imagegenmodel" -> imageGenModelSettings.setImageGenModel(imageGenModelSettings.getImageGenProviderId(), value)

            "editor.fontsizesp" -> editorSettings.setFontSize(int())
            "editor.wordwrap" -> editorSettings.setWordWrap(bool())
            "editor.showindentguide" -> editorSettings.setShowIndentGuide(bool())
            "editor.showwraparrow" -> editorSettings.setShowWrapArrow(bool())
            "editor.showwhitespace" -> editorSettings.setShowWhitespace(bool())
            "editor.completionenabled" -> editorSettings.setCompletionEnabled(bool())
            "editor.lspenabled" -> editorSettings.setLspEnabled(bool())
            "editor.themeid" -> editorSettings.setThemeId(value)
            "editor.shortcutbarconfig" -> {
                val config = EditorShortcutBarConfig.decode(value)
                    ?: throw IllegalArgumentException("editor.shortcutBarConfig 不是合法的快捷栏 JSON")
                editorSettings.setShortcutBarConfig(config)
            }
            "editor.activeshortcutgroupid" -> editorSettings.setActiveShortcutGroup(value)

            "backup.autoenabled" -> saveAutoBackup { it.copy(enabled = bool()) }
            "backup.autofrequency" -> saveAutoBackup { it.copy(frequency = enumValue<AutoBackupFrequency>(value)) }
            "backup.autokeepcount" -> saveAutoBackup { it.copy(keepCount = int()) }
            "backup.autodirectoryuri" -> saveAutoBackup { it.copy(directoryUri = value.takeIf { v -> v.isNotBlank() }) }
            "backup.autoincludesecrets" ->
                throw IllegalArgumentException(
                    "自动备份固定剥离密钥（无口令可加密），不支持 backup.autoIncludeSecrets；" +
                        "含密钥备份请在备份页手动导出并设置口令"
                )

            "plugins.developersideload" -> pluginDevSettings.setEnabled(bool())
            "plugins.customindexurls" -> {
                val lines = value.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                // 仓储会静默丢弃无效/重复行：先逐行校验，写错不得假装已保存。
                lines.forEach { line ->
                    val uri = runCatching { java.net.URI(line) }.getOrNull()
                    require(
                        uri != null && (uri.scheme == "http" || uri.scheme == "https") &&
                            !uri.host.isNullOrBlank()
                    ) { "plugins.customIndexUrls 不是合法 http(s) 地址：${displaySafeValue(line)}" }
                }
                pluginIndexSourceRepository.setCustomSources(lines).getOrThrow()
            }

            "groupchat.defaultselection" -> {
                if (value.isBlank()) {
                    groupChatRepository.updateSettings { it.copy(defaultProviderId = null, defaultModel = null) }
                } else {
                    val parts = value.split("|", limit = 2).map { it.trim() }
                    if (parts.size != 2 || parts.any { it.isEmpty() }) {
                        throw IllegalArgumentException("groupChat.defaultSelection 格式为 providerId|model，清空写空串")
                    }
                    requireProviderId(parts[0])
                    groupChatRepository.updateSettings {
                        it.copy(defaultProviderId = parts[0], defaultModel = parts[1])
                    }
                }
            }
            "groupchat.defaultproviderid", "groupchat.defaultmodel" ->
                throw IllegalArgumentException(
                    "群聊默认模型成对生效，请用 groupChat.defaultSelection 一次写入 providerId|model（清空写空串）"
                )
            "groupchat.replymode" -> groupChatRepository.updateSettings {
                it.copy(replyMode = enumValue<GroupReplyMode>(value))
            }
            "groupchat.maxrounds" -> groupChatRepository.updateSettings { it.copy(maxRounds = int()) }
            "groupchat.maxconcurrent" -> groupChatRepository.updateSettings { it.copy(maxConcurrent = int()) }
            "groupchat.showavatarnickname" -> groupChatRepository.updateSettings {
                it.copy(showAvatarNickname = bool())
            }

            "execution.mode" -> {
                val mode = enumValue<ExecutionMode>(value)
                val backendId = when (mode) {
                    ExecutionMode.LOCAL_PROOT -> ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
                    ExecutionMode.REMOTE_SSH -> ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
                }
                // 与远程连接工具同口径：持久化 + 注册表即时切换，不停当前运行
                // （UI 路径的清理协调器会停全部 Agent，不能在 AI 工具里用）。
                executionModeStore.get().setExecutionMode(mode)
                if (!executionBackendRegistry.get().setActiveBackend(backendId)) {
                    throw IllegalStateException("执行后端切换失败：$backendId 未注册")
                }
            }
            "execution.activebackendid" -> {
                val registry = executionBackendRegistry.get()
                val available = registry.backends.value.map { it.id }
                if (value !in available) {
                    throw IllegalArgumentException(
                        "执行后端不存在：$value，可选：${available.joinToString("/")}"
                    )
                }
                executionModeStore.get().setActiveBackendId(value)
                if (!registry.setActiveBackend(value)) {
                    throw IllegalStateException("执行后端切换失败：$value 未注册")
                }
            }

            "ftp.port" -> saveFtpConfig {
                it.copy(port = int().also { p ->
                    require(p in 1..65535) { "ftp.port 需在 1..65535" }
                })
            }
            "ftp.username" -> saveFtpConfig {
                it.copy(username = value.also { name ->
                    require(name.isNotBlank() && name.length <= 64 &&
                        name.none { ch -> ch.isWhitespace() || ch.isISOControl() }) {
                        "ftp.username 不能为空、不能含空白/控制字符且 <=64 字符"
                    }
                })
            }
            "ftp.password" -> saveFtpConfig {
                it.copy(password = value.also { pw ->
                    require(pw.length >= 8) {
                        "ftp.password 至少 8 位且不能清空（传新口令；当前口令只写不读）"
                    }
                })
            }
            "ftp.anonymous" -> saveFtpConfig { it.copy(anonymous = bool()) }
            "ftp.autostart" -> saveFtpConfig { it.copy(autoStart = bool()) }

            "browser.uapreset" -> {
                val preset = BrowserUserAgentPreset.entries.firstOrNull {
                    it.name.equals(value, ignoreCase = true) || it.id.equals(value, ignoreCase = true)
                } ?: throw IllegalArgumentException(
                    "无效 browser.uaPreset：$value，可选：" +
                        BrowserUserAgentPreset.entries.joinToString("/") { it.name }
                )
                val customUa = context.getSharedPreferences("browser_settings", Context.MODE_PRIVATE)
                    .getString("custom_ua", "").orEmpty()
                browserManager.get().setUserAgent(preset, customUa)
            }
            "browser.customua" -> {
                require(value.length <= 512 && value.none { it.isISOControl() }) {
                    "browser.customUa 需 <=512 字符且不能含控制字符/换行"
                }
                // 写自定义 UA 即切到 CUSTOM 预设才生效（与浏览器内自定义弹窗同口径）；
                // 空串清除自定义值，预设保持 CUSTOM 时回退系统 UA。
                browserManager.get().setUserAgent(BrowserUserAgentPreset.CUSTOM, value)
            }

            "themepack.app" -> setThemePackSlot(ThemePackSlot.APP, value)
            "themepack.icons" -> setThemePackSlot(ThemePackSlot.ICONS, value)
            "themepack.editor" -> setThemePackSlot(ThemePackSlot.EDITOR, value)
            "themepack.terminal" -> setThemePackSlot(ThemePackSlot.TERMINAL, value)
            "themepack.background" -> setThemePackSlot(ThemePackSlot.BACKGROUND, value)
            "themepack.personalization" -> setThemePackSlot(ThemePackSlot.PERSONALIZATION, value)
            "appearance.personalbackgroundhidden" ->
                themePackRepository.get().setPersonalBackgroundHidden(bool())

            // 自动备份口令/明文确认是用户专属决定：只读展示，AI 不得代设/代确认。
            "backup.autoencrypted", "backup.autoplaintextacknowledged" ->
                throw IllegalArgumentException(
                    "该键为只读状态：$key（自动备份口令设置与明文风险确认只能由用户在备份页完成）"
                )
            else -> {
                val tierPart = key.removePrefix("models.subagent.").split(".")
                if (key.startsWith("models.subagent.") && tierPart.size == 2) {
                    val tier = SubagentModelTier.fromToken(tierPart[0])
                        ?: return ToolResult.Error("未知子代理档位：${tierPart[0]}")
                    val current = subagentTierSettings.snapshot()[tier] ?: return ToolResult.Error("读取子代理档位失败")
                    when (tierPart[1]) {
                        "providerid" -> { requireProviderId(value); subagentTierSettings.setSelection(tier, value, current.model) }
                        "model" -> subagentTierSettings.setSelection(tier, current.providerId, value)
                        else -> return ToolResult.Error("未知设置键：$key")
                    }
                } else {
                    return ToolResult.Error("未知设置键：$key")
                }
            }
        }
        // 回读实际生效值再报成功：仓储钳制/归一化（字号、保留份数、群聊上限等）
        // 会让实际值不同于请求值，只报请求值是假成功。
        val canonicalKey = when (key) {
            "general.firstbytetimesec" -> "general.firstbytetimeoutsec"
            "general.streamidletimesec" -> "general.streamidletimeoutsec"
            "general.superislandenabled" -> "superisland.enabled"
            else -> key
        }
        val actual = settingsSnapshot()[canonicalKey]
        val safeMessage = when {
            isMaskedSettingKey(key) || key in SNAPSHOT_MASKED_KEYS -> "已修改 $key"
            actual == null -> "已设置 $key = ${displaySafeValue(value, 200)}"
            else -> {
                val actualRaw = (actual as? JsonPrimitive)?.contentOrNull ?: actual.toString()
                "已设置 $key，当前值 = ${displaySafeValue(actualRaw, 200)}"
            }
        }
        // 权限警告回执：开关写成功但系统权限未授予时明说不会显示，
        // 不让 AI 向用户宣称已开启。位置回执说明贴边/钳制可能改变实际显示位置。
        val warning = when {
            key == "floatingwindow.enabled" && parseBool(value) == true &&
                !Settings.canDrawOverlays(context) ->
                "⚠ 悬浮窗权限未授予，浮窗不会出现；请引导用户在系统设置授予上层显示权限。"
            (key == "superisland.enabled" || key == "general.superislandenabled") &&
                parseBool(value) == true && !notificationsGranted() ->
                "⚠ 通知权限未授予，超级岛会被系统静默丢弃；请引导用户授予通知权限。"
            (key == "superisland.enabled" || key == "general.superislandenabled") &&
                parseBool(value) == true && Build.VERSION.SDK_INT >= 36 &&
                !canPostPromotedNotifications() ->
                "⚠ 流体云/实时更新提升权限未授予，可能只显示普通实时通知。"
            key == "execution.mode" && value.uppercase() == "REMOTE_SSH" ->
                "⚠ 已切远程 SSH 后端；若远程容器档案/连接未配置，后续命令与文件读写会失败，可用 container.activeProfileId 核对当前档案。"
            key == "ftp.anonymous" && parseBool(value) == true ->
                "⚠ FTP 匿名访问已开启：同局域网任何人无需口令即可访问共享目录。"
            key == "ftp.autostart" && parseBool(value) == true ->
                "⚠ FTP 自启动已开启：每次打开软件都会自动监听局域网端口。"
            key == "floatingwindow.positionx" || key == "floatingwindow.positiony" -> {
                val floating = generalSettings.floatingWindowSettingsFlow.first()
                "当前持久化位置 (${floating.positionX}, ${floating.positionY})" +
                    if (floating.edgeDockEnabled) "；贴边收起开启时展开后会自动贴向最近一侧边缘" else ""
            }
            else -> null
        }
        return ToolResult.Success(
            JsonPrimitive(if (warning == null) safeMessage else "$safeMessage\n$warning")
        )
    }

    /** 与超级岛设置页共用同一判定（core.util.SuperIslandPermissions）。 */
    private fun notificationsGranted(): Boolean =
        com.hulicode.core.util.SuperIslandPermissions.notificationsGranted(context)

    private fun canPostPromotedNotifications(): Boolean =
        com.hulicode.core.util.SuperIslandPermissions.canPostPromotedNotifications(context)

    /** 重复惩罚：off/none/空 表示不发送该参数，其余须为 -2..2 的有限数字。 */
    private fun parsePenalty(value: String): Float? = when (value.trim().lowercase()) {
        "", "off", "none", "null", "关闭" -> null
        else -> value.toFloatOrNull()
            // "NaN"/"Infinity" 能被 toFloatOrNull 解析，必须显式拒绝。
            ?.takeIf { it.isFinite() && it in -2f..2f }
            ?: throw IllegalArgumentException("需要 -2..2 的有限数字或 off：$value")
    }

    /** 自动备份改配置后与备份页一致地同步调度/取消周期任务。 */
    private suspend fun saveAutoBackup(
        transform: (com.hulicode.feature.backup.domain.AutoBackupSettings) ->
            com.hulicode.feature.backup.domain.AutoBackupSettings
    ) {
        val updated = transform(autoBackupSettings.settings.first())
        autoBackupSettings.save(updated)
        if (updated.enabled && updated.directoryUri != null) {
            AutoBackupScheduler.schedule(context, updated.frequency)
        } else {
            AutoBackupScheduler.cancel(context)
        }
    }

    /** FTP 配置的当前值快照（口令只在内部流转，永不进工具结果/审批详情）。 */
    private data class FtpConfig(
        val port: Int,
        val username: String,
        val password: String,
        val anonymous: Boolean,
        val autoStart: Boolean
    )

    /**
     * FTP 单键写入：等管理器异步加载落定后以当前全量配置改一项再 saveConfig，
     * 避免加载未完成时用默认值覆盖已存口令/用户名。saveConfig 对弱口令是
     * 静默拒绝（只写 errorMessage），写后必须回读核对，不得报假成功。
     */
    private suspend fun saveFtpConfig(transform: (FtpConfig) -> FtpConfig) {
        val ftp = ftpServerManager.get()
        withTimeoutOrNull(3_000) { ftp.password.first { it.isNotBlank() } }
            ?: throw IllegalStateException("FTP 配置加载超时，未做修改")
        val current = FtpConfig(
            port = ftp.port.value,
            username = ftp.username.value,
            password = ftp.password.value,
            anonymous = ftp.isAnonymous.value,
            autoStart = ftp.autoStart.value
        )
        val updated = transform(current)
        ftp.saveConfig(
            updated.port, updated.username, updated.password,
            updated.anonymous, updated.autoStart
        )
        val applied = ftp.port.value == updated.port &&
            ftp.username.value == updated.username &&
            ftp.password.value == updated.password &&
            ftp.isAnonymous.value == updated.anonymous &&
            ftp.autoStart.value == updated.autoStart
        if (!applied) {
            throw IllegalStateException(
                "FTP 配置保存被拒绝：${ftp.errorMessage.value ?: "回读与请求不一致"}"
            )
        }
    }

    /** 主题包槽位写入：builtin/空串恢复内置，其余须为已启用插件的包标识。 */
    private suspend fun setThemePackSlot(slot: ThemePackSlot, rawValue: String) {
        val value = rawValue.trim()
        if (value.isEmpty() || value.equals("builtin", ignoreCase = true) ||
            value.equals("default", ignoreCase = true) || value.equals("none", ignoreCase = true)
        ) {
            themePackRepository.get().resetSlot(slot)
            return
        }
        pluginManager.ensureLoaded()
        val themes = pluginManager.plugins.value.filter { it.isActive }
            .flatMap { it.content.themes }
        val theme = themes.firstOrNull { it.key == value }
            ?: throw IllegalArgumentException(
                "主题包不存在或所属插件未启用：$value（先 list_theme_packs 确认，" +
                    "可选：${themes.joinToString("/") { it.key }.ifBlank { "无" }}）"
            )
        if (!theme.spec.supplies(slot)) {
            throw IllegalArgumentException(
                "主题包 $value 不提供 ${slot.name} 槽位（提供：" +
                    ThemePackSlot.entries.filter { theme.spec.supplies(it) }
                        .joinToString("/") { it.name } + "）"
            )
        }
        if (!pluginManager.applyTheme(theme, setOf(slot))) {
            throw IllegalStateException("主题包应用失败：$value -> ${slot.name}（包资源可能已失效）")
        }
    }

    private suspend fun listThemePacks(): ToolResult {
        pluginManager.ensureLoaded()
        val themePacks = themePackRepository.get()
        val selection = themePacks.appearanceFlow.first().selection
        fun slotValue(slot: ThemePackSlot): String = selection.packs[slot]?.key ?: "builtin"
        return ToolResult.Success(buildJsonObject {
            put("slots", buildJsonObject {
                put("app", slotValue(ThemePackSlot.APP))
                put("icons", slotValue(ThemePackSlot.ICONS))
                put("editor", slotValue(ThemePackSlot.EDITOR))
                put("terminal", slotValue(ThemePackSlot.TERMINAL))
                put("background", slotValue(ThemePackSlot.BACKGROUND))
                put("personalization", slotValue(ThemePackSlot.PERSONALIZATION))
            })
            put("personalBackgroundHidden", themePacks.personalBackgroundHiddenFlow.first())
            put("packs", buildJsonArray {
                pluginManager.plugins.value.forEach { plugin ->
                    plugin.content.themes.forEach { theme ->
                        add(buildJsonObject {
                            put("key", theme.key)
                            put("pluginId", theme.pluginId)
                            put("themeId", theme.localId)
                            put("name", theme.spec.name)
                            put("pluginActive", plugin.isActive)
                            put("slots", JsonArray(
                                ThemePackSlot.entries.filter { theme.spec.supplies(it) }
                                    .map { JsonPrimitive(it.name.lowercase()) }
                            ))
                        })
                    }
                }
            })
            put("note", "用 set_setting themePack.app/icons/editor/terminal/background/personalization 写包 key 应用到单槽位，写 builtin 恢复内置（personalization 写 builtin 把卡片/导航透明度、模糊、圆角、液态玻璃、导航风格、字体倍率连同明暗/配色/自定义四色/背景不透明度恢复默认）；只有 pluginActive=true 的包可应用。personalization 槽位是主题包打包的个性化调节（透明度/圆角/液态玻璃/导航风格/明暗/配色方案/自定义四色/背景透明度/字体），应用时逐项落盘、未提供的项保持当前值。")
        })
    }

    private suspend fun listPrompts(): ToolResult {
        val projectRoot = workspacePathSource.get().currentPath()
        val fragments = withContext(Dispatchers.IO) { promptFragmentCatalog.list(projectRoot) }
        return ToolResult.Success(buildJsonObject {
            put("builtinDisabled", promptFragmentCatalog.isBuiltinDisabled())
            put("prompts", buildJsonArray {
                fragments.forEach { fragment ->
                    add(buildJsonObject {
                        put("number", fragment.number)
                        put("title", fragment.title)
                        put("source", fragment.source.name)
                        put("editable", fragment.editable)
                        put("description", fragment.description)
                        put("contentChars", fragment.content.length)
                        // 自定义片段回全文供编辑；内置/本地只给摘要，避免整段系统
                        // 提示词重复灌进上下文（其内容本就在系统提示词里）。
                        if (fragment.editable) {
                            put("content", fragment.content.take(20_000))
                            if (fragment.content.length > 20_000) put("contentTruncated", true)
                        }
                    })
                }
            })
        })
    }

    private suspend fun savePrompt(args: Map<String, JsonElement>): ToolResult {
        val number = args.intArg("prompt_number")
            ?: return ToolResult.Error("save_prompt 缺少 prompt_number（0-99）")
        if (number !in 0..99) return ToolResult.Error("prompt_number 需在 0-99：$number")
        val content = (args["prompt_content"] as? JsonPrimitive)?.contentOrNull
            ?: return ToolResult.Error("save_prompt 缺少 prompt_content")
        if (content.length > 32_000) {
            return ToolResult.Error("prompt_content 过长（<=32000 字符）：${content.length}")
        }
        val target = when (args.stringArg("prompt_scope")?.lowercase()) {
            null -> null
            "global" -> PromptFragmentSource.GLOBAL
            "project" -> PromptFragmentSource.PROJECT
            else -> return ToolResult.Error("prompt_scope 只能 global 或 project")
        }
        val projectRoot = workspacePathSource.get().currentPath()
        if (target == PromptFragmentSource.PROJECT && projectRoot.isBlank()) {
            return ToolResult.Error("当前没有工作区，项目层不可写；改用 prompt_scope=global")
        }
        val existing = withContext(Dispatchers.IO) {
            promptFragmentCatalog.fragment(number, projectRoot)
        }
        val title = args.stringArg("prompt_title") ?: existing?.title ?: "fragment"
        val saved = withContext(Dispatchers.IO) {
            promptFragmentCatalog.saveOverride(number, title, content, projectRoot, target)
        }
        if (!saved) return ToolResult.Error("提示词片段 $number 保存失败")
        val after = withContext(Dispatchers.IO) {
            promptFragmentCatalog.fragment(number, projectRoot)
        }
        if (after == null || after.content != content) {
            return ToolResult.Error("提示词片段 $number 保存后回读不一致，请 list_prompts 核对")
        }
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("number", number)
            put("title", after.title)
            put("source", after.source.name)
            put("contentChars", after.content.length)
        })
    }

    private suspend fun deletePrompt(args: Map<String, JsonElement>): ToolResult {
        val number = args.intArg("prompt_number")
            ?: return ToolResult.Error("delete_prompt 缺少 prompt_number（0-99）")
        if (number !in 0..99) return ToolResult.Error("prompt_number 需在 0-99：$number")
        val projectRoot = workspacePathSource.get().currentPath()
        val existing = withContext(Dispatchers.IO) {
            promptFragmentCatalog.fragment(number, projectRoot)
        } ?: return ToolResult.Error("提示词片段不存在：$number")
        if (!existing.editable) {
            return ToolResult.Error(
                "提示词片段 $number 当前为 ${existing.source.name} 来源、没有自定义覆盖可删；" +
                    "要改内容用 save_prompt 写覆盖，要整体禁用内置用 prompts.disableBuiltin"
            )
        }
        val deleted = withContext(Dispatchers.IO) {
            promptFragmentCatalog.deleteOverride(number, projectRoot)
        }
        if (!deleted) return ToolResult.Error("提示词片段 $number 覆盖删除失败")
        val after = withContext(Dispatchers.IO) {
            promptFragmentCatalog.fragment(number, projectRoot)
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("number", number)
            put("title", existing.title)
            put("fallbackSource", after?.source?.name ?: "NONE")
        })
    }

    private suspend fun listGroupAgents(): ToolResult {
        groupChatRepository.ensureLoaded()
        val agents = groupChatRepository.snapshot.value.agents
        return ToolResult.Success(buildJsonObject {
            put("agents", buildJsonArray {
                agents.forEach { agent ->
                    add(buildJsonObject {
                        put("id", agent.id)
                        put("name", agent.name)
                        put("avatar", agent.avatar)
                        put("hasAvatarImage", !agent.avatarImagePath.isNullOrBlank())
                        put("colorArgb", agent.colorArgb)
                        put("description", agent.description)
                        put("systemPrompt", agent.systemPrompt.take(8_000))
                        if (agent.systemPrompt.length > 8_000) {
                            put("systemPromptTruncated", true)
                            put("systemPromptChars", agent.systemPrompt.length)
                        }
                        put("providerId", agent.providerId)
                        put("model", agent.model)
                        put("skills", JsonArray(agent.skills.map { JsonPrimitive(it) }))
                        put("enabled", agent.enabled)
                        put("proactive", agent.proactive)
                        put("speakFrequency", agent.speakFrequency.name)
                        put("builtin", agent.builtin)
                    })
                }
            })
        })
    }

    private suspend fun saveGroupAgent(args: Map<String, JsonElement>): ToolResult {
        val obj = args.configObject()
            ?: return ToolResult.Error("save_group_agent 缺少合法 config（JSON 字符串或对象）")
        val allowedKeys = setOf(
            "id", "name", "avatar", "description", "systemPrompt", "providerId",
            "model", "skills", "enabled", "proactive", "speakFrequency", "colorArgb"
        )
        val unknown = obj.keys - allowedKeys
        if (unknown.isNotEmpty()) {
            return ToolResult.Error("save_group_agent 不支持字段：${unknown.joinToString(", ")}")
        }
        fun string(key: String): String? {
            val raw = obj[key] ?: return null
            if (raw is JsonNull) return ""
            return (raw as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalArgumentException("$key 必须是字符串")
        }
        fun bool(key: String): Boolean? {
            val raw = obj[key] ?: return null
            return (raw as? JsonPrimitive)?.contentOrNull?.let(::parseBool)
                ?: throw IllegalArgumentException("$key 必须是布尔值")
        }
        groupChatRepository.ensureLoaded()
        val id = args.stringArg("agent_id") ?: string("id")?.takeIf { it.isNotBlank() }
        val existing = id?.let { aid ->
            groupChatRepository.snapshot.value.agents.firstOrNull { it.id == aid }
        }
        if (id != null && existing == null) {
            return ToolResult.Error("群聊智能体不存在：$id（新建请省略 id/agent_id）")
        }
        val name = string("name") ?: existing?.name
            ?: return ToolResult.Error("save_group_agent 新建需要 config.name")
        if (name.isBlank()) return ToolResult.Error("name 不能为空")
        val providerId = string("providerId") ?: existing?.providerId
        if (!providerId.isNullOrBlank() && providerRepository.getProviderById(providerId) == null) {
            return ToolResult.Error("提供商不存在：$providerId（先 list_providers 确认；清空写空串跟随默认）")
        }
        val skills = obj["skills"]?.let { raw ->
            (raw as? JsonArray)?.map {
                (it as? JsonPrimitive)?.contentOrNull
                    ?: return ToolResult.Error("skills 数组元素必须都是字符串")
            } ?: return ToolResult.Error("skills 必须是字符串数组")
        }
        val colorArgb = obj["colorArgb"]?.let { raw ->
            (raw as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.toInt()
                ?: return ToolResult.Error("colorArgb 必须是整数（ARGB）")
        }
        val base = existing ?: GroupAgentProfile(id = "", name = name)
        val saved = groupChatRepository.saveAgent(
            base.copy(
                name = name,
                avatar = string("avatar") ?: base.avatar,
                description = string("description") ?: base.description,
                systemPrompt = string("systemPrompt") ?: base.systemPrompt,
                providerId = providerId?.takeIf { it.isNotBlank() },
                model = (string("model") ?: base.model)?.takeIf { it.isNotBlank() },
                skills = skills ?: base.skills,
                enabled = bool("enabled") ?: base.enabled,
                proactive = bool("proactive") ?: base.proactive,
                speakFrequency = string("speakFrequency")
                    ?.let { enumValue<GroupSpeakFrequency>(it) } ?: base.speakFrequency,
                colorArgb = colorArgb ?: base.colorArgb
            )
        )
        // 仓储在智能体数量达上限时静默拒绝新增：回读确认真的落盘。
        val persisted = groupChatRepository.snapshot.value.agents
            .firstOrNull { it.id == saved.id }
        if (persisted == null) {
            return ToolResult.Error("群聊智能体保存被拒绝（数量可能已达上限），请 list_group_agents 核对")
        }
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", existing == null)
            put("id", persisted.id)
            put("name", persisted.name)
            put("enabled", persisted.enabled)
            put("builtin", persisted.builtin)
        })
    }

    private suspend fun deleteGroupAgent(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("agent_id")
            ?: args.configObject()?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return ToolResult.Error("delete_group_agent 缺少 agent_id")
        groupChatRepository.ensureLoaded()
        val existing = groupChatRepository.snapshot.value.agents.firstOrNull { it.id == id }
            ?: return ToolResult.Error("群聊智能体不存在：$id")
        if (existing.builtin) {
            return ToolResult.Error("内置群聊智能体不能删除：${existing.name}（可 save_group_agent 修改或 enabled=false 停用）")
        }
        groupChatRepository.deleteAgent(id)
        if (groupChatRepository.snapshot.value.agents.any { it.id == id }) {
            return ToolResult.Error("群聊智能体删除失败：$id")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("id", id)
            put("name", existing.name)
        })
    }

    private fun listSubagents(): ToolResult {
        val repo = agentDefinitionRepository.get()
        val disabled = repo.disabledNames()
        // 未合并清单：同名跨作用域各一条，shadowed 表示被更高优先级作用域盖住
        // （派发时项目级优先于全局、自建优先于插件）。
        val entries = repo.listAllByScope()
        val priority = mapOf(
            AgentDefinitionScope.PROJECT to 0,
            AgentDefinitionScope.GLOBAL to 1,
            AgentDefinitionScope.PLUGIN to 2
        )
        val winners = entries.groupBy { it.definition.name.lowercase() }
            .mapValues { (_, group) -> group.minBy { priority[it.scope] ?: 3 }.scope }
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "subagents",
                    buildJsonArray {
                        entries.forEach { entry ->
                            val key = entry.definition.name.lowercase()
                            add(
                                buildJsonObject {
                                    put("name", entry.definition.name)
                                    put("description", entry.definition.description)
                                    put("scope", entry.scope.name.lowercase())
                                    put("enabled", key !in disabled)
                                    put("disabledInScope", key in repo.disabledNames(entry.scope))
                                    put("shadowed", winners[key] != entry.scope)
                                    put("providerId", entry.definition.providerId)
                                    put("model", entry.definition.model)
                                }
                            )
                        }
                    }
                )
            }
        )
    }

    private fun setSubagentEnabled(args: Map<String, JsonElement>): ToolResult {
        val name = args.stringArg("subagent_name")?.trim().orEmpty()
        if (name.isEmpty()) return ToolResult.Error("set_subagent_enabled 缺少 subagent_name")
        val enabled = args.boolArg("enabled")
            ?: return ToolResult.Error("set_subagent_enabled 需要 enabled 参数（true/false）")
        val scope = when (parseScopeArg(args)) {
            "project" -> AgentDefinitionScope.PROJECT
            else -> AgentDefinitionScope.GLOBAL
        }
        val repo = agentDefinitionRepository.get()
        val sameName = repo.listAllByScope().filter {
            it.definition.name.equals(name, ignoreCase = true)
        }
        if (sameName.isEmpty()) return ToolResult.Error("未找到子代理：$name")
        val entry = sameName.firstOrNull { it.scope == scope }
            ?: return ToolResult.Error(
                if (sameName.all { it.scope == AgentDefinitionScope.PLUGIN }) {
                    "子代理 $name 由插件提供，请通过启停对应插件管理"
                } else {
                    "子代理 $name 不在 ${scope.name.lowercase()} 作用域（现有作用域：" +
                        sameName.joinToString(", ") { it.scope.name.lowercase() } + "）"
                }
            )
        repo.setDisabled(entry.definition.name, !enabled, scope)
        // 回执报实际生效状态：另一作用域仍禁用时，启用本作用域并不等于已启用。
        val effectiveEnabled = entry.definition.name.lowercase() !in repo.disabledNames()
        return ToolResult.Success(
            buildJsonObject {
                put("subagentName", entry.definition.name)
                put("scope", scope.name.lowercase())
                put("enabled", effectiveEnabled)
                if (enabled && !effectiveEnabled) {
                    put("note", "已在本作用域启用，但另一作用域仍禁用该子代理，需一并启用才生效")
                }
            }
        )
    }

    /**
     * 权限规则只读查看：AI 不得给自己新增 ALLOW 规则（提权面），
     * 工具开关仍走 set_tool_enabled 的整工具 DENY。规则增删由用户在设置页完成。
     */
    private suspend fun listPermissionRules(): ToolResult {
        fun rulesJson(rules: List<PermissionRule>) = buildJsonArray {
            rules.forEach { rule ->
                add(
                    buildJsonObject {
                        put("toolName", rule.toolName)
                        // 只读免确认：pattern 可能内嵌路径/令牌，脱敏后回显。
                        put("pattern", displaySafeValue(rule.pattern, 200))
                        put("decision", rule.decision.name)
                    }
                )
            }
        }
        return ToolResult.Success(
            buildJsonObject {
                put("global", rulesJson(permissionRulesRepository.get().globalRulesFlow.first()))
                put("project", rulesJson(permissionRulesRepository.get().currentProjectRulesFlow.first()))
                put("projectName", permissionRulesRepository.get().currentProjectNameFlow.first())
            }
        )
    }

    /**
     * 容器档案只读查看：env 只报键名；extraBindings/extraArgs 原文可能含
     * 宿主路径与内嵌令牌（如 --env TOKEN=…），只报数量与脱敏摘要。
     * 切换用 container.activeProfileId 等键。
     */
    private suspend fun listContainerProfiles(): ToolResult {
        val activeId = containerSettings.activeProfileIdFlow.first()
        val defaultId = containerSettings.defaultContainerIdFlow.first()
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "profiles",
                    buildJsonArray {
                        containerSettings.customProfilesFlow.first().forEach { profile ->
                            add(
                                buildJsonObject {
                                    put("id", profile.id)
                                    put("name", profile.name)
                                    put("mode", profile.mode.name)
                                    put("runtime", profile.runtime.name)
                                    put("builtin", profile.isBuiltin)
                                    put("active", profile.id == activeId)
                                    put("isDefault", profile.id == defaultId)
                                    put("shellPath", profile.shellPath)
                                    put(
                                        "rootfsSource",
                                        when (profile.rootfsSource) {
                                            is RootfsSource.Asset -> "asset"
                                            is RootfsSource.LocalFile -> "local_file"
                                            is RootfsSource.RemoteSsh -> "remote_ssh"
                                        }
                                    )
                                    // 只读免确认：绑定/参数原文含宿主路径与内嵌令牌，
                                    // 且无对应写 action，只报数量不回原文。
                                    put("extraBindingCount", profile.extraBindings.size)
                                    put("extraArgCount", profile.extraArgs.size)
                                    put("envKeys", JsonArray(profile.env.keys.map { JsonPrimitive(it) }))
                                }
                            )
                        }
                    }
                )
            }
        )
    }

    /** 指向某提供商的设置引用（删除时一并清除，审批时先列给用户看）。 */
    private suspend fun providerReferenceLabels(id: String): List<String> {
        val labels = mutableListOf<String>()
        if (defaultModelSettings.getDefaultProviderId() == id) labels += "默认模型"
        if (visionModelSettings.getVisionProviderId() == id) labels += "识图模型"
        if (compactionModelSettings.getCompactionProviderId() == id) labels += "压缩模型"
        if (titleModelSettings.getTitleProviderId() == id) labels += "标题模型"
        if (imageGenModelSettings.getImageGenProviderId() == id) labels += "生图模型"
        subagentTierSettings.snapshot()
            .filterValues { it.providerId == id }
            .keys.forEach { labels += "子代理档位 ${it.apiValue}" }
        if (reasoningLoopSettings.judgeProviderIdFlow.first() == id) labels += "深度思考辅助判定模型"
        groupChatRepository.ensureLoaded()
        if (groupChatRepository.snapshot.value.settings.defaultProviderId == id) {
            labels += "AI 群聊默认模型"
        }
        val groupAgents = groupChatRepository.snapshot.value.agents.count { it.providerId == id }
        if (groupAgents > 0) labels += "AI 群聊智能体绑定模型（$groupAgents 个）"
        val sessions = sessionUseCase.getAllStandardSessionsFlow().first()
            .count { it.providerId == id }
        if (sessions > 0) labels += "会话绑定模型（$sessions 个）"
        return labels
    }

    private suspend fun clearProviderReferences(id: String) {
        if (defaultModelSettings.getDefaultProviderId() == id) defaultModelSettings.clear()
        if (visionModelSettings.getVisionProviderId() == id) visionModelSettings.clear()
        if (compactionModelSettings.getCompactionProviderId() == id) compactionModelSettings.clear()
        if (titleModelSettings.getTitleProviderId() == id) titleModelSettings.clear()
        if (imageGenModelSettings.getImageGenProviderId() == id) imageGenModelSettings.clear()
        subagentTierSettings.clearTiersUsingProvider(id)
        if (reasoningLoopSettings.judgeProviderIdFlow.first() == id) {
            reasoningLoopSettings.clearJudgeModel()
        }
        // 群聊默认模型 + 各智能体绑定、会话绑定一并清理：此前只清默认模型，
        // 智能体/会话仍指向已删提供商，运行时才失败（清理不全）。
        groupChatRepository.clearProviderReferences(id)
        sessionUseCase.getAllStandardSessionsFlow().first()
            .filter { it.providerId == id }
            .forEach { sessionUseCase.updateProviderModel(it.id, null, null) }
    }

    /**
     * apiKeys 多 Key 解析（create/update 共用）：元素为字符串 Key，或
     * {value, weight?, baseUrl?} 对象。只写不读：掩码占位拒绝，错误文案
     * 不回显 Key 值本身。
     */
    private fun parseProviderKeys(obj: JsonObject): List<ProviderKey>? {
        val raw = obj["apiKeys"] ?: return null
        val array = raw as? JsonArray
            ?: throw IllegalArgumentException("apiKeys 必须是数组（字符串或 {value,weight,baseUrl} 对象）")
        if (array.size > 64) throw IllegalArgumentException("apiKeys 最多 64 条")
        return array.mapIndexed { index, element ->
            val key = when (element) {
                is JsonPrimitive -> ProviderKey(
                    element.contentOrNull?.trim().orEmpty()
                )
                is JsonObject -> {
                    val unknown = element.keys - setOf("value", "weight", "baseUrl")
                    if (unknown.isNotEmpty()) {
                        throw IllegalArgumentException(
                            "apiKeys[$index] 不支持字段：${unknown.joinToString(", ")}"
                        )
                    }
                    val weight = element["weight"]?.let {
                        (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                            ?.takeIf { w -> w in 0..1_000_000 }
                            ?: throw IllegalArgumentException("apiKeys[$index].weight 必须是 0..1000000 整数")
                    } ?: 1
                    val baseUrl = (element["baseUrl"] as? JsonPrimitive)?.contentOrNull
                        ?.trim().orEmpty()
                    if (baseUrl.isNotEmpty()) {
                        val uri = runCatching { java.net.URI(baseUrl) }.getOrNull()
                        if (uri == null || (uri.scheme != "http" && uri.scheme != "https") ||
                            uri.host.isNullOrBlank()
                        ) {
                            throw IllegalArgumentException("apiKeys[$index].baseUrl 必须是 http(s) 地址")
                        }
                    }
                    ProviderKey(
                        value = (element["value"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                        weight = weight,
                        baseUrl = baseUrl
                    )
                }
                else -> throw IllegalArgumentException("apiKeys[$index] 必须是字符串或对象")
            }
            if (key.value.isBlank()) {
                throw IllegalArgumentException("apiKeys[$index] 的 Key 不能为空（清空多 Key 传空数组）")
            }
            if (key.value == "******" || key.value.contains("••••")) {
                throw IllegalArgumentException("apiKeys[$index] 是掩码占位，不能写回；传真实新 Key 或省略 apiKeys")
            }
            key
        }
    }

    /** vendorProfileId 校验：空串清除，非空必须是已知厂商档案 id。 */
    private fun validateVendorProfileId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (ProviderProfiles.byId(value) == null) {
            throw IllegalArgumentException(
                "未知 vendorProfileId：$value，可选：" +
                    ProviderProfiles.all.joinToString("/") { it.id }
            )
        }
        return value
    }

    private suspend fun createProvider(args: Map<String, JsonElement>): ToolResult {
        val obj = args.configObject()
            ?: return ToolResult.Error("create_provider 缺少合法 config（JSON 字符串或对象）")
        // 字段面与 update_provider 对齐：建时即可设代理/headers/多 Key 等，
        // 不必建完再 update 一次。
        val allowedKeys = setOf(
            "id", "name", "type", "baseUrl", "defaultModel", "models",
            "selectedModel", "apiKey", "apiKeys", "isEnabled", "useFullUrl",
            "useResponseApi", "useResponseWebSocket", "multiKeyEnabled",
            "keyRotationStrategy", "keyCooldownMinutes", "keySwitchStatusCodes",
            "maxConcurrentRequests", "anthropicCacheBreakpoints", "openaiChatCacheKey",
            "dashboardScriptPath", "dashboardRefreshInterval", "customHeaders",
            "scriptParams", "sortOrder", "vendorProfileId",
            "proxyEnabled", "proxyType", "proxyHost", "proxyPort",
            "proxyUsername", "proxyPassword"
        )
        val unknown = obj.keys - allowedKeys
        if (unknown.isNotEmpty()) {
            return ToolResult.Error("create_provider 不支持字段：${unknown.joinToString(", ")}")
        }
        fun string(key: String): String? =
            (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        fun bool(key: String, default: Boolean): Boolean? {
            val raw = obj[key] ?: return default
            return (raw as? JsonPrimitive)?.contentOrNull?.let(::parseBool)
        }
        fun int(key: String): Int? {
            val raw = obj[key] ?: return null
            return (raw as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: throw IllegalArgumentException("$key 必须是整数")
        }
        fun stringMap(key: String): Map<String, String>? {
            val raw = obj[key] ?: return null
            val map = raw as? JsonObject
                ?: throw IllegalArgumentException("$key 必须是字符串键值对象")
            return map.mapValues { (k, v) ->
                val value = v.jsonPrimitive.contentOrNull
                    ?: throw IllegalArgumentException("$key.$k 的值必须是字符串")
                if (value == "******" || value.contains("••••")) {
                    throw IllegalArgumentException("$key.$k 是掩码占位，不能写回；传真实新值或省略")
                }
                value
            }
        }
        val name = string("name") ?: return ToolResult.Error("create_provider 需要 config.name")
        if (name.length > 80) return ToolResult.Error("create_provider config.name 过长（<=80）")
        val type = string("type")?.let {
            runCatching { enumValue<ProviderType>(it) }.getOrNull()
        } ?: return ToolResult.Error("create_provider 需要合法 config.type（OPENAI/ANTHROPIC/GEMINI）")
        val baseUrl = string("baseUrl") ?: return ToolResult.Error("create_provider 需要 config.baseUrl")
        val baseUri = runCatching { java.net.URI(baseUrl) }.getOrNull()
        if (baseUri == null || (baseUri.scheme != "http" && baseUri.scheme != "https") ||
            baseUri.host.isNullOrBlank()
        ) {
            return ToolResult.Error("create_provider config.baseUrl 必须是 http(s) 地址：${displaySafeValue(baseUrl)}")
        }
        val apiKey = string("apiKey").orEmpty()
        if (apiKey == "******" || apiKey.contains("••••")) {
            return ToolResult.Error("apiKey 是掩码占位，不能写回；传真实新 Key 或省略")
        }
        val defaultModel = string("defaultModel").orEmpty()
        val id = args.stringArg("provider_id") ?: string("id")
            ?: "custom-" + java.util.UUID.randomUUID().toString().take(8)
        if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) {
            return ToolResult.Error("提供商 ID 不合法（字母/数字/._-，<=64）：$id")
        }
        if (providerRepository.getProviderById(id) != null) {
            return ToolResult.Error("提供商 ID 已存在：$id（改现有配置用 update_provider）")
        }
        val modelsRaw = obj["models"]
        val models = when {
            modelsRaw == null -> emptyList()
            modelsRaw is JsonArray -> {
                val parsed = modelsRaw.map {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { m -> m.isNotBlank() }
                        ?: return ToolResult.Error("create_provider config.models 元素必须是非空字符串")
                }
                parsed.distinct()
            }
            else -> return ToolResult.Error("create_provider config.models 必须是字符串数组")
        }
        val isEnabled = bool("isEnabled", true)
            ?: return ToolResult.Error("create_provider config.isEnabled 必须是布尔值")
        val useFullUrl = bool("useFullUrl", false)
            ?: return ToolResult.Error("create_provider config.useFullUrl 必须是布尔值")
        val useResponseApi = bool("useResponseApi", false)
            ?: return ToolResult.Error("create_provider config.useResponseApi 必须是布尔值")
        val selectedModel = string("selectedModel") ?: defaultModel
        // 默认/选中模型不在列表里时补进列表，避免建出选不中的提供商。
        val allModels = (models + listOf(defaultModel, selectedModel))
            .filter { it.isNotBlank() }.distinct()
        val proxyPassword = string("proxyPassword").orEmpty()
        if (proxyPassword == "******" || proxyPassword.contains("••••")) {
            return ToolResult.Error("proxyPassword 是掩码占位，不能写回；传真实新值或省略")
        }
        val proxyPort = int("proxyPort") ?: 0
        if (proxyPort !in 0..65535) return ToolResult.Error("proxyPort 必须在 0..65535：$proxyPort")
        val cooldown = int("keyCooldownMinutes") ?: 5
        if (cooldown < 0) return ToolResult.Error("keyCooldownMinutes 不能为负：$cooldown")
        val refresh = int("dashboardRefreshInterval") ?: 5
        if (refresh < 0) return ToolResult.Error("dashboardRefreshInterval 不能为负：$refresh")
        val maxConcurrent = int("maxConcurrentRequests")
            ?: com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
        if (maxConcurrent !in 0..256) {
            return ToolResult.Error("maxConcurrentRequests 必须在 0..256（0 表示不限）：$maxConcurrent")
        }
        val sortOrder = int("sortOrder") ?: -1
        if (sortOrder < -1) return ToolResult.Error("sortOrder 需 >= -1（-1 表示排到末尾）：$sortOrder")
        val statusCodes = (obj["keySwitchStatusCodes"] as? JsonArray)?.map { element ->
            (element as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
                ?.takeIf { it in 100..599 }
                ?: return ToolResult.Error("keySwitchStatusCodes 元素必须是 100..599 的状态码")
        } ?: emptyList()
        if (obj.containsKey("keySwitchStatusCodes") && obj["keySwitchStatusCodes"] !is JsonArray) {
            return ToolResult.Error("keySwitchStatusCodes 必须是状态码数组")
        }
        fun boolField(key: String, default: Boolean): Boolean =
            bool(key, default) ?: throw IllegalArgumentException("$key 必须是布尔值")
        val provider = AIProviderConfig(
            id = id,
            name = name,
            type = type,
            apiKey = apiKey,
            multiKeyEnabled = boolField("multiKeyEnabled", false),
            apiKeys = parseProviderKeys(obj) ?: emptyList(),
            keyRotationStrategy = string("keyRotationStrategy")
                ?.let { enumValue<KeyRotationStrategy>(it) } ?: KeyRotationStrategy.SEQUENTIAL,
            keyCooldownMinutes = cooldown,
            keySwitchStatusCodes = statusCodes,
            maxConcurrentRequests = maxConcurrent,
            baseUrl = baseUrl,
            defaultModel = defaultModel,
            models = allModels,
            selectedModel = selectedModel,
            isEnabled = isEnabled,
            useFullUrl = useFullUrl,
            useResponseApi = useResponseApi,
            useResponseWebSocket = boolField("useResponseWebSocket", false),
            anthropicCacheBreakpoints = boolField("anthropicCacheBreakpoints", true),
            openaiChatCacheKey = boolField("openaiChatCacheKey", false),
            dashboardScriptPath = string("dashboardScriptPath").orEmpty(),
            dashboardRefreshInterval = refresh,
            customHeaders = stringMap("customHeaders") ?: emptyMap(),
            sortOrder = sortOrder,
            proxyEnabled = boolField("proxyEnabled", false),
            proxyType = string("proxyType")?.let { enumValue<ProxyType>(it) } ?: ProxyType.HTTP,
            proxyHost = string("proxyHost").orEmpty(),
            proxyPort = proxyPort,
            proxyUsername = string("proxyUsername").orEmpty(),
            proxyPassword = proxyPassword,
            scriptParams = stringMap("scriptParams") ?: emptyMap(),
            vendorProfileId = validateVendorProfileId(string("vendorProfileId"))
        ).sanitized()
        // 免费条目传并发 0/256、Responses/WebSocket 开关时先清洗再保存，
        // 回读按清洗后值核对，不报假不一致（实际已保存却报错）。
        providerRepository.saveProvider(provider)
        val saved = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("提供商保存后回读失败：$id")
        if (saved.name != provider.name || saved.type != provider.type ||
            saved.baseUrl != provider.baseUrl ||
            saved.isEnabled != provider.isEnabled || saved.apiKeys.size != provider.apiKeys.size ||
            saved.maxConcurrentRequests != provider.maxConcurrentRequests ||
            saved.useResponseApi != provider.useResponseApi ||
            saved.useResponseWebSocket != provider.useResponseWebSocket ||
            saved.hasUsableApiKey != provider.hasUsableApiKey
        ) {
            return ToolResult.Error("提供商保存后回读与请求不一致：$id（请 list_providers 核对）")
        }
        return ToolResult.Success(
            buildJsonObject {
                put("created", true)
                put("providerId", saved.id)
                put("name", saved.name)
                put("enabled", saved.isEnabled)
                put("hasApiKey", saved.hasUsableApiKey)
                put("apiKeyCount", saved.apiKeys.size)
            }
        )
    }

    private suspend fun deleteProvider(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("provider_id")
            ?: return ToolResult.Error("delete_provider 缺少 provider_id")
        val provider = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("未找到提供商：$id")
        if (PluginProviderIds.isPluginId(id)) {
            return ToolResult.Error(
                "提供商 $id 由插件 ${PluginProviderIds.pluginIdOf(id)} 注册，删除后会被插件重新注册；" +
                    "请经 set_plugin_enabled 停用或 uninstall_plugin 卸载对应插件"
            )
        }
        val clearedRefs = providerReferenceLabels(id)
        // 先清引用再删本体：清引用中途失败时提供商还在，可重试；
        // 此前先删后清，失败时报错误但提供商已没、引用残留。
        clearProviderReferences(id)
        providerRepository.deleteProvider(id)
        if (providerRepository.getProviderById(id) != null) {
            return ToolResult.Error("删除提供商失败（回读仍存在，引用已清除）：$id")
        }
        return ToolResult.Success(
            buildJsonObject {
                put("deleted", true)
                put("providerId", id)
                put("name", provider.name)
                put("clearedReferences", JsonArray(clearedRefs.map { JsonPrimitive(it) }))
            }
        )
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
                put("repository", displaySafeValue(plugin.repository, 200))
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
        // 只装审批阶段预览并展示过权限清单的那份暂存包：执行时重新下载/读取
        // 会让批准与实际安装的包不一致（TOCTOU 换包）。无暂存（预览失败/过期/
        // 未经审批）一律报错重走审批，不静默重下。
        val approved = approvedInstalls.remove(installFingerprint(args))
            ?: return ToolResult.Error(
                "插件包未经审批预览或预览已失效，请重新发起 install_plugin 并在审批中核对权限清单"
            )
        if (System.currentTimeMillis() > approved.expiresAtMs) {
            pluginManager.discard(approved.token)
            return ToolResult.Error("插件审批预览已过期，请重新发起 install_plugin")
        }
        if (pluginId.isNotBlank() && approved.manifestId != pluginId) {
            pluginManager.discard(approved.token)
            return ToolResult.Error("插件 ID 不匹配：期望 $pluginId，实际 ${approved.manifestId}")
        }
        return when (val installed = pluginManager.install(approved.token, approved.origin)) {
            is PluginInstallResult.Failed ->
                ToolResult.Error("安装失败：${pluginErrorText(installed.error)}")
            is PluginInstallResult.Installed -> {
                if (approved.installedVersion != null) {
                    // 同 ID 替换换包：清旧包全部授权且不自动启用（审批已明示）。
                    pluginGrants.get().revokeAll(installed.pluginId)
                }
                val effectiveEnable = enable && approved.installedVersion == null
                // 启用结果必须核对：此前忽略 setEnabled 返回值、回执报请求值，
                // 插件未真正启用/未生效也报成功（假成功）。
                val enableOk = if (effectiveEnable) pluginManager.setEnabled(installed.pluginId, true) else true
                pluginManager.ensureLoaded()
                val plugin = pluginManager.plugins.value.firstOrNull { it.id == installed.pluginId }
                val actualEnabled = plugin?.record?.enabled == true
                val active = plugin?.isActive == true
                val data = buildJsonObject {
                    put("installed", true)
                    put("pluginId", installed.pluginId)
                    put("version", plugin?.record?.version ?: approved.version)
                    put("enabled", actualEnabled)
                    put("active", active)
                    put("status", plugin?.status?.name ?: "UNKNOWN")
                    put("replacedVersion", approved.installedVersion)
                }
                when {
                    plugin == null -> ToolResult.Partial(
                        data, "插件已安装但回读不到记录，请 list_plugins 核对"
                    )
                    effectiveEnable && (!enableOk || !actualEnabled) -> ToolResult.Partial(
                        data, "插件已安装但启用失败（状态 ${plugin.status.name}），请在插件页处理"
                    )
                    effectiveEnable && !active -> ToolResult.Partial(
                        data, "插件已安装并启用但尚未生效（状态 ${plugin.status.name}），可能需处理依赖或重启"
                    )
                    !effectiveEnable && actualEnabled -> ToolResult.Partial(
                        data, "插件已安装，但启用状态与请求不一致，请在插件页核对"
                    )
                    else -> ToolResult.Success(data)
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
        val plugin = pluginManager.plugins.value.firstOrNull { it.id == id }
        if (!ok || plugin?.record?.enabled != enabled) {
            return ToolResult.Error("插件 $id 状态切换失败（当前 enabled=${plugin?.record?.enabled}）")
        }
        if (enabled && !plugin.isActive) {
            return ToolResult.Partial(
                buildJsonObject {
                    put("pluginId", id)
                    put("enabled", true)
                    put("active", false)
                    put("status", plugin.status.name)
                },
                "插件 $id 已启用但尚未生效（状态 ${plugin.status.name}）"
            )
        }
        return ToolResult.Success(JsonPrimitive("插件 $id 已${if (enabled) "启用" else "停用"}"))
    }

    private suspend fun uninstallPlugin(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("plugin_id") ?: return ToolResult.Error("uninstall_plugin 缺少 plugin_id")
        pluginManager.ensureLoaded()
        if (pluginManager.plugins.value.none { it.id == id }) return ToolResult.Error("未找到插件：$id")
        val ok = pluginManager.uninstall(id)
        val stillPresent = pluginManager.plugins.value.any { it.id == id }
        if (!stillPresent) pluginGrants.get().revokeAll(id)
        return if (ok && !stillPresent) {
            ToolResult.Success(JsonPrimitive("已卸载插件：$id"))
        } else {
            ToolResult.Error("卸载插件失败：$id")
        }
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
        val fastMode = args.boolArg("fast_mode")
        if (raw == null && fastMode == null) {
            return ToolResult.Error("set_session_reasoning 至少传 effort 或 fast_mode")
        }
        val effort = raw?.let { value ->
            ReasoningEffort.entries.firstOrNull {
                it.name.equals(value, ignoreCase = true) || it.apiValue.equals(value, ignoreCase = true)
            } ?: return ToolResult.Error(
                "无效 effort：$value，可选：${ReasoningEffort.entries.joinToString { it.apiValue }}"
            )
        }
        val before = sessionUseCase.getSessionById(sid)
        if (before == null) return ToolResult.Error("未找到会话：$sid（可能已被删除）")
        if (effort != null) sessionUseCase.updateReasoningEffort(sid, effort.name)
        if (fastMode != null) sessionUseCase.updateFastMode(sid, fastMode)
        val session = sessionUseCase.getSessionById(sid)
        if (session == null) return ToolResult.Error("会话 $sid 写入失败（可能已被删除）")
        if (effort != null && !session.providerId.isNullOrBlank() && !session.model.isNullOrBlank()) {
            modelReasoningEffortRepository.set(session.providerId, session.model, effort.name)
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("effort", session.reasoningEffort.apiValue)
            put("fastMode", session.fastMode)
            put(
                "message",
                listOfNotNull(
                    effort?.let { "会话思考强度已设为 ${it.apiValue}（并同步记忆到该模型默认档位）" },
                    fastMode?.let { "快速模式已${if (it) "开启" else "关闭"}" }
                ).joinToString("；")
            )
        })
    }

    /** 仓库/目录展示名：路径末段；根路径等取不到末段时回原样。 */
    private fun repoDisplayName(path: String): String {
        val clean = path.trim().trimEnd('/')
        if (clean.isEmpty()) return path.trim()
        return clean.substringAfterLast('/').ifBlank { clean }
    }

    /**
     * 仓库路径展示口径：工作区内映射为容器口径 /root/workspace/...；
     * /tmp 与 /root 开头原样；其他宿主路径只回目录名，不外泄宿主目录结构。
     */
    private fun displayRepoPath(repoPath: String, workspacePath: String): String {
        val clean = repoPath.trim().trimEnd('/')
        val root = workspacePath.trim().trimEnd('/')
        return when {
            root.isNotBlank() && clean == root -> "/root/workspace"
            root.isNotBlank() && clean.startsWith("$root/") ->
                "/root/workspace" + clean.removePrefix(root)
            clean == "/tmp" || clean.startsWith("/tmp/") ||
                clean == "/root" || clean.startsWith("/root/") -> clean
            else -> repoDisplayName(clean)
        }
    }

    private fun nullableJson(value: String?): JsonElement =
        value?.let { JsonPrimitive(it) } ?: JsonNull

    private suspend fun getSessionRepo(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val info = sessionRepoBinder.get().sessionRepoInfo(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        return ToolResult.Success(buildJsonObject {
            put("sessionId", info.sessionId)
            put("bound", info.repoPath != null)
            put("repoName", nullableJson(info.repoPath?.let { repoDisplayName(it) }))
            put(
                "repoPath",
                nullableJson(info.repoPath?.let { displayRepoPath(it, info.workspacePath) })
            )
            put("ownedBySession", info.ownedBySession)
            put("sharedCount", info.sharedCount)
            put("title", info.title)
            put("boundRepoCount", info.extraRepoPaths.size + if (info.repoPath != null) 1 else 0)
            put(
                "boundRepoPaths",
                buildJsonArray {
                    (listOfNotNull(info.repoPath) + info.extraRepoPaths).forEach { path ->
                        add(JsonPrimitive(displayRepoPath(path, info.workspacePath)))
                    }
                }
            )
            put(
                "extraRepoPaths",
                buildJsonArray {
                    info.extraRepoPaths.forEach { path ->
                        add(JsonPrimitive(displayRepoPath(path, info.workspacePath)))
                    }
                }
            )
        })
    }

    private suspend fun setSessionRepo(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val repoPath = args.stringArg("repo_path")?.trim()
        val unbind = args.boolArgStrict("unbind") ?: false
        if ((repoPath != null) == unbind) {
            return ToolResult.Error("set_session_repo 需恰好传 repo_path 或 unbind=true 之一")
        }
        if (repoPath != null && Regex("^[A-Za-z][A-Za-z0-9+.-]*://").containsMatchIn(repoPath)) {
            return ToolResult.Error(
                "repo_path 不能是远程地址：请先把仓库克隆到本地目录，再绑本地目录路径"
            )
        }
        val binder = sessionRepoBinder.get()
        val binding = try {
            if (unbind) {
                binder.unbindExplicitRepo(sid)
            } else {
                // 工作区根优先取当前激活工作区，空串时回退该会话自己的工作区。
                val workspaceRoot = workspacePathSource.get().currentPath()
                    .takeIf { it.isNotBlank() }
                    ?: binder.sessionRepoInfo(sid)?.workspacePath.orEmpty()
                binder.bindExplicitRepo(sid, repoPath.orEmpty(), workspaceRoot)
            }
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "切换会话仓库绑定失败")
        }
        val newName = binding.repoPath?.let { repoDisplayName(it) }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", binding.sessionId)
            put("bound", binding.repoPath != null)
            put(
                "previousRepoName",
                nullableJson(binding.previousRepoPath?.let { repoDisplayName(it) })
            )
            put("repoName", nullableJson(newName))
            put(
                "repoPath",
                nullableJson(binding.repoPath?.let { displayRepoPath(it, binding.workspacePath) })
            )
            put("ownedBySession", binding.ownedBySession)
            put("sharedCount", binding.sharedCount)
            put("title", binding.title)
            put("boundRepoCount", binding.extraRepoPaths.size + if (binding.repoPath != null) 1 else 0)
            put(
                "boundRepoPaths",
                buildJsonArray {
                    (listOfNotNull(binding.repoPath) + binding.extraRepoPaths).forEach { path ->
                        add(JsonPrimitive(displayRepoPath(path, binding.workspacePath)))
                    }
                }
            )
            put(
                "message",
                buildString {
                    if (unbind) {
                        append("已解除会话仓库绑定")
                    } else {
                        append("已将会话主仓库切换为 $newName（旧主仓库保留为附加绑定，本对话共绑定 ${binding.extraRepoPaths.size + 1} 个仓库）")
                    }
                    append("；只改绑定，不删除文件、不修改 remote。")
                    if (binding.sharedCount > 0) {
                        append("另有 ${binding.sharedCount} 个会话共享该仓库，在其中的改动会影响它们。")
                    }
                }
            )
        })
    }

    private suspend fun listSessions(): ToolResult {
        val currentId = sessionUseCase.currentSessionId
        val sessions = sessionUseCase.getAllStandardSessionsFlow().first()
            .filter { it.parentId == null }
            .sortedByDescending { it.updatedAt }
            .take(100)
        return ToolResult.Success(buildJsonObject {
            put("count", sessions.size)
            put("sessions", buildJsonArray {
                sessions.forEach { session ->
                    add(buildJsonObject {
                        put("id", session.id)
                        put("title", session.title)
                        put("mode", session.mode.name)
                        put("providerId", nullableJson(session.providerId))
                        put("model", nullableJson(session.model))
                        put("isPinned", session.isPinned)
                        put(
                            "repoName",
                            nullableJson(session.repoPath?.let { repoDisplayName(it) })
                        )
                        put(
                            "workspaceName",
                            nullableJson(
                                session.workspacePath.trim().trimEnd('/')
                                    .substringAfterLast('/').takeIf { it.isNotBlank() }
                            )
                        )
                        put("updatedAt", session.updatedAt)
                        put("isCurrent", session.id == currentId)
                    })
                }
            })
        })
    }

    private suspend fun renameSession(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val title = args.stringArg("title")?.trim()
            ?: return ToolResult.Error("rename_session 缺少 title（非空且不超过 200 字）")
        if (title.length > 200) {
            return ToolResult.Error("title 不能超过 200 字（当前 ${title.length} 字）")
        }
        val before = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        sessionUseCase.updateTitle(sid, title)
        val session = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("会话重命名后回读失败：$sid")
        if (session.title != title) {
            return ToolResult.Error("会话重命名后回读不一致：$sid，请 list_sessions 核对")
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("previousTitle", before.title)
            put("title", session.title)
            put("message", "会话已重命名为「${session.title}」")
        })
    }

    private suspend fun setSessionPinned(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val pinned = args.boolArgStrict("pinned")
            ?: return ToolResult.Error("set_session_pinned 缺少 pinned（true 置顶 / false 取消置顶）")
        val before = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        sessionUseCase.updatePinned(sid, pinned)
        val session = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("会话置顶状态写入后回读失败：$sid")
        if (session.isPinned != pinned) {
            return ToolResult.Error("会话置顶状态写入后回读不一致：$sid，请 list_sessions 核对")
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("title", session.title)
            put("isPinned", session.isPinned)
            put("message", "会话「${before.title}」已${if (pinned) "置顶" else "取消置顶"}")
        })
    }

    private suspend fun deleteSession(args: Map<String, JsonElement>): ToolResult {
        val explicitId = args.stringArg("session_id")
        val sid = resolveSessionId(args)
        if (sid == sessionUseCase.currentSessionId) {
            return ToolResult.Error(
                if (explicitId == null) {
                    "不能删除当前会话：删除其他会话请显式传 session_id，" +
                        "删除当前会话请先切到其他会话再显式指定"
                } else {
                    "不能删除当前会话：请先切到其他会话，再显式指定要删除的会话"
                }
            )
        }
        val before = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        // 默认 deleteRepo=false（不删绑定仓库文件）、stopRunning=true（先停运行）。
        val deletedIds = sessionUseCase.deleteSession(sid)
        if (sessionUseCase.getSessionById(sid) != null) {
            return ToolResult.Error("删除会话失败，会话仍存在：$sid")
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("title", before.title)
            put("deletedCount", deletedIds.size)
            put(
                "message",
                "已删除会话「${before.title}」及其子会话（共 ${deletedIds.size} 个），" +
                    "不可恢复；绑定的仓库文件未删除。"
            )
        })
    }

    private suspend fun setSessionModel(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val providerId = args.stringArg("provider_id")?.trim()
        val modelId = args.stringArg("model_id")?.trim()
        if (providerId == null || modelId == null) {
            return ToolResult.Error("set_session_model 需成对传 provider_id 与 model_id")
        }
        val provider = providerRepository.getProviderById(providerId)
            ?: return ToolResult.Error("未找到提供商：$providerId，请 list_providers 核对")
        val before = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        sessionUseCase.changeProviderModel(sid, providerId, modelId)
        val session = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("会话模型切换后回读失败：$sid")
        if (session.providerId != providerId || session.model != modelId) {
            return ToolResult.Error(
                "会话模型切换后回读不一致：$sid（当前 ${session.providerId} / ${session.model}）"
            )
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("title", session.title)
            put("previousProviderId", nullableJson(before.providerId))
            put("previousModel", nullableJson(before.model))
            put("providerId", providerId)
            put("providerName", provider.name)
            put("model", modelId)
            put(
                "message",
                "会话模型已切换为 ${provider.name} / $modelId" +
                    if (modelId in provider.models) {
                        ""
                    } else {
                        "（注意：该模型不在提供商模型列表中，如调用失败请 list_models 核对）"
                    }
            )
        })
    }

    private suspend fun setSessionMode(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        val mode = args.stringArg("mode")?.trim()?.uppercase()
            ?: return ToolResult.Error("set_session_mode 缺少 mode（BUILD / PLAN）")
        if (mode == "AUTO") {
            return ToolResult.Error("AUTO 模式仅用户手动切换，AI 不能设置；可选 BUILD / PLAN")
        }
        if (mode != "BUILD" && mode != "PLAN") {
            return ToolResult.Error("无效 mode：$mode，可选 BUILD / PLAN（AUTO 仅用户手动）")
        }
        val before = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        // 从 PLAN 切回时仓储可能恢复进入 PLAN 前的模式；若那是 AUTO，
        // AI 切 BUILD 就会变相进 AUTO，与 AUTO 仅用户手动冲突，拒绝并请用户手动退出。
        if (before.mode.name == "PLAN" && mode == "BUILD" &&
            before.modeBeforePlan?.name == "AUTO"
        ) {
            return ToolResult.Error(
                "该会话进入 PLAN 前是 AUTO，退出 PLAN 会恢复 AUTO；" +
                    "AUTO 仅用户手动切换，请用户在界面手动退出计划模式"
            )
        }
        sessionUseCase.updateMode(sid, mode)
        val session = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("会话模式切换后回读失败：$sid")
        if (session.mode.name != mode) {
            return ToolResult.Error(
                "会话模式切换后回读不一致：$sid（当前 ${session.mode.name}）"
            )
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("title", session.title)
            put("previousMode", before.mode.name)
            put("mode", session.mode.name)
            put("message", "会话模式已切换为 ${session.mode.name}")
        })
    }

    private suspend fun setSessionGoal(args: Map<String, JsonElement>): ToolResult {
        val sid = resolveSessionId(args)
        // goal 空串有清除语义，不能走 stringArg（会把空串当缺失）。
        val goalElement = args["goal"]
        if (goalElement != null && (goalElement as? JsonPrimitive)?.isString != true) {
            return ToolResult.Error("goal 必须是字符串（空串表示清除目标）")
        }
        val goal = (goalElement as? JsonPrimitive)?.contentOrNull
        val statusRaw = args.stringArg("goal_status")?.trim()?.uppercase()
        val status = statusRaw?.let { raw ->
            GoalStatus.entries.firstOrNull { it.name == raw }
                ?: return ToolResult.Error(
                    "无效 goal_status：$raw，可选：${GoalStatus.entries.joinToString("/") { it.name }}"
                )
        }
        if (goal == null && status == null) {
            return ToolResult.Error("set_session_goal 至少传 goal 或 goal_status")
        }
        val before = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("未找到会话：$sid")
        val clearing = goal != null && goal.isBlank()
        if (clearing && status != null) {
            return ToolResult.Error("清除目标（goal 传空串）时不能同时传 goal_status")
        }
        if (goal == null && before.goal.isNullOrBlank()) {
            return ToolResult.Error("该会话未设定目标，请先传 goal 设定目标再改状态")
        }
        if (goal != null) {
            if (clearing) {
                sessionUseCase.setGoal(sid, null, 0, 0)
            } else {
                sessionUseCase.setGoal(
                    sid, goal.trim(), before.totalInputTokens, before.totalOutputTokens
                )
            }
        }
        if (status != null) sessionUseCase.updateGoalStatus(sid, status)
        val session = sessionUseCase.getSessionById(sid)
            ?: return ToolResult.Error("会话目标写入失败，会话已不存在：$sid")
        val expectedGoal = when {
            goal == null -> before.goal
            clearing -> null
            else -> goal.trim()
        }
        val expectedStatus = when {
            status != null -> status
            clearing -> null
            goal != null -> GoalStatus.ACTIVE
            else -> before.goalStatus
        }
        if (session.goal != expectedGoal || session.goalStatus != expectedStatus) {
            return ToolResult.Error(
                "会话目标写入后回读不一致：$sid" +
                    "（当前 goal=${session.goal}，goalStatus=${session.goalStatus?.name}）"
            )
        }
        return ToolResult.Success(buildJsonObject {
            put("sessionId", sid)
            put("title", session.title)
            put("goal", nullableJson(session.goal))
            put("goalStatus", nullableJson(session.goalStatus?.name))
            put(
                "message",
                when {
                    clearing -> "会话目标已清除"
                    goal != null && status != null ->
                        "会话目标已设定，状态为 ${session.goalStatus?.name}"
                    goal != null -> "会话目标已设定（ACTIVE）"
                    else -> "会话目标状态已改为 ${session.goalStatus?.name}"
                }
            )
        })
    }

    private suspend fun updateProvider(args: Map<String, JsonElement>): ToolResult {
        val id = args.stringArg("provider_id")
            ?: return ToolResult.Error("update_provider 缺少 provider_id")
        val obj = args.configObject()
            ?: return ToolResult.Error("update_provider 缺少合法 config（JSON 字符串或对象）")
        val allowedKeys = setOf(
            "name", "type", "baseUrl", "defaultModel", "selectedModel", "models",
            "isEnabled", "multiKeyEnabled", "keyRotationStrategy", "keyCooldownMinutes",
            "keySwitchStatusCodes", "maxConcurrentRequests", "useFullUrl", "useResponseApi",
            "useResponseWebSocket", "anthropicCacheBreakpoints", "openaiChatCacheKey",
            "dashboardScriptPath", "dashboardRefreshInterval", "customHeaders", "scriptParams",
            "proxyEnabled", "proxyType", "proxyHost", "proxyPort", "proxyUsername",
            "proxyPassword", "apiKey", "apiKeys", "sortOrder", "vendorProfileId"
        )
        val unknown = obj.keys - allowedKeys
        if (unknown.isNotEmpty()) {
            return ToolResult.Error("update_provider 不支持字段：${unknown.joinToString(", ")}")
        }
        val provider = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("未找到提供商：$id")
        if (PluginProviderIds.isPluginId(id)) {
            return ToolResult.Error(
                "提供商 $id 由插件 ${PluginProviderIds.pluginIdOf(id)} 注册，配置由插件维护，" +
                    "在此修改会被插件覆盖；请改插件配置或停用插件"
            )
        }
        // 类型不对一律报错，不静默保留旧值还报成功。
        fun bool(key: String): Boolean? {
            val raw = obj[key] ?: return null
            return (raw as? JsonPrimitive)?.contentOrNull?.let(::parseBool)
                ?: throw IllegalArgumentException("$key 必须是布尔值")
        }
        fun int(key: String): Int? {
            val raw = obj[key] ?: return null
            return (raw as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: throw IllegalArgumentException("$key 必须是整数")
        }
        fun string(key: String): String? {
            val raw = obj[key] ?: return null
            val value = (raw as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalArgumentException("$key 必须是字符串")
            if ((key == "apiKey" || key == "proxyPassword") &&
                (value == "******" || value.contains("••••"))
            ) {
                throw IllegalArgumentException("$key 是掩码占位，不能写回；传真实新值或省略该字段")
            }
            return value
        }
        if (string("baseUrl")?.isBlank() == true) {
            return ToolResult.Error("baseUrl 不能为空（省略该字段表示不改）")
        }
        string("baseUrl")?.takeIf { it.isNotBlank() }?.let { baseUrl ->
            val uri = runCatching { java.net.URI(baseUrl.trim()) }.getOrNull()
            if (uri == null || (uri.scheme != "http" && uri.scheme != "https") ||
                uri.host.isNullOrBlank()
            ) {
                return ToolResult.Error("baseUrl 必须是 http(s) 地址：${displaySafeValue(baseUrl)}")
            }
        }
        if (string("name")?.isBlank() == true) {
            return ToolResult.Error("name 不能为空")
        }
        fun strings(key: String): List<String>? {
            val raw = obj[key] ?: return null
            val array = raw as? JsonArray
                ?: throw IllegalArgumentException("$key 必须是字符串数组")
            return array.map {
                (it as? JsonPrimitive)?.contentOrNull
                    ?: throw IllegalArgumentException("$key 数组元素必须都是字符串")
            }
        }
        fun stringMap(key: String): Map<String, String>? {
            val raw = obj[key] ?: return null
            val map = raw as? JsonObject
                ?: throw IllegalArgumentException("$key 必须是字符串键值对象")
            // 值必须是字符串标量；嵌套对象/数组一律报错，不静默保留旧值。
            // list_providers 回读的是掩码值，原样写回会把真值覆盖成占位符。
            return map.mapValues { (k, v) ->
                val value = v.jsonPrimitive.contentOrNull
                    ?: throw IllegalArgumentException("$key.$k 的值必须是字符串")
                if (value == "******" || value.contains("••••")) {
                    throw IllegalArgumentException("$key.$k 是掩码占位，不能写回；传真实新值或省略该字段")
                }
                value
            }
        }
        val proxyPort = int("proxyPort")
            ?: provider.proxyPort
        if (proxyPort !in 0..65535) {
            return ToolResult.Error("proxyPort 必须在 0..65535（0 表示未设置）：$proxyPort")
        }
        val cooldown = int("keyCooldownMinutes") ?: provider.keyCooldownMinutes
        if (cooldown < 0) return ToolResult.Error("keyCooldownMinutes 不能为负：$cooldown")
        val refresh = int("dashboardRefreshInterval") ?: provider.dashboardRefreshInterval
        if (refresh < 0) return ToolResult.Error("dashboardRefreshInterval 不能为负：$refresh")
        // 负并发此前被当不限流静默生效；0=不限，其余须为正且有上限。
        val maxConcurrent = int("maxConcurrentRequests") ?: provider.maxConcurrentRequests
        if (maxConcurrent !in 0..256) {
            return ToolResult.Error("maxConcurrentRequests 必须在 0..256（0 表示不限）：$maxConcurrent")
        }
        // 状态码逐个校验：此前 mapNotNull 静默丢弃写错的元素还报成功。
        val statusCodes = strings("keySwitchStatusCodes")?.map { raw ->
            raw.trim().toIntOrNull()?.takeIf { it in 100..599 }
                ?: return ToolResult.Error("keySwitchStatusCodes 元素必须是 100..599 的状态码：$raw")
        }
        val modelList = strings("models")?.map { it.trim() }
        if (modelList != null && modelList.any { it.isEmpty() }) {
            return ToolResult.Error("models 元素不能为空字符串")
        }
        val sortOrder = int("sortOrder") ?: provider.sortOrder
        if (sortOrder < -1) {
            return ToolResult.Error("sortOrder 需 >= -1（-1 表示排到末尾）：$sortOrder")
        }
        val vendorProfileId = if (obj.containsKey("vendorProfileId")) {
            validateVendorProfileId(string("vendorProfileId"))
        } else {
            provider.vendorProfileId
        }
        val newApiKeys = parseProviderKeys(obj)
        val updated = provider.copy(
            name = string("name") ?: provider.name,
            type = string("type")?.let { enumValue<ProviderType>(it) } ?: provider.type,
            baseUrl = string("baseUrl") ?: provider.baseUrl,
            defaultModel = string("defaultModel") ?: provider.defaultModel,
            selectedModel = string("selectedModel") ?: provider.selectedModel,
            models = modelList?.distinct() ?: provider.models,
            isEnabled = bool("isEnabled") ?: provider.isEnabled,
            multiKeyEnabled = bool("multiKeyEnabled") ?: provider.multiKeyEnabled,
            keyRotationStrategy = string("keyRotationStrategy")?.let { enumValue<KeyRotationStrategy>(it) } ?: provider.keyRotationStrategy,
            keyCooldownMinutes = int("keyCooldownMinutes") ?: provider.keyCooldownMinutes,
            keySwitchStatusCodes = statusCodes ?: provider.keySwitchStatusCodes,
            maxConcurrentRequests = maxConcurrent,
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
            apiKey = string("apiKey") ?: provider.apiKey,
            apiKeys = newApiKeys ?: provider.apiKeys,
            sortOrder = sortOrder,
            vendorProfileId = vendorProfileId
        ).sanitized()
        // 同 create：免费条目并发/协议开关先清洗，回读按清洗后值核对。
        providerRepository.saveProvider(updated)
        // 回读核对：保存被仓储归一化/拒绝时不得报假成功。
        val saved = providerRepository.getProviderById(id)
            ?: return ToolResult.Error("提供商更新后回读失败：$id")
        val mismatched = mutableListOf<String>()
        if (saved.name != updated.name) mismatched += "name"
        if (saved.type != updated.type) mismatched += "type"
        if (saved.baseUrl != updated.baseUrl) mismatched += "baseUrl"
        if (saved.defaultModel != updated.defaultModel) mismatched += "defaultModel"
        if (saved.selectedModel != updated.selectedModel) mismatched += "selectedModel"
        if (saved.models != updated.models) mismatched += "models"
        if (saved.isEnabled != updated.isEnabled) mismatched += "isEnabled"
        if (saved.maxConcurrentRequests != updated.maxConcurrentRequests) {
            mismatched += "maxConcurrentRequests"
        }
        if (saved.keySwitchStatusCodes != updated.keySwitchStatusCodes) {
            mismatched += "keySwitchStatusCodes"
        }
        if (saved.customHeaders != updated.customHeaders) mismatched += "customHeaders"
        if (saved.scriptParams != updated.scriptParams) mismatched += "scriptParams"
        if (saved.proxyEnabled != updated.proxyEnabled) mismatched += "proxyEnabled"
        if (saved.proxyHost != updated.proxyHost) mismatched += "proxyHost"
        if (saved.proxyPort != updated.proxyPort) mismatched += "proxyPort"
        if (saved.apiKeys.size != updated.apiKeys.size) mismatched += "apiKeys"
        if (saved.vendorProfileId != updated.vendorProfileId) mismatched += "vendorProfileId"
        // sortOrder=-1 时仓储可能分配实际序号排到末尾，不算不一致。
        if (updated.sortOrder >= 0 && saved.sortOrder != updated.sortOrder) {
            mismatched += "sortOrder"
        }
        if (mismatched.isNotEmpty()) {
            return ToolResult.Error(
                "提供商更新后回读不一致（${mismatched.joinToString(", ")}）：$id，请 list_providers 核对"
            )
        }
        return ToolResult.Success(JsonPrimitive(
            "提供商 ${updated.name} 配置已更新" +
                if (newApiKeys != null) "（多 Key 现共 ${saved.apiKeys.size} 条，值不回显）" else ""
        ))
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
        val saved = providerRepository.getProviderById(id)
        if (saved?.isEnabled != enabled) {
            return ToolResult.Error("提供商 ${provider.name} 状态切换失败（当前 enabled=${saved?.isEnabled}）")
        }
        return ToolResult.Success(JsonPrimitive("提供商 ${provider.name} 已${if (enabled) "启用" else "停用"}"))
    }

    private fun providerJson(provider: AIProviderConfig): JsonObject = buildJsonObject {
        put("id", provider.id)
        put("name", provider.name)
        put("type", provider.type.name)
        put("enabled", provider.isEnabled)
        // 只读免确认：baseUrl 可能带 userinfo/令牌查询串，只回脱敏形式。
        put("baseUrl", displaySafeValue(provider.baseUrl, 300))
        put("pluginProvided", PluginProviderIds.isPluginId(provider.id))
        put("selectedModel", provider.effectiveModel)
        put("defaultModel", provider.defaultModel)
        put("models", JsonArray(provider.models.map { JsonPrimitive(it) }))
        put("hasApiKey", provider.hasUsableApiKey)
        // 多 Key 只报数量与策略，Key 本身永不回显。
        put("multiKeyEnabled", provider.multiKeyEnabled)
        put("apiKeyCount", provider.apiKeys.size)
        put("keyRotationStrategy", provider.keyRotationStrategy.name)
        put("keyCooldownMinutes", provider.keyCooldownMinutes)
        put("keySwitchStatusCodes", JsonArray(
            provider.keySwitchStatusCodes.map { JsonPrimitive(it) }
        ))
        put("maxConcurrentRequests", provider.maxConcurrentRequests)
        put("useFullUrl", provider.useFullUrl)
        put("useResponseApi", provider.useResponseApi)
        put("useResponseWebSocket", provider.useResponseWebSocket)
        put("anthropicCacheBreakpoints", provider.anthropicCacheBreakpoints)
        put("openaiChatCacheKey", provider.openaiChatCacheKey)
        put("dashboardScriptPath", displaySafeValue(provider.dashboardScriptPath, 300))
        put("dashboardRefreshInterval", provider.dashboardRefreshInterval)
        // headers/scriptParams 只回键名+掩码：值常含令牌，掩码写回会被拒绝。
        put("customHeaders", buildJsonObject {
            provider.customHeaders.keys.forEach { put(it, "******") }
        })
        put("scriptParams", buildJsonObject {
            provider.scriptParams.keys.forEach { put(it, "******") }
        })
        put("sortOrder", provider.sortOrder)
        put("vendorProfileId", provider.vendorProfileId)
        put("proxyEnabled", provider.proxyEnabled)
        put("proxyType", provider.proxyType.name)
        put("proxyHost", provider.proxyHost)
        put("proxyPort", provider.proxyPort)
        put("proxyUsername", maskAccountName(provider.proxyUsername))
        put("hasProxyPassword", provider.proxyPassword.isNotBlank())
    }

    private fun pluginErrorText(error: PluginError): String =
        if (error.detail.isBlank()) error.code.name else "${error.code.name}: ${error.detail}"

    private fun Map<String, JsonElement>.stringArg(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** config 既接受 JSON 字符串，也接受模型直接传的 JSON 对象。 */
    private fun Map<String, JsonElement>.configObject(): JsonObject? = when (val raw = this["config"]) {
        is JsonObject -> raw
        is JsonPrimitive -> raw.contentOrNull?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        else -> null
    }

    private fun Map<String, JsonElement>.intArg(key: String): Int? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()

    private fun Map<String, JsonElement>.boolArg(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: (this[key] as? JsonPrimitive)?.contentOrNull?.let(::parseBool)

    /** 传了但不是布尔值时报错，不静默当缺失（unbind/pinned 这类开关写错不能猜）。 */
    private fun Map<String, JsonElement>.boolArgStrict(key: String): Boolean? {
        if (key !in this) return null
        return boolArg(key) ?: throw IllegalArgumentException("$key 必须是布尔值（true/false）")
    }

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
        const val APPROVED_INSTALL_TTL_MS = 30 * 60 * 1000L

        /** 敏感设置键（小写）：改动即持久化提权/流量改道，审批必须展示新旧值。 */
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
         * 反方向（恢复通知/关 Pro）不打扰。此前清单漏了这两项。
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

        /** 真正承载密钥/令牌的键（精确清单）：子串匹配会把普通开关也打码，审批里看不见改什么。 */
        val MASKED_SETTING_KEYS = setOf(
            "proxy.password",
            "push.webhookurl",
            "push.smtppassword",
            // 插件源 URL 可能带令牌查询串/userinfo，快照与审批都只给脱敏形式。
            "plugins.customindexurls",
            "ftp.password"
        )

        /** 审批/回执不回显明文的键。 */
        fun isMaskedSettingKey(keyLowercase: String): Boolean =
            keyLowercase in MASKED_SETTING_KEYS

        /** 快照只回掩码/脱敏形式的键（PII 与带令牌地址）：原样写回会被拒绝。 */
        val SNAPSHOT_MASKED_KEYS = setOf(
            "push.smtpusername", "push.smtpfrom", "push.smtpto",
            "proxy.username", "ftp.username", "backup.autodirectoryuri",
            "network.githubmirror", "appearance.backgroundimage",
            "terminal.fontpath"
        )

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
        val SECRET_PROVIDER_FIELDS = setOf("apiKey", "proxyPassword", "apiKeys")
    }
}
