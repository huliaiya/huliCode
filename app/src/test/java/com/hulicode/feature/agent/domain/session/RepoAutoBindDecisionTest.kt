package com.hulicode.feature.agent.domain.session

import org.junit.Assert.assertEquals
import org.junit.Test

/** 创建仓库自动绑定决策：未绑直接绑、已绑有效仓库只提示切换不覆盖、绑定失效重新绑。 */
class RepoAutoBindDecisionTest {

    @Test
    fun `未绑定时绑定新仓库`() {
        assertEquals(
            RepoAutoBindDecision.Action.BIND,
            RepoAutoBindDecision.decide(current = null, currentValid = false, added = "/ws/repo")
        )
        assertEquals(
            RepoAutoBindDecision.Action.BIND,
            RepoAutoBindDecision.decide(current = "", currentValid = false, added = "/ws/repo")
        )
    }

    @Test
    fun `已绑有效仓库时只提示切换不覆盖`() {
        assertEquals(
            RepoAutoBindDecision.Action.SWITCH_PROMPT,
            RepoAutoBindDecision.decide(current = "/ws/old", currentValid = true, added = "/ws/new")
        )
    }

    @Test
    fun `绑定已失效时绑定新仓库`() {
        assertEquals(
            RepoAutoBindDecision.Action.BIND,
            RepoAutoBindDecision.decide(current = "/ws/gone", currentValid = false, added = "/ws/new")
        )
    }

    @Test
    fun `克隆到 tmp 未绑定时绑定`() {
        assertEquals(
            RepoAutoBindDecision.Action.BIND,
            RepoAutoBindDecision.decide(current = null, currentValid = false, added = "/tmp/poke-pages-git")
        )
    }

    @Test
    fun `同一仓库或空路径忽略`() {
        assertEquals(
            RepoAutoBindDecision.Action.IGNORE,
            RepoAutoBindDecision.decide(current = "/ws/repo", currentValid = true, added = "/ws/repo")
        )
        assertEquals(
            RepoAutoBindDecision.Action.IGNORE,
            RepoAutoBindDecision.decide(current = null, currentValid = false, added = "")
        )
    }
}
