package com.hulicode.feature.agent.domain.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionArtifactGuardTest {

    @Test
    fun normalArtifactInWorkspace_isDeletable() {
        assertTrue(
            SessionArtifactGuard.isDeletableArtifact(
                "/storage/emulated/0/ws/out.txt", "/storage/emulated/0/ws", null
            )
        )
    }

    @Test
    fun workspaceRootAndAncestor_areRejected() {
        assertFalse(SessionArtifactGuard.isDeletableArtifact("/a/ws", "/a/ws", null))
        assertFalse(SessionArtifactGuard.isDeletableArtifact("/a", "/a/ws", null))
        assertFalse(SessionArtifactGuard.isDeletableArtifact("/", "/a/ws", null))
    }

    @Test
    fun systemAndTraversal_areRejected() {
        assertFalse(SessionArtifactGuard.isDeletableArtifact("/system/bin/x", "/a/ws", null))
        assertFalse(SessionArtifactGuard.isDeletableArtifact("/data/data/com.x/f", "/a/ws", null))
        assertNull(SessionArtifactGuard.normalize("/../etc/passwd"))
        assertEquals("/a/c", SessionArtifactGuard.normalize("/a/b/../c"))
    }

    @Test
    fun ownedRepoInterior_isSkipped() {
        assertFalse(
            SessionArtifactGuard.isDeletableArtifact(
                "/a/ws/.hulicode-session-repos/s1/file.txt",
                "/a/ws",
                "/a/ws/.hulicode-session-repos/s1"
            )
        )
    }
}
