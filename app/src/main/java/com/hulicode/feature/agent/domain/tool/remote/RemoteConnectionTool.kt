package com.hulicode.feature.agent.domain.tool.remote

import com.hulicode.core.util.AppCoroutineExceptionHandler

import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionModeStore
import com.hulicode.feature.execution.domain.RemoteConnectionSource
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.run.runCollectorLoop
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

    /**
     * 审批快照（callId → 快照）：审批展示什么，执行就复核什么；
     * 审批后 host/user/workspace 被改则拒绝执行，要求重新审批。
     * 以 callId 为键而非参数串：并发同参审批互不覆盖、互不消费，
     * 被拒/超时残留的快照也不会被后续同参调用误消费（按 TTL 清理）。
     */
    private val approvalSnapshots =
        java.util.concurrent.ConcurrentHashMap<String, RemoteApprovalSnapshot>()

    init {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())
        // 重启环收集：此前 runCatching{collect} 吞掉取消与异常后收集器
        // 直接退出，审批快照缓存永久冻结在旧值。
        scope.launch {
            runCollectorLoop("远程容器 profile 缓存") {
                containerSettings.customProfilesFlow.collect { cachedProfiles = it }
            }
        }
        scope.launch {
            runCollectorLoop("远程连接缓存") {
                remoteConnections.connections().collect { cachedConnections = it }
            }
        }
    }

    override val name = "remoteConnection"

    override val description = "查看/切换远程连接与执行环境：列出已保存 SSH/SFTP/FTP 连接与当前后端，切换到远程容器（后续命令/文件/终端都在该服务器执行）或切回本地。只改执行环境，不改/不删连接配置。"

    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val capabilities = setOf(ToolCapability.READ_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (normalizeAction(args)) {
            "list", "status" -> setOf(ToolCapability.READ_AGENT_CONFIG)
            else -> setOf(ToolCapability.READ_AGENT_CONFIG, ToolCapability.EXECUTE_COMMANDS)
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "list/status/use/use_local",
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

    override suspend fun buildPermissionRequestAsync(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        // 异步审批读实时配置做快照，展示与执行复核用同一份解析结果。
        val action = normalizeAction(args)
        if (action == "use" || action == "use_local") {
            val profiles = runCatchingCancellable {
                containerSettings.customProfilesFlow.first() + listOf(ContainerProfile.BUILTIN_ALPINE)
            }.getOrDefault(cachedProfiles + listOf(ContainerProfile.BUILTIN_ALPINE))
            val connections = runCatchingCancellable { remoteConnections.connections().first() }
                .getOrDefault(cachedConnections)
            val snapshot = resolveRemoteApprovalSnapshot(
                action = action,
                profileId = args["profile_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                connectionId = args["connection_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                profiles = profiles,
                connections = connections,
                nowMs = System.currentTimeMillis()
            )
            storeSnapshot(callId, snapshot)
            return permissionRequest(callId, action, argsPreview, snapshot.details())
        }
        return permissionRequest(callId, action, argsPreview, "-")
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = normalizeAction(args)
        val details = if (action == "use" || action == "use_local") {
            val snapshot = resolveRemoteApprovalSnapshot(
                action = action,
                profileId = args["profile_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                connectionId = args["connection_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                profiles = cachedProfiles + listOf(ContainerProfile.BUILTIN_ALPINE),
                connections = cachedConnections,
                nowMs = System.currentTimeMillis()
            )
            storeSnapshot(callId, snapshot)
            snapshot.details()
        } else {
            "-"
        }
        return permissionRequest(callId, action, argsPreview, details)
    }

    private fun permissionRequest(
        callId: String,
        action: String,
        argsPreview: String,
        details: String
    ): PendingToolPermission {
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
            detailsArgs = listOf(action, details),
            argsPreview = argsPreview,
            // 切换执行环境必须在 App 内看完目标 host/user/workspace 才能批准。
            requiresInAppConfirmation = action == "use" || action == "use_local"
        )
    }

    // action 单一规范化口径：审批构建、能力判定、强确认与执行必须一致，
    // 否则 " use " / "USE" 会以 list 摘要骗批、执行时却真的切换远程机。
    private fun normalizeAction(args: Map<String, JsonElement>): String =
        args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()

    private fun storeSnapshot(callId: String, snapshot: RemoteApprovalSnapshot) {
        val now = System.currentTimeMillis()
        approvalSnapshots.entries.removeIf { now - it.value.createdAtMs > APPROVAL_SNAPSHOT_TTL_MS }
        approvalSnapshots[callId] = snapshot
    }

    /**
     * 执行复核：有未过期审批快照时，实时解析结果必须与快照一致
     * （host/port/user/auth/workspace/profile/connection），否则拒绝。
     * 无快照表示未经审批构建（AUTO 模式使用者自选最高权限），不额外拦截。
     */
    private suspend fun verifyApprovalSnapshot(
        action: String,
        args: Map<String, JsonElement>,
        callId: String?
    ): String? {
        val snapshot = callId?.let { approvalSnapshots.remove(it) } ?: return null
        if (System.currentTimeMillis() - snapshot.createdAtMs > APPROVAL_SNAPSHOT_TTL_MS) {
            return "远程切换审批已过期，请重新发起并确认目标 host/user/workspace"
        }
        if (!snapshot.resolved) {
            return "审批时远程目标未解析（host 为空），拒绝执行；请在设置里确认连接后重新发起"
        }
        val profiles = containerSettings.customProfilesFlow.first() +
            listOf(ContainerProfile.BUILTIN_ALPINE)
        val connections = remoteConnections.connections().first()
        val current = resolveRemoteApprovalSnapshot(
            action = action,
            profileId = args["profile_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
            connectionId = args["connection_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
            profiles = profiles,
            connections = connections,
            nowMs = System.currentTimeMillis()
        )
        return if (snapshot.matches(current)) {
            null
        } else {
            "远程目标已在审批后变化（host/user/workspace 与审批快照不一致），拒绝执行；请重新发起并确认"
        }
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        executeInternal(args, callId = null)

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.hulicode.feature.agent.domain.model.AgentContext
    ): ToolResult = executeInternal(args, callId = context.toolCallId)

    private suspend fun executeInternal(
        args: Map<String, JsonElement>,
        callId: String?
    ): ToolResult {
        val action = normalizeAction(args)
        if (action.isEmpty()) return ToolResult.Error("缺少必需参数：action")

        return when (action) {
            "list" -> listConnections()
            "status" -> status()
            "use", "use_local" -> {
                verifyApprovalSnapshot(action, args, callId)?.let { return ToolResult.Error(it) }
                if (action == "use") useRemote(args) else useLocal()
            }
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

    private companion object {
        const val APPROVAL_SNAPSHOT_TTL_MS = 10 * 60 * 1000L
    }
}
