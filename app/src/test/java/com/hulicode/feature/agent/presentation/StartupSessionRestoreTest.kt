package com.hulicode.feature.agent.presentation

import com.hulicode.feature.agent.presentation.session.builtinInstancePrefix
import com.hulicode.feature.agent.presentation.session.legacySshInstanceIdCandidates
import com.hulicode.feature.agent.presentation.session.legacyUnconfiguredInstanceId
import com.hulicode.feature.agent.presentation.session.resolveStartupSessionId
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun legacySshCandidatesRequireAllFourSegments() {
        val candidates = legacySshInstanceIdCandidates(
            instanceId = "builtin:remote-ssh:profile-1",
            host = "Example.COM",
            port = 2222,
            username = "alice",
            remoteRoot = "/home/alice/workspace/"
        )
        // host 大小写与远程路径尾斜杠归一变体都在，四段精确拼进旧身份。
        assertTrue(
            "builtin:remote-ssh:profile-1\u0000example.com\u00002222\u0000alice\u0000/home/alice/workspace" in candidates
        )
        assertTrue(candidates.all { it.startsWith("builtin:remote-ssh:profile-1\u0000") })
        // 同 profile 改 host：旧 host 的身份不在候选里，不救援不误绑。
        assertTrue(candidates.none { it.contains("other.example.com") })
        // 任一段缺失/非法都不救援，绝不退化为 profile 前缀匹配。
        assertTrue(legacySshInstanceIdCandidates("builtin:remote-ssh:p", "", 22, "a", "/r").isEmpty())
        assertTrue(legacySshInstanceIdCandidates("builtin:remote-ssh:p", "h", 0, "a", "/r").isEmpty())
        assertTrue(legacySshInstanceIdCandidates("builtin:remote-ssh:p", "h", 22, "", "/r").isEmpty())
        assertTrue(legacySshInstanceIdCandidates("builtin:remote-ssh:p", "h", 22, "a", "").isEmpty())
        assertTrue(legacySshInstanceIdCandidates("builtin:local-proot:p", "h", 22, "a", "/r").isEmpty())
    }
}
