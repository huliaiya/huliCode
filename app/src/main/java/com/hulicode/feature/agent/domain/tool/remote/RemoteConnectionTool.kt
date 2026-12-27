package com.hulicode.feature.agent.domain.tool.remote

import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionModeStore
import com.hulicode.feature.execution.domain.RemoteConnectionSource
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 连接与同步工具：让 AI 查看已保存的远程连接、当前执行环境与 SSH 连接状态，
 * 并在本地容器与远程 SSH 之间切换执行后端。
 *
 * 连接参数由 ActiveRemoteConnectionResolver 按激活容器 profile 实时解析，
 * 这里只负责切换 profile / 后端；实际的 SSH 建连、重连与断开由应用的常驻订阅完成。
 */
@Singleton
class RemoteConnectionTool @Inject constructor(
    private val containerSettings: ContainerSettings,
    private val remoteConnections: RemoteConnectionSource,
    private val executionModeStore: ExecutionModeStore,
    private val executionBackendRegistry: ExecutionBackendRegistry
) : AgentTool() {

    // 审批构建是同步的，提前缓存 profile/连接快照，use 审批才能展示目标
    // host/user/workspace 而不是只有 action（盲批切到攻击者远程机）。
    @Volatile private var cachedProfiles: List<ContainerProfile> = emptyList()
    @Volatile private var cachedConnections: List<com.hulicode.feature.execution.domain.SavedRemoteConnection> =
        emptyList()

    init {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            runCatching { containerSettings.customProfilesFlow.collect { cachedProfiles = it } }
        }
        scope.launch {
            runCatching { remoteConnections.connections().collect { cachedConnections = it } }
        }
    }

    override val name = "remoteConnection"

    override val description =
        "查看和切换 HuliCode 的远程连接与执行环境。可列出已保存的 SSH/SFTP/FTP 连接、当前执行后端与 SSH 工作区，" +
            "也可切换到某个远程容器（AI 随后的命令、文件读写、终端都会在该服务器上执行）或切回本地容器。" +
            "切换只改变执行环境，不会修改或删除连接配置。"

    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val capabilities = setOf(ToolCapability.READ_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (args["action"]?.jsonPrimitive?.contentOrNull) {
            "list", "status" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            else -> setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.EXECUTE_COMMANDS)
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作：list=列出已保存连接；status=当前执行环境与连接状态；use=切换到指定远程容器；use_local=切回本地容器",
            enum = listOf("list", "status", "use", "use_local")
        ),
        "profile_id" to ToolParameter(
            name = "profile_id",
            type = ParameterType.STRING,
            description = "use 时必填：要切换到的远程容器 profile id（可先用 list 查看候选）",
            required = false
        ),
        "connection_id" to ToolParameter(
            name = "connection_id",
            type = ParameterType.STRING,
            description = "use 时可选：直接指定连接 id，只在存在唯一匹配的远程容器时可省略 profile_id",
            required = false
        )
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = args["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val summaryRes = when (action) {
            "use" -> com.hulicode.R.string.tool_confirm_remote_summary_use
            "use_local" -> com.hulicode.R.string.tool_confirm_remote_summary_use_local
            "status" -> com.hulicode.R.string.tool_confirm_remote_summary_status
            else -> com.hulicode.R.string.tool_confirm_remote_summary_list
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = com.hulicode.R.string.tool_confirm_remote_title,
            summaryRes = summaryRes,
            detailsRes = com.hulicode.R.string.tool_confirm_remote_details,
            detailsArgs = listOf(action, approvalTargetDetails(action, args)),
            argsPreview = argsPreview,
            // 切换执行环境必须在 App 内看完目标 host/user/workspace 才能批准。
            requiresInAppConfirmation = action == "use" || action == "use_local"
        )
    }

    /** use 审批的目标详情：profile/connection id + 解析到的 host:port、user、远程工作区。 */
    private fun approvalTargetDetails(action: String, args: Map<String, JsonElement>): String {
        if (action != "use") return "-"
        val profileId = args["profile_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val connectionId = args["connection_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val remoteProfiles = (cachedProfiles + listOf(ContainerProfile.BUILTIN_ALPINE))
            .filter { it.mode == ExecutionMode.REMOTE_SSH }
        val target = when {
            profileId.isNotEmpty() -> remoteProfiles.firstOrNull { it.id == profileId }
            connectionId.isNotEmpty() -> remoteProfiles.filter {
                (it.rootfsSource as? RootfsSource.RemoteSsh)?.connectionId == connectionId
            }.singleOrNull()
            else -> null
        }
        val ssh = target?.rootfsSource as? RootfsSource.RemoteSsh
        val connection = cachedConnections.firstOrNull {
            it.id == (ssh?.connectionId ?: connectionId)
        }
        fun clip(value: String): String =
            value.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(200)
        return buildList {
            add("profile: ${clip(target?.let { "${it.name} (${it.id})" } ?: profileId.ifBlank { "(by connection)" })}")
            add("connection: ${clip(ssh?.connectionId ?: connectionId)}")
            if (connection != null) {
                add("host: ${clip(connection.host)}:${connection.port}")
                add("user: ${clip(connection.username)}")
                add("auth: ${clip(connection.authType)}")
            } else {
                add("host: (unresolved, verify in Settings before approving)")
            }
            add("workspace: ${clip(ssh?.remoteWorkspacePath.orEmpty().ifBlank { "(default)" })}")
        }.joinToString("\n")
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return ToolResult.Error("缺少必需参数：action")

        return when (action) {
            "list" -> listConnections()
            "status" -> status()
            "use" -> useRemote(args)
            "use_local" -> useLocal()
            else -> ToolResult.Error("未知的 action：$action")
        }
    }

    private suspend fun listConnections(): ToolResult {
        val connections = remoteConnections.connections().first()
        val profiles = containerSettings.customProfilesFlow.first() +
            listOf(ContainerProfile.BUILTIN_ALPINE)
        val remoteProfiles = profiles.filter { it.mode == ExecutionMode.REMOTE_SSH }
        return ToolResult.Success(
            buildJsonObject {
                put(
                    "connections",
                    buildJsonArray {
                        connections.forEach { conn ->
                            add(
                                buildJsonObject {
                                    put("id", conn.id)
                                    put("host", conn.host)
                                    put("port", conn.port)
                                    put("username", conn.username)
                                    put("authType", conn.authType)
                                }
                            )
                        }
                    }
                )
                put(
                    "remoteProfiles",
                    buildJsonArray {
                        remoteProfiles.forEach { profile ->
                            val ssh = profile.rootfsSource as? RootfsSource.RemoteSsh
                            add(
                                buildJsonObject {
                                    put("profileId", profile.id)
                                    put("name", profile.name)
                                    put("connectionId", ssh?.connectionId.orEmpty())
                                    put("remoteWorkspacePath", ssh?.remoteWorkspacePath.orEmpty())
                                }
                            )
                        }
                    }
                )
                put("activeProfileId", containerSettings.activeProfileIdFlow.first())
            }
        )
    }

    private suspend fun status(): ToolResult {
        val backend = executionBackendRegistry.currentBackend()
        val activeProfileId = containerSettings.activeProfileIdFlow.first()
        val profiles = containerSettings.customProfilesFlow.first() +
            listOf(ContainerProfile.BUILTIN_ALPINE)
        val activeProfile = profiles.firstOrNull { it.id == activeProfileId }
        val ssh = activeProfile?.rootfsSource as? RootfsSource.RemoteSsh
        val connection = ssh?.let { source ->
            remoteConnections.connections().first().firstOrNull { it.id == source.connectionId }
        }
        return ToolResult.Success(
            buildJsonObject {
                put("backendId", backend.id)
                put("backendName", backend.displayName)
                put("isRemote", backend.id == ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID)
                put("activeProfileId", activeProfileId)
                put("activeProfileName", activeProfile?.name.orEmpty())
                put("connectionId", ssh?.connectionId.orEmpty())
                put("host", connection?.host.orEmpty())
                put("port", connection?.port ?: 0)
                put("username", connection?.username.orEmpty())
                put("remoteWorkspacePath", ssh?.remoteWorkspacePath.orEmpty())
            }
        )
    }

    private suspend fun useRemote(args: Map<String, JsonElement>): ToolResult {
        val profileId = args["profile_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val connectionId = args["connection_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (profileId.isEmpty() && connectionId.isEmpty()) {
            return ToolResult.Error("use 需要 profile_id 或 connection_id")
        }
        val profiles = containerSettings.customProfilesFlow.first() +
            listOf(ContainerProfile.BUILTIN_ALPINE)
        val remoteProfiles = profiles.filter { it.mode == ExecutionMode.REMOTE_SSH }
        val target = when {
            profileId.isNotEmpty() -> remoteProfiles.firstOrNull { it.id == profileId }
            else -> remoteProfiles.filter {
                (it.rootfsSource as? RootfsSource.RemoteSsh)?.connectionId == connectionId
            }.singleOrNull()
        } ?: return ToolResult.Error(
            if (profileId.isNotEmpty()) "未找到远程容器 profile：$profileId"
            else "未找到唯一匹配连接 $connectionId 的远程容器，请改用 profile_id"
        )

        if (executionBackendRegistry.currentBackend().id != ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID) {
            executionModeStore.setActiveBackendId(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID)
        }
        containerSettings.setActiveProfile(target.id)
        executionModeStore.setActiveBackendId(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID)
        executionBackendRegistry.setActiveBackend(ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID)
        val ssh = target.rootfsSource as? RootfsSource.RemoteSsh
        return ToolResult.Success(
            buildJsonObject {
                put("profileId", target.id)
                put("profileName", target.name)
                put("connectionId", ssh?.connectionId.orEmpty())
                put("remoteWorkspacePath", ssh?.remoteWorkspacePath.orEmpty())
                put("message", "已切换到远程执行环境，后续命令与文件读写将走该服务器")
            }
        )
    }

    private suspend fun useLocal(): ToolResult {
        val local = containerSettings.customProfilesFlow.first()
            .firstOrNull { it.mode == ExecutionMode.LOCAL_PROOT }
            ?: ContainerProfile.BUILTIN_ALPINE
        containerSettings.setActiveProfile(local.id)
        executionModeStore.setActiveBackendId(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID)
        executionBackendRegistry.setActiveBackend(ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID)
        return ToolResult.Success(
            buildJsonObject {
                put("profileId", local.id)
                put("profileName", local.name)
                put("message", "已切回本地容器执行环境")
            }
        )
    }
}
