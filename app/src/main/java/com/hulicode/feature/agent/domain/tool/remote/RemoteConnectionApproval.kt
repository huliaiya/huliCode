package com.hulicode.feature.agent.domain.tool.remote

import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.execution.domain.SavedRemoteConnection

/**
 * remoteConnection 审批快照：审批时解析到的目标 host/port/user/auth/workspace，
 * 执行时按同一 args 重新解析并逐项复核，不一致（审批后配置被改）直接拒绝，
 * 避免「批的是 A 机、切的是 B 机」。快照只在内存、短时有效、执行即消费。
 */
internal data class RemoteApprovalSnapshot(
    val action: String,
    val profileId: String,
    val profileName: String,
    val connectionId: String,
    val host: String,
    val port: Int,
    val username: String,
    val authType: String,
    val workspace: String,
    val createdAtMs: Long
) {
    /** use 目标是否已完整解析；未解析的审批不得在执行时蒙混过关。 */
    val resolved: Boolean
        get() = action != "use" || (profileId.isNotBlank() && host.isNotBlank() && port > 0)

    fun matches(other: RemoteApprovalSnapshot): Boolean =
        action == other.action &&
            profileId == other.profileId &&
            connectionId == other.connectionId &&
            host.equals(other.host, ignoreCase = true) &&
            port == other.port &&
            username == other.username &&
            authType == other.authType &&
            workspace == other.workspace

    fun details(): String {
        fun clip(value: String): String =
            value.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(200)
        if (action != "use") {
            return "profile: ${clip(profileName)} (${clip(profileId)})"
        }
        return buildList {
            add("profile: ${clip(profileName)} (${clip(profileId)})")
            add("connection: ${clip(connectionId)}")
            if (host.isNotBlank()) {
                add("host: ${clip(host)}:$port")
                add("user: ${clip(username)}")
                add("auth: ${clip(authType)}")
            } else {
                add("host: (unresolved, verify in Settings before approving)")
            }
            add("workspace: ${clip(workspace.ifBlank { "(default)" })}")
        }.joinToString("\n")
    }
}

/** 按 profile_id / connection_id 解析 use 目标；解析不到返回 host 为空的未解析快照。 */
internal fun resolveRemoteApprovalSnapshot(
    action: String,
    profileId: String,
    connectionId: String,
    profiles: List<ContainerProfile>,
    connections: List<SavedRemoteConnection>,
    nowMs: Long
): RemoteApprovalSnapshot {
    if (action == "use_local") {
        val local = profiles.firstOrNull { it.mode == ExecutionMode.LOCAL_PROOT }
            ?: ContainerProfile.BUILTIN_ALPINE
        return RemoteApprovalSnapshot(
            action = action,
            profileId = local.id,
            profileName = local.name,
            connectionId = "",
            host = "",
            port = 0,
            username = "",
            authType = "",
            workspace = "",
            createdAtMs = nowMs
        )
    }
    val remoteProfiles = profiles.filter { it.mode == ExecutionMode.REMOTE_SSH }
    val target = when {
        profileId.isNotEmpty() -> remoteProfiles.firstOrNull { it.id == profileId }
        connectionId.isNotEmpty() -> remoteProfiles.filter {
            (it.rootfsSource as? RootfsSource.RemoteSsh)?.connectionId == connectionId
        }.singleOrNull()
        else -> null
    }
    val ssh = target?.rootfsSource as? RootfsSource.RemoteSsh
    val connection = connections.firstOrNull { it.id == (ssh?.connectionId ?: connectionId) }
    return RemoteApprovalSnapshot(
        action = action,
        profileId = target?.id ?: profileId,
        profileName = target?.name ?: profileId.ifBlank { "(by connection)" },
        connectionId = ssh?.connectionId ?: connectionId,
        host = connection?.host.orEmpty(),
        port = connection?.port ?: 0,
        username = connection?.username.orEmpty(),
        authType = connection?.authType.orEmpty(),
        workspace = ssh?.remoteWorkspacePath.orEmpty(),
        createdAtMs = nowMs
    )
}
