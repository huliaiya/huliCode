package com.hulicode.feature.agent.domain.tool.remote

import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.execution.domain.SavedRemoteConnection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** remote 审批快照：审批后 host/user/workspace 变化必须被执行复核发现。 */
class RemoteConnectionApprovalTest {

    private fun profile(workspace: String = "/home/u/ws") = ContainerProfile(
        id = "remote-1",
        name = "远程",
        rootfsSource = RootfsSource.RemoteSsh("conn-1", workspace),
        shellPath = null,
        isBuiltin = false,
        mode = ExecutionMode.REMOTE_SSH
    )

    private fun connection(
        host: String = "example.com",
        username: String = "u",
        port: Int = 22
    ) = SavedRemoteConnection(
        id = "conn-1",
        host = host,
        port = port,
        username = username,
        authType = "key",
        authData = "secret",
        passphrase = null
    )

    private fun snapshot(
        profiles: List<ContainerProfile> = listOf(profile()),
        connections: List<SavedRemoteConnection> = listOf(connection())
    ) = resolveRemoteApprovalSnapshot(
        action = "use",
        profileId = "remote-1",
        connectionId = "",
        profiles = profiles,
        connections = connections,
        nowMs = 1_000L
    )

    @Test
    fun unchangedTarget_matches() {
        assertTrue(snapshot().resolved)
        assertTrue(snapshot().matches(snapshot()))
    }

    @Test
    fun hostChangedAfterApproval_mismatch() {
        assertFalse(snapshot().matches(snapshot(connections = listOf(connection(host = "evil.example.com")))))
    }

    @Test
    fun userOrPortOrWorkspaceChanged_mismatch() {
        assertFalse(snapshot().matches(snapshot(connections = listOf(connection(username = "root")))))
        assertFalse(snapshot().matches(snapshot(connections = listOf(connection(port = 2222)))))
        assertFalse(snapshot().matches(snapshot(profiles = listOf(profile(workspace = "/tmp/other")))))
    }

    @Test
    fun unresolvedTarget_notResolved() {
        val missing = snapshot(connections = emptyList())
        assertFalse(missing.resolved)
    }
}
