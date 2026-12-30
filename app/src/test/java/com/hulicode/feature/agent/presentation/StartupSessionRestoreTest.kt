package com.hulicode.feature.agent.presentation

import com.hulicode.feature.agent.presentation.session.builtinInstancePrefix
import com.hulicode.feature.agent.presentation.session.legacyUnconfiguredInstanceId
import com.hulicode.feature.agent.presentation.session.resolveStartupSessionId
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StartupSessionRestoreTest {

    @Test
    fun activityRecreationRestoresSavedSessionEvenWhenStartupPrefersNewSession() {
        assertEquals(
            "session-a",
            resolveStartupSessionId(
                pendingSessionId = null,
                savedSessionId = "session-a",
                restoreSavedSession = true,
                savedSessionRunning = false,
                recentSessionId = "session-b",
                emptyRecentSessionId = "session-c",
                startupSessionMode = StartupSessionMode.NEW_SESSION
            )
        )
    }

    @Test
    fun coldLaunchWithNewSessionPreferenceUsesEmptySession() {
        assertEquals(
            "session-c",
            resolveStartupSessionId(
                pendingSessionId = null,
                savedSessionId = "session-a",
                restoreSavedSession = false,
                savedSessionRunning = false,
                recentSessionId = "session-b",
                emptyRecentSessionId = "session-c",
                startupSessionMode = StartupSessionMode.NEW_SESSION
            )
        )
    }

    @Test
    fun coldLaunchWithNewSessionPreferenceCreatesSessionWhenThereIsNoEmptySession() {
        assertNull(
            resolveStartupSessionId(
                pendingSessionId = null,
                savedSessionId = "session-a",
                restoreSavedSession = false,
                savedSessionRunning = false,
                recentSessionId = "session-b",
                emptyRecentSessionId = null,
                startupSessionMode = StartupSessionMode.NEW_SESSION
            )
        )
    }

    @Test
    fun coldLaunchWithRecentSessionPreferenceUsesSavedSessionWhenValid() {
        assertEquals(
            "session-a",
            resolveStartupSessionId(
                pendingSessionId = null,
                savedSessionId = "session-a",
                restoreSavedSession = false,
                savedSessionRunning = false,
                recentSessionId = "session-b",
                emptyRecentSessionId = null,
                startupSessionMode = StartupSessionMode.RECENT_SESSION
            )
        )
    }

    @Test
    fun pendingFollowSessionHasPriorityOverRestoredSession() {
        assertEquals(
            "session-pending",
            resolveStartupSessionId(
                pendingSessionId = "session-pending",
                savedSessionId = "session-a",
                restoreSavedSession = true,
                savedSessionRunning = true,
                recentSessionId = "session-b",
                emptyRecentSessionId = "session-c",
                startupSessionMode = StartupSessionMode.NEW_SESSION
            )
        )
    }

    @Test
    fun runningSavedSessionIsKeptWhenColdLaunchHasNoRestoreFlag() {
        assertEquals(
            "session-a",
            resolveStartupSessionId(
                pendingSessionId = null,
                savedSessionId = "session-a",
                restoreSavedSession = false,
                savedSessionRunning = true,
                recentSessionId = "session-b",
                emptyRecentSessionId = "session-c",
                startupSessionMode = StartupSessionMode.NEW_SESSION
            )
        )
    }

    @Test
    fun focusJitterRestoresPreviousSessionOverStartupMode() {
        // SSH 断连重连/容器重启后焦点回到同一工作区：恢复抖动前会话，
        // 不按 NEW_SESSION 启动模式落到空会话。
        assertEquals(
            "session-before-jitter",
            resolveStartupSessionId(
                pendingSessionId = null,
                savedSessionId = "session-a",
                restoreSavedSession = false,
                savedSessionRunning = false,
                recentSessionId = "session-b",
                emptyRecentSessionId = "session-c",
                startupSessionMode = StartupSessionMode.NEW_SESSION,
                jitterRestoreSessionId = "session-before-jitter"
            )
        )
    }

    @Test
    fun pendingFollowStillBeatsJitterRestore() {
        assertEquals(
            "session-pending",
            resolveStartupSessionId(
                pendingSessionId = "session-pending",
                savedSessionId = null,
                restoreSavedSession = false,
                savedSessionRunning = false,
                recentSessionId = "session-b",
                emptyRecentSessionId = null,
                startupSessionMode = StartupSessionMode.NEW_SESSION,
                jitterRestoreSessionId = "session-before-jitter"
            )
        )
    }

    @Test
    fun builtinInstancePrefixOnlyMatchesBuiltinBackends() {
        assertEquals("builtin:remote-ssh:", builtinInstancePrefix("builtin:remote-ssh:profile-1"))
        assertEquals("builtin:local-proot:", builtinInstancePrefix("builtin:local-proot:profile-1"))
        assertNull(builtinInstancePrefix("plugin:backend:instance"))
        assertNull(builtinInstancePrefix(""))
    }

    @Test
    fun legacyUnconfiguredInstanceIdOnlyForSshProfile() {
        assertEquals(
            "builtin:remote-ssh:unconfigured:profile-1",
            legacyUnconfiguredInstanceId("builtin:remote-ssh:profile-1")
        )
        assertNull(legacyUnconfiguredInstanceId("builtin:local-proot:profile-1"))
        assertNull(legacyUnconfiguredInstanceId("builtin:remote-ssh:"))
        assertNull(legacyUnconfiguredInstanceId("plugin:backend:instance"))
    }
}
