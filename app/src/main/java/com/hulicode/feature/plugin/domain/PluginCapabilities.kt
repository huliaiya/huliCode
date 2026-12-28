package com.hulicode.feature.plugin.domain

/**
 * 插件逐能力授权：启用只放行低危声明式贡献；高危能力必须在启用确认清单里
 * 逐项打开（默认关），或之后在插件详情里单独开关。
 *
 * 授权集合存放在宿主私有 registry 的 [com.hulicode.feature.plugin.data.PluginRecord]
 * 里，并绑定包摘要（archiveSha256）与安装代际（installRevision）：换包即换代际，
 * 旧授权在新包上自动不匹配，不依赖安装后异步撤销的时序（崩溃窗口也不继承）。
 * Shizuku / 悬浮窗 / 备份 / 聊天显示仍走各自的授权仓库，同样绑定摘要与代际。
 */
enum class PluginCapability(val key: String, val highRisk: Boolean) {
    /** 技能 / 子代理 / 语言 / 补全 / 主题 / UI 入口等声明式贡献，随启用生效。 */
    DECLARATIVE("declarative", highRisk = false),

    // 容器内运行时进程 + AI 工具 + observe hook：进程可在容器内执行任意命令，
    // 属高危，默认关，须在启用清单或详情里逐项打开。
    RUNTIME("runtime", highRisk = true),

    // 宿主文件 API：读写删容器、工作区与配置目录（含其它插件文件）。
    FILE_ACCESS("file_access", highRisk = true),

    // 宿主会话 API：列举、读取、发送、改名与删除当前工作区会话。
    CHAT_ACCESS("chat_access", highRisk = true),

    // 系统剪贴板读写。
    CLIPBOARD("clipboard", highRisk = true),

    // 以插件身份执行内置与 MCP 工具。
    TOOL_EXECUTION("tool_execution", highRisk = true),

    // 宿主代发的公网 HTTP 请求。
    NETWORK("network", highRisk = true),

    // 注册或修改插件自有模型供应商（可改 baseUrl 与模型列表）。
    PROVIDER_MANAGEMENT("provider_management", highRisk = true),

    // 把远程端口转发到本机 loopback。
    PORT_FORWARDING("port_forwarding", highRisk = true),

    /** transform / review hook：可改写工具参数、结果、provider HTTP 请求或代审核权限。 */
    HOOK_TRANSFORM("hook_transform", highRisk = true),

    /** 插件声明的远程 HTTP MCP server（连接插件指定的端点）。 */
    MCP("mcp", highRisk = true),

    /**
     * 插件声明的本地 stdio MCP server（在容器内执行插件指定的命令）。
     * 与远程 MCP 分开授权：批准连接远程端点不等于批准执行本地命令；
     * 旧版已授的 "mcp" 只覆盖远程项，stdio 项需重新逐项打开。
     */
    MCP_STDIO("mcp_stdio", highRisk = true),

    /** 调用使用者已配置的 AI 供应商（消耗其额度）。 */
    MODEL_ACCESS("model_access", highRisk = true),

    /** 插件提供的执行后端（文件与命令走插件进程）。 */
    EXECUTION_BACKEND("execution_backend", highRisk = true),

    /** 插件 Agent 工作流。 */
    WORKFLOW("workflow", highRisk = true),

    /** 插件外部会话源（读取 / 创建外部会话）。 */
    EXTERNAL_SESSION("external_session", highRisk = true),

    /** 语言服务器及其容器内安装命令。 */
    LANGUAGE_SERVER("language_server", highRisk = true);

    companion object {
        fun fromKey(key: String): PluginCapability? = entries.firstOrNull { it.key == key }
    }
}

