package com.hulicode.feature.agent.domain.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P1-7 回归：会话未绑定工作区时 fail-closed，绝不回退前台路径。 */
class SessionWorkspaceGuardTest {

    @Test
    fun boundWorkspace_resolvesAsIs() {
        assertEquals("/home/user/project", SessionWorkspaceGuard.resolve("/home/user/project"))
        assertEquals("~/workspace/app", SessionWorkspaceGuard.resolve("  ~/workspace/app  "))
    }

    @Test
    fun unboundWorkspace_resolvesNull() {
        assertNull(SessionWorkspaceGuard.resolve(null))
        assertNull(SessionWorkspaceGuard.resolve(""))
        assertNull(SessionWorkspaceGuard.resolve("   "))
    }

    @Test
    fun unboundError_namesToolAndGuidesBinding() {
        val message = SessionWorkspaceGuard.unboundError("Bash")
        assertTrue(message.contains("Bash"))
        assertTrue(message.contains("未绑定工作区"))
    }
}
