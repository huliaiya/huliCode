package com.hulicode.feature.agent.domain.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 一个对话绑定多个仓库：附加绑定列表的编解码与规范化。 */
class SessionRepoBindingsTest {

    @Test
    fun encode_decode_round_trip() {
        val paths = listOf("/ws/repo-a", "/ws/repo-b")
        assertEquals(paths, SessionRepoBindings.decode(SessionRepoBindings.encode(paths)))
        assertNull(SessionRepoBindings.encode(emptyList()))
        assertEquals(emptyList<String>(), SessionRepoBindings.decode(null))
        assertEquals(emptyList<String>(), SessionRepoBindings.decode("not-json"))
    }

    @Test
    fun normalize_dedupes_and_excludes_primary_and_root() {
        val clean = SessionRepoBindings.normalize(
            listOf("/ws/main/", "/ws/a", "/ws/a/", " /ws/b ", "", "/ws"),
            primaryRepoPath = "/ws/main",
            workspaceRoot = "/ws"
        )
        assertEquals(listOf("/ws/a", "/ws/b"), clean)
    }

    @Test
    fun normalize_caps_count() {
        val many = (1..40).map { "/ws/repo-$it" }
        assertEquals(
            SessionRepoBindings.MAX_EXTRA_REPOS,
            SessionRepoBindings.normalize(many).size
        )
    }

    @Test
    fun bound_paths_primary_first() {
        assertEquals(
            listOf("/ws/main", "/ws/a"),
            SessionRepoBindings.boundPaths("/ws/main", listOf("/ws/main", "/ws/a"))
        )
        assertEquals(
            listOf("/ws/a"),
            SessionRepoBindings.boundPaths(null, listOf("/ws/a"))
        )
    }
}