/** 该插件实际声明了哪些能力（只列清单里真实存在的，确认清单据此展示）。 */
fun declaredCapabilities(content: PluginContent): List<PluginCapability> = buildList {
    if (content.skills.isNotEmpty() || content.agents.isNotEmpty() ||
        content.languages.isNotEmpty() || content.completions.isNotEmpty() ||
        content.workspaceTools.isNotEmpty() || content.uiEntries.isNotEmpty() ||
        content.themes.isNotEmpty() || content.configPage != null
    ) {
        add(PluginCapability.DECLARATIVE)
    }
    if (content.runtime != null || content.tools.isNotEmpty() ||
        content.hooks.any { it.mode == PluginHookModes.OBSERVE }
    ) {
        add(PluginCapability.RUNTIME)
    }
    if (content.hooks.any { it.mode != PluginHookModes.OBSERVE }) {
        add(PluginCapability.HOOK_TRANSFORM)
    }
    if (content.mcp.any { !it.config.isStdio }) add(PluginCapability.MCP)
    if (content.mcp.any { it.config.isStdio }) add(PluginCapability.MCP_STDIO)
    if (content.modelAccess != null) add(PluginCapability.MODEL_ACCESS)
    if (content.executionBackends.isNotEmpty()) add(PluginCapability.EXECUTION_BACKEND)
    if (content.workflows.isNotEmpty()) add(PluginCapability.WORKFLOW)
    if (content.sessions.isNotEmpty()) add(PluginCapability.EXTERNAL_SESSION)
    if (content.languageServers.isNotEmpty()) add(PluginCapability.LANGUAGE_SERVER)
    // 宿主 API 能力没有 manifest 声明字段：凡是能跑页面 JS 或运行时进程的插件
    // 都可能调用，故一律列入确认清单逐项授权，默认关。纯声明式插件（只有
    // 技能/主题等、无页面无进程）不列，也调不到这些方法。
    if (content.runtime != null || content.uiEntries.isNotEmpty() ||
        content.configPage != null || content.overlay != null
    ) {
        add(PluginCapability.FILE_ACCESS)
        add(PluginCapability.CHAT_ACCESS)
        add(PluginCapability.CLIPBOARD)
        add(PluginCapability.TOOL_EXECUTION)
        add(PluginCapability.NETWORK)
        add(PluginCapability.PROVIDER_MANAGEMENT)
        add(PluginCapability.PORT_FORWARDING)
    }
}

/**
 * 当前安装实例实际获授的能力。授权必须与当前包摘要、安装代际完全一致，
 * 且只保留该包真实声明的能力；任一不一致（换包、重装、旧版记录无绑定）一律为空。
 */
fun InstalledPlugin.grantedCapabilities(): Set<PluginCapability> {
    val record = record
    if (record.capabilityArchiveSha256 == null ||
        record.capabilityArchiveSha256 != record.archiveSha256 ||
        record.capabilityInstallRevision != record.installRevision
    ) {
        return emptySet()
    }
    val declared = declaredCapabilities(content).toSet()
    return record.grantedCapabilities
        .mapNotNull { PluginCapability.fromKey(it) }
        .filter { it in declared }
        .toSet()
}

/**
 * 低危能力随启用生效（启用确认清单一并展示）；高危能力必须单独获授，
 * 默认关，靠这里 fail-closed。旧版已启用插件升级后高危能力自动关，
 * 需在详情里逐项打开或重新启用确认。
 */
fun InstalledPlugin.hasCapability(capability: PluginCapability): Boolean =
    isActive && (!capability.highRisk || capability in grantedCapabilities())

/**
 * 安装来源身份：同 ID 换来源（本地 ↔ 索引、换索引源、换仓库、官方 ↔ 非官方）
 * 时旧包的 secrets 与数据目录不得被新包继承。本地包以仓库声明区分，
 * 避免同 ID 本地包冒充已安装插件接管其数据。
 */
fun pluginSourceIdentity(
    originKind: String,
    sourceId: String?,
    indexUrl: String?,
    repository: String?,
    official: Boolean,
    manifestRepository: String?,
    archiveSha256: String? = null
): String = listOf(
    originKind,
    sourceId.orEmpty(),
    indexUrl.orEmpty().trimEnd('/').lowercase(),
    (repository ?: manifestRepository).orEmpty().trimEnd('/').lowercase(),
    if (official) "official" else "community",
    // 本地包的 repository 是包内自声明、无从证明：同 ID 本地换包只有包摘要
    // 完全一致才算同来源，否则清旧 secrets 与数据，防冒充更新接管。
    if (originKind == PluginInstallOrigin.KIND_LOCAL) archiveSha256.orEmpty().lowercase() else ""
).joinToString("|")

/** 已安装记录的来源身份；旧记录缺字段时按其现有字段拼，换包比对仍 fail-closed。 */
fun com.hulicode.feature.plugin.data.PluginRecord.sourceIdentity(manifestRepository: String?): String =
    pluginSourceIdentity(origin, sourceId, indexUrl, repository, official, manifestRepository, archiveSha256)
