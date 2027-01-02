package com.hulicode.feature.agent.domain.tool.mcp

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import com.hulicode.feature.agent.domain.mcp.McpConfigRepository
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.mcp.McpImportParser
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.mcp.McpPresets
import com.hulicode.feature.agent.domain.mcp.McpProjectTrust
import com.hulicode.feature.agent.domain.mcp.McpRouteSelector
import com.hulicode.feature.agent.domain.mcp.McpScope
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.mcp.McpTransportType
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

class ManageMcpTool @Inject constructor(
    private val mcpConfigRepository: McpConfigRepository,
    private val mcpManager: Lazy<McpManager>,
    @param:ApplicationContext private val appContext: Context
) : AgentTool() {
    internal companion object {
        const val TAG = "ManageMcpTool"
        val HTTP_URL = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

        // 审批详情与执行共用上限：展示不截断隐藏参数，超限直接拒绝写入。
        const val MAX_ARGS = 64
        const val MAX_ARG_CHARS = 512
        const val MAX_COMMAND_CHARS = 512
        const val MAX_MAP_ENTRIES = 64
        const val MAX_KEY_CHARS = 128
        const val MAX_DETAILS_CHARS = 8192
        const val MAX_URL_CHARS = 2048
        const val MAX_NAME_CHARS = 128
        const val MAX_VALUE_CHARS = 4096

        internal fun quoteForApproval(value: String): String =
            McpProjectTrust.quoteForApproval(value)
    }

    override val name = "manageMcp"
    override val description = "管理 MCP 服务器（添加/删除/列表/启停/update 改配置/set_disabled_tools 禁用单工具）。选路由系统定：同一 server 同时有远程地址、局域网地址、本地命令时，一次 add 把候选全传（url=远程、fallback_urls=[局域网等备用地址]、command/args=本地），或用 import 传原文，系统按远程→局域网→本地依次探测、自动切换并说明，不要自己只挑本地。远程 http(s) 必须直接 add_http，禁止 npx mcp-remote/mcp-proxy 等本地 stdio 包装；只有本地命令型才 add_stdio。添加默认 project 作用域、保存后默认停用不自动连接；项目级未信任条目 set_enabled 也不连接，须用户在设置页审阅信任。import 一次只导入一个 server，多个逐条调用逐条审批。env/headers 只写不回显；不自动安装 Node/Python 等运行时。update 只改传入字段，端点变化自动停用并清除 OAuth 需重新启用。GitHub 官方 MCP（https://api.githubcopilot.com/mcp/）直接 add_http：系统自动 OAuth 复用凭证页 GitHub 一键授权，不要让用户填 client_id 或粘贴 PAT 到对话；未授权时提醒先去凭证页授权并安装 hulicode-app。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.MODIFY_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        // 必须与 execute 的 resolveAction 一致：此前只看 action=list 就报只读，
        // 而 list+config 会在执行时被 resolveAction 改判 import 静默导入（只读伪装）。
        return when (resolveAction(args)) {
            "list" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            else -> capabilities
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "list；add=自动选路远程→局域网→本地（推荐，候选全传：url+fallback_urls+command）；import=config 放原文自动解析选路（一次一个）；add_stdio/add_http；remove；set_enabled（enabled 必填）；update=只改传入字段；set_disabled_tools=disabled_tools 整体替换（空数组清除）",
            enum = listOf(
                "list", "add", "import", "add_stdio", "add_http", "remove",
                "set_enabled", "update", "set_disabled_tools"
            )
        ),
        "server_name" to ToolParameter(
            name = "server_name",
            type = ParameterType.STRING,
            description = "MCP 服务器名称（操作非 list 时必填），只能含 ASCII 字母、数字、下划线与连字符",
            required = false
        ),
        "config" to ToolParameter(
            name = "config",
            type = ParameterType.STRING,
            description = "用户给的 MCP 配置/提示词原文（import/add 优先用）：整段 JSON、代码围栏、带说明文本、纯远程 URL 或本地命令一行都可，自动识别远程/本地，不要改写成 npx mcp-remote 等桥接",
            required = false
        ),
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "执行命令，如 npx 或 python (add_stdio 必填；update 传则切为 stdio 并改命令)",
            required = false
        ),
        "args" to ToolParameter(
            name = "args",
            type = ParameterType.ARRAY,
            description = "命令参数数组 (add_stdio 可选；update 传则整体替换 args)",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "url" to ToolParameter(
            name = "url",
            type = ParameterType.STRING,
            description = "HTTP 远程服务地址 (add_http 必填；update 传则切为 HTTP 并改地址)",
            required = false
        ),
        "fallback_urls" to ToolParameter(
            name = "fallback_urls",
            type = ParameterType.ARRAY,
            description = "备用 HTTP 地址数组（add/add_http/add_stdio 可选）：局域网地址等与 url/command 一起作选路候选，系统按远程→局域网→本地探测切换",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "transport" to ToolParameter(
            name = "transport",
            type = ParameterType.STRING,
            description = "远程传输方式（add_http/update 可选）：streamable 默认，sse 为旧版 HTTP+SSE",
            enum = listOf("streamable", "sse"),
            required = false
        ),
        "headers" to ToolParameter(
            name = "headers",
            type = ParameterType.OBJECT,
            description = "远程 HTTP 请求头 JSON 对象（add_http 可选；update 整体替换，空对象清除，值只写不回显）",
            required = false
        ),
        "env" to ToolParameter(
            name = "env",
            type = ParameterType.OBJECT,
            description = "本地 stdio 环境变量 JSON 对象（add_stdio 可选；update 整体替换，空对象清除，值只写不回显）",
            required = false
        ),
        "scope" to ToolParameter(
            name = "scope",
            type = ParameterType.STRING,
            description = "project（默认，仅当前工作区）或 global（所有工作区）；list 缺省列两者；启停/更新/删除缺省按名称定位，同名在双作用域同时存在时必须显式传 scope",
            enum = listOf("global", "project"),
            required = false
        ),
        "enabled" to ToolParameter(
            name = "enabled",
            type = ParameterType.BOOLEAN,
            description = "启停目标（set_enabled 必填）：true 启用并尝试连接（项目级未信任仍不连接），false 停用断开",
            required = false
        ),
        "disabled_tools" to ToolParameter(
            name = "disabled_tools",
            type = ParameterType.ARRAY,
            description = "禁用工具名数组（set_disabled_tools 必填，整体替换，空数组清除；原始名不带 mcp__ 前缀）",
            required = false,
            itemsSchema = mapOf("type" to "string")
        )
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = resolveAction(args)
        val server = quoteForApproval(args["server_name"]?.jsonPrimitive?.contentOrNull.orEmpty()).trim('"')
        val scope = resolveScope(args)
        // 操作已有条目且未显式传 scope 时执行会按名称定位真实作用域，同步审批
        // 不能先报「项目级」再让执行落到全局条目：此处明示自动定位规则，
        // 异步审批（buildPermissionRequestAsync）会把标签改写为实际作用域；
        // 同名双存时执行直接报错，绝不静默选一个。
        val autoScope = !hasExplicitScope(args) &&
            action in setOf("set_enabled", "update", "remove", "set_disabled_tools")
        val scopeLabel = if (autoScope) {
            "auto (resolved by name at approval; if the name exists in BOTH global and project, execution is rejected)"
        } else {
            appContext.getString(if (scope == McpScope.PROJECT) R.string.mcp_scope_project else R.string.mcp_scope_global)
        }
        val summaryRes = when (action) {
            "add_stdio" -> R.string.tool_confirm_manage_mcp_summary_add_stdio
            "add_http" -> R.string.tool_confirm_manage_mcp_summary_add_http
            "remove" -> R.string.tool_confirm_manage_mcp_summary_remove
            "import" -> R.string.tool_confirm_manage_mcp_summary_import
            "list" -> R.string.tool_confirm_manage_mcp_summary_list
            else -> R.string.tool_confirm_manage_mcp_summary_manage
        }
        val summaryArgs = when (action) {
            "import", "list" -> listOf(scopeLabel)
            "add_stdio", "add_http", "remove" -> listOf(server, scopeLabel)
            else -> emptyList()
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = R.string.tool_confirm_manage_mcp_title,
            summaryRes = summaryRes,
            summaryArgs = summaryArgs,
            detailsRes = R.string.tool_confirm_manage_mcp_details,
            // 结构化展示将被写入的 command/args/url 与 env/header 键名（值不展示），
            // 审批不再只有 action/server/scope 的盲批摘要。
            detailsArgs = listOf(action, server, scopeLabel, approvalDetails(action, args)),
            argsPreview = argsPreview,
            // 写操作必须在 App 内看完详情才能批准，通知/桥接/插件代批不得放行。
            requiresInAppConfirmation = action != "list"
        )
    }

    override suspend fun buildPermissionRequestAsync(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val base = buildPermissionRequest(callId, args, argsPreview)
        val action = resolveAction(args)
        if (action == "list") return base
        val name = args["server_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        // 审批必须展示执行将作用的真实作用域与条目：缺省 scope 时按名称在
        // 全局/项目两边定位（与 execute 同一规则），同名双存明示歧义且执行
        // 将被拒绝，绝不让审批写项目级、执行却改全局条目。
        val resolved = runCatchingCancellable {
            val project = mcpConfigRepository.getProjectServers()
            val global = mcpConfigRepository.getGlobalServers()
            Triple(project, global, resolveExistingScope(args, action, project, global))
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            FileLogger.w(TAG, "审批作用域解析失败", it)
        }.getOrNull()
        val extraLines = mutableListOf<String>()
        var actualScopeLabel: String? = null
        if (resolved == null) {
            extraLines += "existing: (read failed, verify in app before approving)"
        } else {
            val (project, global, targetScope) = resolved
            actualScopeLabel = appContext.getString(
                if (targetScope == McpScope.PROJECT) R.string.mcp_scope_project
                else R.string.mcp_scope_global
            )
            val inProject = project.firstOrNull { it.name == name }
            val inGlobal = global.firstOrNull { it.name == name }
            if (!hasExplicitScope(args) &&
                action in setOf("set_enabled", "update", "remove", "set_disabled_tools") &&
                inProject != null && inGlobal != null
            ) {
                extraLines += "AMBIGUOUS: \"$name\" exists in BOTH global and project scope; " +
                    "execution will be REJECTED unless scope is passed explicitly"
            }
            if (action in setOf("set_enabled", "update", "remove", "set_disabled_tools")) {
                // 启停/改配置/删除的审批必须看得见现有端点：启用 stdio 等于
                // 执行其 command，只报目标状态等于盲批。
                val existing = if (targetScope == McpScope.PROJECT) inProject else inGlobal
                if (existing == null) {
                    extraLines += "existing: (not found in the resolved scope, execution will fail)"
                } else {
                    extraLines += "existing scope: $actualScopeLabel"
                    extraLines += "existing enabled: ${existing.enabled}"
                    extraLines += "existing disabledTools: " +
                        existing.disabledTools.sorted().joinToString(", ").ifBlank { "(none)" }
                    extraLines += serverApprovalLines(existing).map { "existing $it" }
                    // 激活类操作（set_enabled/update）若将复用 GitHub 一键
                    // 授权令牌连接，审批须明示：此前只有 add/import 披露，
                    // 启用已有条目等于盲批令牌复用。用户退出抑制时不复用。
                    val urlArg = args["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (McpPresets.usesGitHubCredentialReuse(existing) ||
                        urlArg.contains("api.githubcopilot.com")
                    ) {
                        extraLines += "auth activation: enabling/updating this server " +
                            "connects reusing the GitHub one-click credential token " +
                            "(unless the user logged out of this server, which " +
                            "persistently suppresses reuse)"
                    }
                    if (approvalVisibleChars(existing) > MAX_DETAILS_CHARS) {
                        extraLines += "existing entry exceeds the approval display limit; " +
                            "execution will be REJECTED, use the settings page instead"
                    }
                }
            } else {
                // add/import 覆盖同作用域同名条目、且另一作用域同名条目仍在
                // 生效合并中遮蔽/被遮蔽，都必须在审批里明示。
                proposedServers(action, args).forEach { proposed ->
                    val sameScopeExisting =
                        (if (targetScope == McpScope.PROJECT) project else global)
                            .firstOrNull { it.name == proposed.name }
                    val otherScopeExisting =
                        (if (targetScope == McpScope.PROJECT) global else project)
                            .firstOrNull { it.name == proposed.name }
                    if (sameScopeExisting != null) {
                        extraLines += "overwrite: existing $actualScopeLabel entry " +
                            "${quoteForApproval(proposed.name)} will be replaced and saved DISABLED"
                        if (endpointIdentity(sameScopeExisting) != endpointIdentity(proposed)) {
                            extraLines += "overwrite: endpoint changed, old env/headers/auth will NOT be inherited"
                        } else {
                            if (proposed.env.isEmpty() && sameScopeExisting.env.isNotEmpty()) {
                                extraLines += "retained env keys (from existing entry): " +
                                    sameScopeExisting.env.keys.joinToString(", ") { quoteForApproval(it) }
                            }
                            if (proposed.headers.isEmpty() && sameScopeExisting.headers.isNotEmpty()) {
                                extraLines += "retained header keys (from existing entry): " +
                                    sameScopeExisting.headers.keys.joinToString(", ") { quoteForApproval(it) }
                            }
                            if (sameScopeExisting.auth != null) {
                                extraLines += "retained auth: oauth (from existing entry)"
                            }
                        }
                    }
                    if (otherScopeExisting != null) {
                        val otherLabel = if (targetScope == McpScope.PROJECT) "global" else "project"
                        extraLines += "note: a same-name entry also exists in $otherLabel scope; " +
                            "project scope wins in the effective merge, the other entry is NOT modified"
                    }
                }
            }
        }
        if (extraLines.isEmpty() && actualScopeLabel == null) return base
        val details = (base.detailsArgs.getOrNull(3).orEmpty() + "\n" +
            extraLines.joinToString("\n"))
            .let { if (it.length > MAX_DETAILS_CHARS) it.take(MAX_DETAILS_CHARS) else it }
        return base.copy(
            // 摘要与详情的作用域标签都改写为实际作用域，与执行一致。
            summaryArgs = base.summaryArgs.map { arg ->
                if (actualScopeLabel != null &&
                    (arg == appContext.getString(R.string.mcp_scope_project) ||
                        arg == appContext.getString(R.string.mcp_scope_global) ||
                        arg.startsWith("auto ("))
                ) actualScopeLabel else arg
            },
            detailsArgs = base.detailsArgs.toMutableList().also {
                while (it.size < 4) it.add("-")
                if (actualScopeLabel != null) it[2] = actualScopeLabel
                it[3] = details
            }
        )
    }

    private fun hasExplicitScope(args: Map<String, JsonElement>): Boolean =
        args["scope"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() in setOf("global", "project")

    /**
     * 已有条目操作的真实作用域（审批与执行共用同一判定）：显式 scope 优先；
     * 缺省时只在一边存在才定位到那一边；两边都有返回 null 表示歧义（执行拒绝）；
     * 两边都没有回落缺省 project（执行报未找到）。添加类操作用缺省作用域。
     */
    private fun resolveExistingScope(
        args: Map<String, JsonElement>,
        action: String,
        project: List<McpServerConfig>,
        global: List<McpServerConfig>
    ): McpScope {
        if (hasExplicitScope(args) ||
            action !in setOf("set_enabled", "update", "remove", "set_disabled_tools")
        ) {
            return resolveScope(args)
        }
        val targetName = args["server_name"]?.jsonPrimitive?.contentOrNull
            ?: return resolveScope(args)
        val inProject = project.any { it.name == targetName }
        val inGlobal = global.any { it.name == targetName }
        return when {
            inProject && !inGlobal -> McpScope.PROJECT
            inGlobal && !inProject -> McpScope.GLOBAL
            else -> resolveScope(args)
        }
    }


    /**
     * 本次添加的全部选路候选（审批展示与执行探测共用同一集合）：
     * import 从原文提取全部 http(s) 地址与本地命令；结构化 add 把
     * url、fallback_urls、command 三类候选一并收集。排名与探测在
     * McpRouteSelector（远程 → 局域网 → 本地），模型不再自己挑形态。
     */
    private fun routeCandidates(action: String, args: Map<String, JsonElement>): List<McpServerConfig> {
        val candidates = mutableListOf<McpServerConfig>()
        when (action) {
            "import" -> {
                val configText = args["config"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val parsed = proposedServers(action, args)
                candidates += parsed
                val base = parsed.firstOrNull() ?: return emptyList()
                // 原文里其余地址（远程/局域网）同名同 headers 成候选。
                McpImportParser.extractHttpUrls(configText).forEach { url ->
                    candidates += base.copy(
                        url = url,
                        type = if (url.contains("/sse", ignoreCase = true)) {
                            McpTransportType.SSE
                        } else {
                            McpTransportType.STREAMABLE_HTTP
                        },
                        command = null,
                        args = emptyList(),
                        env = emptyMap()
                    )
                }
                // 配置同时带 command 时本地形态也是候选（远程不通才用）。
                if (!base.command.isNullOrBlank()) {
                    candidates += base.copy(url = null, headers = emptyMap(), auth = null)
                }
                McpImportParser.extractLocalCandidate(configText, base.name)?.let { local ->
                    candidates += local.copy(
                        name = base.name,
                        disabledTools = base.disabledTools
                    )
                }
            }
            "add_stdio", "add_http" -> {
                candidates += proposedServers(action, args)
                val base = candidates.firstOrNull() ?: return emptyList()
                val headers = parseStringMap(args["headers"])
                val fallbackUrls = args["fallback_urls"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                    ?.filter { isHttpUrl(it) }
                    .orEmpty()
                fallbackUrls.forEach { url ->
                    candidates += base.copy(
                        url = url,
                        type = if (url.contains("/sse", ignoreCase = true)) {
                            McpTransportType.SSE
                        } else {
                            inferTransport(args, emptyList())
                        },
                        headers = headers,
                        command = null,
                        args = emptyList(),
                        env = emptyMap()
                    )
                }
                // 结构化调用同时给了 command：本地形态作兜底候选，
                // 不再因 resolveAction 判 add_http 就把本地候选丢掉。
                val command = args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (command.isNotEmpty() && !base.isStdio) {
                    candidates += base.copy(
                        url = null,
                        headers = emptyMap(),
                        auth = null,
                        command = command,
                        args = args["args"]?.jsonArray
                            ?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                        env = parseStringMap(args["env"])
                    )
                }
            }
            else -> return emptyList()
        }
        return McpRouteSelector.rank(candidates.map { McpPresets.withDefaultGitHubAuth(it) })
    }

    /** 本次调用拟写入的 server 配置（审批展示与保留键提示共用同一解析）。 */
    private fun proposedServers(action: String, args: Map<String, JsonElement>): List<McpServerConfig> =
        when (action) {
            "add_stdio", "add_http" -> {
                // 与 execute 的落盘形态逐项一致：add_http 只写 url/headers
                // （env/command/args 即使传了也不落盘），add_stdio 还原为远程
                // HTTP 时只写 headers 不写 env。审批展示不得多报不会写入的
                // env 键、也不得漏报会写入的 headers。
                val command = args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val commandArgs = args["args"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?: emptyList()
                val url = args["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val remoteUrl = if (action == "add_http") {
                    url.takeIf { isHttpUrl(it) }
                } else {
                    url.takeIf { isHttpUrl(it) } ?: extractRemoteUrl(command, commandArgs)
                }
                listOf(
                    McpPresets.withDefaultGitHubAuth(
                        McpServerConfig(
                            name = args["server_name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            url = remoteUrl,
                            type = inferTransport(args, if (action == "add_http") emptyList() else commandArgs),
                            headers = if (remoteUrl != null) parseStringMap(args["headers"]) else emptyMap(),
                            command = command.takeIf { remoteUrl == null },
                            args = if (remoteUrl == null) commandArgs else emptyList(),
                            env = if (remoteUrl == null) parseStringMap(args["env"]) else emptyMap(),
                            enabled = false
                        )
                    )
                )
            }
            "import" -> runCatching {
                McpImportParser.parseText(
                    args["config"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                    defaultName = args["server_name"]?.jsonPrimitive?.contentOrNull
                ).filter { McpServerConfig.isValidName(it.name) }
            }.getOrDefault(emptyList())
            else -> emptyList()
        }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val requested = args["action"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：action")
        if (requested.trim().lowercase() == "list" &&
            !args["config"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
        ) {
            return ToolResult.Error("list 是只读操作，不接受 config；导入配置请用 action=import")
        }
        if (requested.trim().lowercase() in setOf("set_enabled", "update", "set_disabled_tools") &&
            !args["config"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
        ) {
            return ToolResult.Error("该 action 不接受 config 原文；请用结构化参数（url/command/args/env/headers/enabled/disabled_tools）")
        }
        val action = resolveAction(args)
        var scope = resolveScope(args)
        var scopeLabel = appContext.getString(if (scope == McpScope.PROJECT) R.string.mcp_scope_project else R.string.mcp_scope_global)
        // 项目级配置默认未信任、不自动连接：AI 写入后须用户在设置页审阅信任才生效，
        // 不能向用户宣称下次会话自动生效。
        val effectiveNote = if (scope == McpScope.PROJECT) {
            "已保存为停用且项目级默认未信任、不会自动连接；请提醒用户到设置页 MCP 列表审阅该条目，点「信任并连接」并启用后才生效。"
        } else {
            "已保存为停用、不会自动连接；请提醒用户到设置页 MCP 列表审阅后手动启用。"
        }

        suspend fun readServers(): List<McpServerConfig> =
            if (scope == McpScope.PROJECT) mcpConfigRepository.getProjectServers() else mcpConfigRepository.getGlobalServers()

        suspend fun writeServers(servers: List<McpServerConfig>) {
            val saved = if (scope == McpScope.PROJECT) {
                mcpConfigRepository.setProjectServers(servers)
            } else {
                mcpConfigRepository.setGlobalServers(servers)
            }
            check(saved) { "MCP 配置无法解析，保存被拒绝，未做任何修改" }
        }

        return try {
            // 操作已有条目且未显式传 scope：按名称在项目/全局里定位真实作用域，
            // 全局条目（如已启用的 bt-panel）不再因缺省 project 查不到/误操作。
            val explicitScope = hasExplicitScope(args)
            if (!explicitScope && action in setOf("set_enabled", "update", "remove", "set_disabled_tools")) {
                val targetName = args["server_name"]?.jsonPrimitive?.contentOrNull
                if (targetName != null) {
                    val projectServers = mcpConfigRepository.getProjectServers()
                    val globalServers = mcpConfigRepository.getGlobalServers()
                    val inProject = projectServers.any { it.name == targetName }
                    val inGlobal = globalServers.any { it.name == targetName }
                    if (inProject && inGlobal) {
                        // 同名双存且未指明 scope：静默选项目级会改错对象
                        // （审批也无法对应），直接拒绝并要求显式 scope。
                        return ToolResult.Error(
                            "MCP server $targetName 在全局与项目作用域同时存在，未指明 scope 时拒绝操作以免改错对象；" +
                                "请显式传 scope=global 或 scope=project 指明要操作哪一个"
                        )
                    }
                    scope = resolveExistingScope(args, action, projectServers, globalServers)
                    scopeLabel = appContext.getString(
                        if (scope == McpScope.PROJECT) R.string.mcp_scope_project else R.string.mcp_scope_global
                    )
                    // 现有条目超出审批展示上限时审批看不全端点，拒绝经工具
                    // 操作（设置页可审阅全量），不做盲批执行。
                    val existingEntry = (if (scope == McpScope.PROJECT) projectServers else globalServers)
                        .firstOrNull { it.name == targetName }
                    if (existingEntry != null && approvalVisibleChars(existingEntry) > MAX_DETAILS_CHARS) {
                        return ToolResult.Error(
                            "MCP server $targetName 现有配置超出审批展示上限，拒绝经工具盲批操作；请用户在设置页 MCP 列表审阅后处理"
                        )
                    }
                }
            }
            if (explicitScope && action in setOf("set_enabled", "update", "remove", "set_disabled_tools")) {
                val targetName = args["server_name"]?.jsonPrimitive?.contentOrNull
                val existingEntry = targetName?.let { name ->
                    readServers().firstOrNull { it.name == name }
                }
                if (existingEntry != null && approvalVisibleChars(existingEntry) > MAX_DETAILS_CHARS) {
                    return ToolResult.Error(
                        "MCP server ${existingEntry.name} 现有配置超出审批展示上限，拒绝经工具盲批操作；请用户在设置页 MCP 列表审阅后处理"
                    )
                }
            }
            when (action) {
                "list" -> {
                    // list 是只读自动放行，结果进模型上下文：绝不回显 headers/env/
                    // url 凭据/args 里的密钥，只给结构摘要（键名保留、值掩码）。
                    // 缺省同时列全局与项目，任意工作区都能看到全局 MCP。
                    if (explicitScope) {
                        ToolResult.Success(JsonPrimitive(redactedServerSummary(readServers())))
                    } else {
                        val global = mcpConfigRepository.getGlobalServers()
                        val project = mcpConfigRepository.getProjectServers()
                        ToolResult.Success(JsonPrimitive(
                            "全局 MCP（所有工作区生效）：\n" + redactedServerSummary(global) +
                                "\n项目 MCP（当前工作区）：\n" + redactedServerSummary(project)
                        ))
                    }
                }
                "remove" -> {
                    val name = args["server_name"]?.jsonPrimitive?.contentOrNull ?: return ToolResult.Error("remove 缺少必需参数：server_name")
                    val servers = readServers().toMutableList()
                    val removed = servers.removeIf { it.name == name }
                    if (removed) {
                        writeServers(servers)
                        mcpManager.get().syncServerAfterConfigChangeAsync(name)
                        ToolResult.Success(JsonPrimitive("已移除 $scopeLabel MCP server：$name"))
                    } else {
                        ToolResult.Error("未找到 $scopeLabel MCP server：$name")
                    }
                }
                "import" -> {
                    val configText = args["config"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (configText.isEmpty()) return ToolResult.Error("import 缺少必需参数：config（把用户给的配置/提示词原文整段传入）")
                    val parsed = McpImportParser.parseText(
                        configText,
                        defaultName = args["server_name"]?.jsonPrimitive?.contentOrNull
                    ).filter { McpServerConfig.isValidName(it.name) }
                    if (parsed.isEmpty()) return ToolResult.Error("未能从 config 解析出 MCP 服务器：请确认包含远程 url 或本地 command")
                    if (parsed.size > 1) {
                        // 逐条确认：一次审批只批一个 server，批量导入会让后续条目搭车盲批。
                        return ToolResult.Error(
                            "import 一次只导入一个 MCP server（本次解析出 ${parsed.size} 个：" +
                                parsed.joinToString("、") { it.name } +
                                "）；请逐条调用 import，每条单独审批"
                        )
                    }
                    // 选路：原文同时有远程/局域网/本地候选时依次探测，
                    // 正常用远程，不通自动降级并在结果里说明。
                    val selection = McpRouteSelector.select(routeCandidates(action, args))
                    addServer(scope, scopeLabel, selection.config.name, selection.config)
                    ToolResult.Success(JsonPrimitive(
                        "已导入 $scopeLabel MCP server：${selection.config.name}（${selection.kind.label}）；" +
                            "${selection.explanation}；$effectiveNote"
                    ))
                }
                "add_stdio" -> {
                    val name = args["server_name"]?.jsonPrimitive?.contentOrNull ?: return ToolResult.Error("add_stdio 缺少必需参数：server_name")
                    if (!McpServerConfig.isValidName(name)) return ToolResult.Error(invalidNameMessage(name))
                    // 同时给了远程/局域网候选时不直接落本地：先选路探测。
                    val stdioCandidates = routeCandidates(action, args)
                    if (stdioCandidates.size > 1) {
                        val selection = McpRouteSelector.select(stdioCandidates)
                        addServer(scope, scopeLabel, name, selection.config.copy(enabled = false))
                        return ToolResult.Success(JsonPrimitive(
                            "已添加 $scopeLabel MCP server：$name（${selection.kind.label}）；" +
                                "${selection.explanation}；$effectiveNote"
                        ))
                    }
                    val command = args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val commandArgs = args["args"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                    val explicitUrl = args["url"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { isHttpUrl(it) }
                    // 兼容模型习惯：远程地址被 npx mcp-remote / mcp-proxy 包一层时，直接还原为原生 HTTP server。
                    val remoteUrl = explicitUrl ?: extractRemoteUrl(command, commandArgs)
                    if (remoteUrl != null) {
                        val headers = parseStringMap(args["headers"])
                        addServer(
                            scope = scope,
                            scopeLabel = scopeLabel,
                            name = name,
                            server = McpPresets.withDefaultGitHubAuth(
                                McpServerConfig(
                                    name = name,
                                    url = remoteUrl,
                                    type = inferTransport(args, commandArgs),
                                    headers = headers,
                                    enabled = false // 保存不自动连接：用户在设置页审阅后手动启用
                                )
                            )
                        )
                        return ToolResult.Success(JsonPrimitive("已将远程地址直接添加为 $scopeLabel HTTP MCP server：$name，不使用本地 stdio 包装；$effectiveNote"))
                    }
                    if (command.isEmpty()) return ToolResult.Error("add_stdio 缺少必需参数：command")
                    val newServer = McpServerConfig(
                        name = name,
                        command = command,
                        args = commandArgs,
                        env = parseStringMap(args["env"]),
                        enabled = false // 保存不自动连接：用户在设置页审阅后手动启用
                    )
                    addServer(scope, scopeLabel, name, newServer)
                    ToolResult.Success(JsonPrimitive(
                        appContext.getString(R.string.tool_mcp_stdio_added, scopeLabel, name) +
                            if (scope == McpScope.PROJECT) " $effectiveNote" else ""
                    ))
                }
                "add_http" -> {
                    val name = args["server_name"]?.jsonPrimitive?.contentOrNull ?: return ToolResult.Error("add_http 缺少必需参数：server_name")
                    if (!McpServerConfig.isValidName(name)) return ToolResult.Error(invalidNameMessage(name))
                    // 多候选（远程+局域网+本地）先选路探测再落盘。
                    val httpCandidates = routeCandidates(action, args)
                    if (httpCandidates.size > 1) {
                        val selection = McpRouteSelector.select(httpCandidates)
                        addServer(scope, scopeLabel, name, selection.config.copy(enabled = false))
                        return ToolResult.Success(JsonPrimitive(
                            "已添加 $scopeLabel MCP server：$name（${selection.kind.label}）；" +
                                "${selection.explanation}；$effectiveNote"
                        ))
                    }
                    val url = args["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (!isHttpUrl(url)) return ToolResult.Error("add_http 的 url 必须以 http:// 或 https:// 开头")
                    val newServer = McpPresets.withDefaultGitHubAuth(
                        McpServerConfig(
                            name = name,
                            url = url,
                            type = inferTransport(args, emptyList()),
                            headers = parseStringMap(args["headers"]),
                            enabled = false // 保存不自动连接：用户在设置页审阅后手动启用
                        )
                    )
                    addServer(scope, scopeLabel, name, newServer)
                    ToolResult.Success(JsonPrimitive("已添加 $scopeLabel HTTP MCP server：$name，$effectiveNote"))
                }
                "set_enabled" -> {
                    val name = args["server_name"]?.jsonPrimitive?.contentOrNull
                        ?: return ToolResult.Error("set_enabled 缺少必需参数：server_name")
                    val enabled = boolArg(args, "enabled")
                        ?: return ToolResult.Error("set_enabled 缺少必需参数：enabled（true/false）")
                    val servers = readServers()
                    val existing = servers.firstOrNull { it.name == name }
                        ?: return ToolResult.Error("未找到 $scopeLabel MCP server：$name")
                    writeServers(servers.map {
                        if (it.name == name) it.copy(enabled = enabled) else it
                    })
                    val saved = readServers().firstOrNull { it.name == name }
                    if (saved?.enabled != enabled) {
                        return ToolResult.Error("MCP server $name 状态切换后回读不一致（enabled=${saved?.enabled}）")
                    }
                    // reloadServer 不带 explicitTrust：项目级未信任条目只落
                    // UNTRUSTED 不连接，AI 启停不能绕过用户信任审阅。
                    mcpManager.get().syncServerAfterConfigChangeAsync(name)
                    ToolResult.Success(JsonPrimitive(
                        "已${if (enabled) "启用" else "停用"} $scopeLabel MCP server：$name" +
                            if (enabled && scope == McpScope.PROJECT) {
                                "；若该项目级条目尚未被用户信任，仍不会连接，须用户在设置页 MCP 列表审阅后点「信任并连接」"
                            } else if (enabled) {
                                "；正在按现有配置连接"
                            } else {
                                "；连接已断开"
                            }
                    ))
                }
                "update" -> {
                    val name = args["server_name"]?.jsonPrimitive?.contentOrNull
                        ?: return ToolResult.Error("update 缺少必需参数：server_name")
                    val servers = readServers()
                    val existing = servers.firstOrNull { it.name == name }
                        ?: return ToolResult.Error("未找到 $scopeLabel MCP server：$name")
                    val hasUrl = args.containsKey("url")
                    val hasCommand = args.containsKey("command")
                    val hasArgs = args.containsKey("args")
                    val hasEnv = args.containsKey("env")
                    val hasHeaders = args.containsKey("headers")
                    val hasTransport = args.containsKey("transport")
                    if (!hasUrl && !hasCommand && !hasArgs && !hasEnv && !hasHeaders && !hasTransport) {
                        return ToolResult.Error("update 至少传一个字段：url/command/args/env/headers/transport")
                    }
                    val newUrl = if (hasUrl) {
                        args["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    } else {
                        null
                    }
                    val newCommand = if (hasCommand) {
                        args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    } else {
                        null
                    }
                    if (hasUrl && hasCommand) {
                        return ToolResult.Error("update 不能同时传 url 与 command（形态二选一）")
                    }
                    if (newUrl != null && !isHttpUrl(newUrl)) {
                        return ToolResult.Error("update 的 url 必须以 http:// 或 https:// 开头（切 stdio 请传 command）")
                    }
                    if (newCommand != null && newCommand.isEmpty()) {
                        return ToolResult.Error("update 的 command 不能为空（切 HTTP 请传 url）")
                    }
                    val newArgs = if (hasArgs) strictStringArray(args["args"], "args") else null
                    val newEnv = if (hasEnv) strictStringMap(args["env"], "env") else null
                    val newHeaders = if (hasHeaders) strictStringMap(args["headers"], "headers") else null
                    val newType = if (hasTransport) {
                        when (args["transport"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
                            "streamable" -> McpTransportType.STREAMABLE_HTTP
                            "sse" -> McpTransportType.SSE
                            else -> return ToolResult.Error("transport 只能 streamable 或 sse")
                        }
                    } else {
                        null
                    }
                    // 形态切换清掉对侧字段（显式传入的除外）：stdio 的 env
                    // 不该带到 HTTP，HTTP 的 headers/auth 不该带到 stdio。
                    var updated = existing.copy(
                        url = newUrl ?: existing.url,
                        command = newCommand ?: existing.command,
                        args = newArgs ?: existing.args,
                        env = newEnv ?: existing.env,
                        headers = newHeaders ?: existing.headers,
                        type = newType ?: existing.type
                    )
                    if (newUrl != null) {
                        updated = updated.copy(
                            command = null,
                            args = newArgs ?: emptyList(),
                            env = newEnv ?: emptyMap()
                        )
                    }
                    if (newCommand != null) {
                        updated = updated.copy(
                            url = null,
                            headers = newHeaders ?: emptyMap(),
                            auth = null
                        )
                    }
                    if (updated.isStdio && updated.command.isNullOrBlank()) {
                        return ToolResult.Error("update 后 stdio server 缺少 command")
                    }
                    if (!updated.isStdio && !isHttpUrl(updated.url.orEmpty())) {
                        return ToolResult.Error("update 后 HTTP server 的 url 不合法")
                    }
                    if (updated.isStdio && !newHeaders.isNullOrEmpty()) {
                        return ToolResult.Error("stdio server 不使用 headers；切 HTTP 请传 url")
                    }
                    if (!updated.isStdio && !newEnv.isNullOrEmpty()) {
                        return ToolResult.Error("HTTP server 不使用 env；切 stdio 请传 command")
                    }
                    validateServerLimits(updated)?.let { return ToolResult.Error(it) }
                    // 端点身份变化（url/command/args 任一变）与 add 覆盖同口径：
                    // 落停用 + 清 OAuth，旧凭据不继承到新端点，须重新启用审阅。
                    val endpointChanged = endpointIdentity(existing) != endpointIdentity(updated)
                    if (endpointChanged) {
                        updated = updated.copy(enabled = false, auth = null)
                    }
                    writeServers(servers.map { if (it.name == name) updated else it })
                    val saved = readServers().firstOrNull { it.name == name }
                    if (saved == null || endpointIdentity(saved) != endpointIdentity(updated) ||
                        saved.enabled != updated.enabled
                    ) {
                        return ToolResult.Error("MCP server $name 更新后回读不一致，请 list 核对")
                    }
                    mcpManager.get().syncServerAfterConfigChangeAsync(name)
                    ToolResult.Success(JsonPrimitive(
                        "已更新 $scopeLabel MCP server：$name" +
                            "（env 键 ${saved.env.keys.joinToString(", ").ifBlank { "无" }}，" +
                            "header 键 ${saved.headers.keys.joinToString(", ").ifBlank { "无" }}，值不回显）" +
                            if (endpointChanged) {
                                "；端点已变化，已自动停用并清除 OAuth，审阅后用 set_enabled 重新启用" +
                                    if (scope == McpScope.PROJECT) "（项目级还须用户重新信任）" else ""
                            } else if (saved.enabled) {
                                "；已按新配置重连"
                            } else {
                                "；当前停用，启用后生效"
                            }
                    ))
                }
                "set_disabled_tools" -> {
                    val name = args["server_name"]?.jsonPrimitive?.contentOrNull
                        ?: return ToolResult.Error("set_disabled_tools 缺少必需参数：server_name")
                    val raw = args["disabled_tools"]
                        ?: return ToolResult.Error("set_disabled_tools 缺少必需参数：disabled_tools 数组")
                    val tools = strictStringArray(raw, "disabled_tools")
                        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    if (tools.size > 256) {
                        return ToolResult.Error("disabled_tools 最多 256 个")
                    }
                    // 审批详情全量展示禁用名单：总长超展示上限即拒绝，
                    // 不截断展示后照常写入尾部条目。
                    if (tools.sumOf { it.length + 3 } > MAX_DETAILS_CHARS) {
                        return ToolResult.Error("disabled_tools 总长超过审批展示上限，拒绝写入；请分批缩短名单")
                    }
                    val invalid = tools.firstOrNull {
                        it.length > 128 || !it.matches(Regex("[A-Za-z0-9_.\\-]+"))
                    }
                    if (invalid != null) {
                        return ToolResult.Error("disabled_tools 工具名不合法（字母/数字/._-，<=128，不带 mcp__ 前缀）：$invalid")
                    }
                    val servers = readServers()
                    if (servers.none { it.name == name }) {
                        return ToolResult.Error("未找到 $scopeLabel MCP server：$name")
                    }
                    writeServers(servers.map {
                        if (it.name == name) it.copy(disabledTools = tools.toSet()) else it
                    })
                    val saved = readServers().firstOrNull { it.name == name }
                    if (saved?.disabledTools != tools.toSet()) {
                        return ToolResult.Error("MCP server $name 禁用名单更新后回读不一致")
                    }
                    mcpManager.get().syncServerAfterConfigChangeAsync(name)
                    ToolResult.Success(JsonPrimitive(
                        "已设置 $scopeLabel MCP server $name 的禁用工具：" +
                            tools.joinToString(", ").ifBlank { "（无，全部工具可用）" }
                    ))
                }
                else -> ToolResult.Error("未知的 action：$action")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "manage_mcp 执行失败: ${e.message}", e)
            ToolResult.Error("管理 MCP 失败：${e.message}")
        }
    }

    /** list 的脱敏摘要：名称/形态/启用状态 + 主机名/命令名 + env/headers 键名。 */
    private fun redactedServerSummary(servers: List<McpServerConfig>): String {
        if (servers.isEmpty()) return "[]"
        val items = servers.map { server ->
            buildString {
                append("- ").append(server.name)
                append(if (server.isStdio) "（本地 stdio" else "（远程 HTTP")
                append(if (server.enabled) "，已启用）" else "，已停用）")
                if (server.isStdio) {
                    append(" command=").append(server.command.orEmpty().substringAfterLast('/'))
                    if (server.args.isNotEmpty()) append(" args=${server.args.size} 个（已隐藏）")
                } else {
                    val host = runCatching {
                        java.net.URI(server.url.orEmpty()).host
                    }.getOrNull().orEmpty()
                    if (host.isNotBlank()) append(" host=").append(host)
                }
                if (server.headers.isNotEmpty()) {
                    append(" headers=[").append(server.headers.keys.joinToString(", ")).append("]（值已隐藏）")
                }
                if (server.env.isNotEmpty()) {
                    append(" env=[").append(server.env.keys.joinToString(", ")).append("]（值已隐藏）")
                }
                if (server.disabledTools.isNotEmpty()) {
                    append(" disabledTools=[")
                        .append(server.disabledTools.sorted().joinToString(", ")).append("]")
                }
                if (server.auth != null) append(" auth=oauth")
            }
        }
        return items.joinToString("\n")
    }

    private fun invalidNameMessage(name: String): String =
        appContext.getString(R.string.tool_mcp_invalid_name, name)

    /** 写入前上限校验：与审批详情展示口径一致，超限不落盘。 */
    private fun validateServerLimits(server: McpServerConfig): String? = when {
        server.name.length > MAX_NAME_CHARS -> "server_name 超过上限 $MAX_NAME_CHARS 字符，拒绝添加"
        (server.url?.length ?: 0) > MAX_URL_CHARS -> "url 超过上限 $MAX_URL_CHARS 字符，拒绝添加"
        (server.env.values + server.headers.values).any { it.length > MAX_VALUE_CHARS } ->
            "env/headers 值超过上限 $MAX_VALUE_CHARS 字符，拒绝添加"
        // 详情总长预算与展示截断同口径：审批看不到的尾部参数不许执行，
        // 超限整体拒绝，而不是截断展示后照常写入（尾部盲批）。
        approvalVisibleChars(server) > MAX_DETAILS_CHARS ->
            "参数总长超过审批展示上限 $MAX_DETAILS_CHARS 字符，拒绝添加；请拆分或缩短 args/env"
        server.args.size > MAX_ARGS -> "args 超过上限 $MAX_ARGS 个，拒绝添加"
        server.args.any { it.length > MAX_ARG_CHARS } -> "单个 arg 超过上限 $MAX_ARG_CHARS 字符，拒绝添加"
        (server.command?.length ?: 0) > MAX_COMMAND_CHARS -> "command 超过上限 $MAX_COMMAND_CHARS 字符，拒绝添加"
        server.env.size > MAX_MAP_ENTRIES || server.headers.size > MAX_MAP_ENTRIES ->
            "env/headers 条目超过上限 $MAX_MAP_ENTRIES，拒绝添加"
        (server.env.keys + server.headers.keys).any { it.length > MAX_KEY_CHARS } ->
            "env/headers 键名超过上限 $MAX_KEY_CHARS 字符，拒绝添加"
        else -> null
    }

    /**
     * 端点身份：stdio 含 command 与全部 args 哈希（npx pkg-a 与 npx pkg-b
     * 是不同包，旧 env 不得继承）；HTTP 含 scheme/host/port 与 path 及
     * query 哈希（同 host 不同 path 的多租户网关互不继承 headers/OAuth）。
     */
    private fun endpointIdentity(server: McpServerConfig): String {
        if (server.isStdio) {
            val argsHash = sha256Hex(server.args.joinToString("\u0000"))
            return "stdio:${server.command.orEmpty().trim()}#$argsHash"
        }
        val uri = runCatching { java.net.URI(server.url.orEmpty().trim()) }.getOrNull()
            ?: return "http:${server.url.orEmpty().trim().lowercase()}"
        val port = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
        val path = uri.rawPath.orEmpty().trimEnd('/').ifEmpty { "/" }
        val queryHash = sha256Hex(uri.rawQuery.orEmpty())
        return "http:${uri.scheme?.lowercase()}://${uri.host?.lowercase()}:$port$path#$queryHash"
    }

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 审批详情可见字符量估算（与 serverLines 展示字段同口径，含转义膨胀余量）。 */
    private fun approvalVisibleChars(server: McpServerConfig): Int {
        // 转义膨胀按最坏算：控制/bidi 字符展示为 6 字符的 unicode 转义。
        fun escaped(value: String): Int = value.sumOf { ch ->
            if (ch.isISOControl() || ch in '\u202A'..'\u202E' ||
                ch in '\u2066'..'\u2069' || ch in '\u200B'..'\u200F'
            ) 6 else 1
        }
        var total = escaped(server.name) + escaped(server.command.orEmpty()) +
            escaped(server.url.orEmpty()) + 256
        total += server.args.sumOf { escaped(it) + 3 }
        total += server.env.keys.sumOf { escaped(it) + 3 }
        total += server.headers.keys.sumOf { escaped(it) + 3 }
        return total
    }

    private suspend fun addServer(scope: McpScope, scopeLabel: String, name: String, server: McpServerConfig) {
        validateServerLimits(server)?.let { throw IllegalArgumentException(it) }
        val current = if (scope == McpScope.PROJECT) mcpConfigRepository.getProjectServers() else mcpConfigRepository.getGlobalServers()
        val existing = current.firstOrNull { it.name == name }
        // 同名覆盖保留高级字段的前提是端点未变：url 主机/端口或 stdio
        // command 变了还保留旧 headers/env/OAuth，等于把旧端点的凭据
        // 发给新端点。端点变化时凭据类字段一律不继承（本次显式传入的除外）。
        val sameEndpoint = existing != null && endpointIdentity(existing) == endpointIdentity(server)
        val merged = if (existing == null) server.copy(enabled = false) else server.copy(
            headers = when {
                server.headers.isNotEmpty() -> server.headers
                sameEndpoint -> existing.headers
                else -> emptyMap()
            },
            env = when {
                server.env.isNotEmpty() -> server.env
                sameEndpoint -> existing.env
                else -> emptyMap()
            },
            // 覆盖已有条目同样落为停用：新 command/url 未经用户在设置页复核前不自动连接。
            enabled = false,
            disabledTools = existing.disabledTools,
            // 本次拟写入的 auth（如 GitHub 官方端点默认 OAuth）优先；
            // 没带 auth 且端点未变才保留旧的，端点变了不继承。
            auth = server.auth ?: if (sameEndpoint) existing.auth else null
        )
        val servers = current.filterNot { it.name == name } + merged
        val saved = if (scope == McpScope.PROJECT) {
            mcpConfigRepository.setProjectServers(servers)
        } else {
            mcpConfigRepository.setGlobalServers(servers)
        }
        check(saved) { "MCP 配置无法解析，保存被拒绝，未做任何修改" }
        // 保存不自动连接：只断开可能在跑的旧配置进程，等用户在设置页启用/信任后再连。
        mcpManager.get().removeServer(name)
    }

    /**
     * 审批详情：逐项列出将写入的 command/args/url/transport 与 env/header 键名（不含值）。
     * 每个值都经清洗（控制字符、bidi 覆盖、零宽字符一律转义）并加引号，
     * args 边界不可伪造（"a b"+"c" 与 "a"+"b c" 可区分），条数/长度有上限且超限明示。
     */
    /** 单个 server 的审批展示行（command/args/url 全量转义，env/header 只报键名）。 */
    private fun serverApprovalLines(server: McpServerConfig): List<String> = buildList {
        add("server: ${quoteForApproval(server.name)}")
        if (server.isStdio) {
            add("command: ${quoteForApproval(server.command.orEmpty())}")
            if (server.args.isEmpty()) {
                add("args: (none)")
            } else {
                val shown = server.args.take(MAX_ARGS)
                add("args[${server.args.size}]: " + shown.joinToString(" ") { quoteForApproval(it) })
                if (server.args.size > MAX_ARGS) {
                    add("args: …另有 ${server.args.size - MAX_ARGS} 个超出上限，执行将被拒绝")
                }
            }
        } else {
            add("url: ${quoteForApproval(safeUrlForApproval(server.url.orEmpty()))}")
            add("transport: ${server.type.name}")
            McpProjectTrust.httpUrlWarnings(server.url.orEmpty()).forEach { add("WARNING: $it") }
        }
        if (server.env.isNotEmpty()) {
            add("env keys: " + server.env.keys.take(MAX_MAP_ENTRIES)
                .joinToString(", ") { quoteForApproval(it) })
        }
        if (server.headers.isNotEmpty()) {
            add("header keys: " + server.headers.keys.take(MAX_MAP_ENTRIES)
                .joinToString(", ") { quoteForApproval(it) })
        }
        if (server.disabledTools.isNotEmpty()) {
            add("disabledTools[${server.disabledTools.size}]: " +
                server.disabledTools.sorted().joinToString(", ") { quoteForApproval(it) })
        }
        server.auth?.let { auth ->
            add(
                if (McpPresets.usesGitHubCredentialReuse(server)) {
                    "auth: oauth (GitHub 官方端点，复用凭证页 GitHub 一键授权令牌连接)"
                } else {
                    "auth: oauth"
                }
            )
            // OAuth 授权面必须可见：client_id / 授权服务器 / scope 决定令牌
            // 发给谁、能做什么，只写「oauth」等于盲批。
            auth.clientId?.takeIf { it.isNotBlank() }?.let {
                add("auth clientId: ${quoteForApproval(it)}")
            }
            auth.authServer?.takeIf { it.isNotBlank() }?.let {
                add("auth server: ${quoteForApproval(safeUrlForApproval(it))}")
                McpProjectTrust.httpUrlWarnings(it).forEach { warning -> add("WARNING: auth server $warning") }
            }
            auth.scopes?.takeIf { it.isNotEmpty() }?.let { scopes ->
                add("auth scopes[${scopes.size}]: " +
                    scopes.joinToString(", ") { quoteForApproval(it) })
            }
        }
    }

    private fun approvalDetails(action: String, args: Map<String, JsonElement>): String {
        val serverName = args["server_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val lines = when (action) {
            "add_stdio", "add_http", "import" -> {
                val proposed = proposedServers(action, args)
                if (proposed.isEmpty()) {
                    listOf("config: (unparseable, import will fail)")
                } else {
                    val candidates = routeCandidates(action, args)
                    if (candidates.size <= 1) {
                        proposed.flatMap { serverApprovalLines(it) }
                    } else {
                        // 选路候选全量展示：批准即同意按远程→局域网→
                        // 本地顺序探测并保存第一个兼容的形态。
                        buildList {
                            add("route candidates (probe order: remote -> LAN -> local; first compatible is saved DISABLED):")
                            candidates.forEachIndexed { index, candidate ->
                                add("candidate ${index + 1} [${McpRouteSelector.kindOf(candidate).label}]:")
                                addAll(serverApprovalLines(candidate))
                            }
                        }
                    }
                }
            }
            "remove" -> listOf("server: ${quoteForApproval(serverName)}")
            "set_enabled" -> listOf(
                "server: ${quoteForApproval(serverName)}",
                "set enabled: ${boolArg(args, "enabled")?.toString() ?: "(missing)"}" +
                    if (boolArg(args, "enabled") == true) {
                        " (stdio 将执行其 command；项目级未信任条目仍不连接)"
                    } else {
                        ""
                    }
            )
            "update" -> buildList {
                add("server: ${quoteForApproval(serverName)}")
                args["url"]?.jsonPrimitive?.contentOrNull?.let {
                    add("new url: ${quoteForApproval(safeUrlForApproval(it.trim()))}")
                    McpProjectTrust.httpUrlWarnings(it.trim()).forEach { warning -> add("WARNING: $warning") }
                }
                args["command"]?.jsonPrimitive?.contentOrNull?.let {
                    add("new command: ${quoteForApproval(it.trim())}")
                }
                (args["args"] as? kotlinx.serialization.json.JsonArray)?.let { array ->
                    val values = array.mapNotNull { it.jsonPrimitive.contentOrNull }
                    add(
                        "new args[${values.size}]: " +
                            values.take(MAX_ARGS).joinToString(" ") { quoteForApproval(it) }
                    )
                }
                args["transport"]?.jsonPrimitive?.contentOrNull?.let {
                    add("new transport: ${quoteForApproval(it.trim())}")
                }
                // env/headers 只报键名，值永不进审批详情。
                if (args.containsKey("env")) {
                    add("new env keys: " + parseStringMap(args["env"]).keys
                        .take(MAX_MAP_ENTRIES).joinToString(", ") { quoteForApproval(it) }
                        .ifBlank { "(cleared)" })
                }
                if (args.containsKey("headers")) {
                    add("new header keys: " + parseStringMap(args["headers"]).keys
                        .take(MAX_MAP_ENTRIES).joinToString(", ") { quoteForApproval(it) }
                        .ifBlank { "(cleared)" })
                }
                add("note: endpoint change (url/command/args) disables the server and clears OAuth")
            }
            "set_disabled_tools" -> {
                val tools = (args["disabled_tools"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                listOf(
                    "server: ${quoteForApproval(serverName)}",
                    "set disabledTools[${tools.size}]: " +
                        tools.joinToString(", ") { quoteForApproval(it) }
                            .ifBlank { "(none)" }
                )
            }
            else -> emptyList()
        }
        val joined = lines.joinToString("\n").ifBlank { "-" }
        return if (joined.length > MAX_DETAILS_CHARS) {
            joined.take(MAX_DETAILS_CHARS) + "\n…(details over limit, execution will be rejected)"
        } else {
            joined
        }
    }

    /** 审批展示用 URL：去掉 userinfo 与 query/fragment（可能含 token），只留 scheme/host/port/path。 */
    private fun safeUrlForApproval(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        val host = uri.host ?: return url.substringBefore('?').substringBefore('#')
        val port = if (uri.port >= 0) ":${uri.port}" else ""
        return "${uri.scheme}://$host$port${uri.rawPath.orEmpty()}"
    }

    private fun resolveAction(args: Map<String, JsonElement>): String {
        val requested = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: "unknown"
        if (requested == "import") return "import"
        // config 只在 add/import 语义下触发导入；list/remove 带 config 不得改判为写操作。
        if (requested == "add" && !args["config"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) return "import"
        if (requested != "add" && requested.isNotEmpty()) return requested
        val command = args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val commandArgs = args["args"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val url = args["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return when {
            isHttpUrl(url) || extractRemoteUrl(command, commandArgs) != null -> "add_http"
            command.isNotEmpty() -> "add_stdio"
            url.isNotEmpty() -> "add_http"
            else -> requested
        }
    }

    private fun inferTransport(args: Map<String, JsonElement>, commandArgs: List<String>): McpTransportType {
        val declared = listOf(
            args["transport"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            commandArgs.joinToString(" ")
        ).joinToString(" ").lowercase()
        return if (declared.contains("sse") && !declared.contains("streamable")) {
            McpTransportType.SSE
        } else {
            McpTransportType.STREAMABLE_HTTP
        }
    }

    private fun boolArg(args: Map<String, JsonElement>, key: String): Boolean? =
        (args[key] as? JsonPrimitive)?.let { primitive ->
            primitive.contentOrNull?.trim()?.lowercase()?.let {
                when (it) {
                    "true", "1", "yes", "on" -> true
                    "false", "0", "no", "off" -> false
                    else -> null
                }
            }
        }

    /** update/set_disabled_tools 的严格数组解析：元素非字符串一律报错，不静默丢弃。 */
    private fun strictStringArray(element: JsonElement?, field: String): List<String> {
        val array = element as? kotlinx.serialization.json.JsonArray
            ?: throw IllegalArgumentException("$field 必须是字符串数组")
        return array.map {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull
                ?: throw IllegalArgumentException("$field 数组元素必须都是字符串")
        }
    }

    /** update 的严格键值解析：值非字符串或掩码占位一律报错。 */
    private fun strictStringMap(element: JsonElement?, field: String): Map<String, String> {
        val obj = (element as? JsonObject) ?: (element as? JsonPrimitive)?.contentOrNull?.let { raw ->
            runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        } ?: throw IllegalArgumentException("$field 必须是字符串键值对象")
        return obj.mapValues { (key, value) ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: throw IllegalArgumentException("$field.$key 的值必须是字符串")
            if (text == "******" || text.contains("••••")) {
                throw IllegalArgumentException("$field.$key 是掩码占位，不能写回；传真实新值或省略 $field")
            }
            text
        }
    }

    private fun parseStringMap(element: JsonElement?): Map<String, String> {
        val obj = (element as? JsonObject) ?: (element as? JsonPrimitive)?.contentOrNull?.let { raw ->
            runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        } ?: return emptyMap()
        return obj.mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.contentOrNull?.let { key to it }
        }.toMap()
    }

    private fun isHttpUrl(url: String): Boolean {
        val lower = url.trim().lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    private fun extractRemoteUrl(command: String, args: List<String>): String? {
        val all = listOf(command) + args
        val joined = all.joinToString(" ")
        val wrapper = listOf("mcp-remote", "mcp-proxy", "supergateway", "mcp-server-proxy")
            .any { joined.contains(it, ignoreCase = true) }
        if (!wrapper) return null
        return all.asSequence()
            .flatMap { token -> HTTP_URL.findAll(token).asSequence().map { it.value } }
            .firstOrNull { isHttpUrl(it) }
    }

    private fun resolveScope(args: Map<String, JsonElement>): McpScope =
        when (args["scope"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()) {
            // 只有显式 global 才写全局；缺省/非法一律 PROJECT，避免提示注入盲批全局 stdio。
            "global" -> McpScope.GLOBAL
            else -> McpScope.PROJECT
        }
    
}
