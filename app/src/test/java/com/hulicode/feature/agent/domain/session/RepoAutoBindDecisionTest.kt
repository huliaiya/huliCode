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

/** 扫描命令识别、相对输出解析与路径翻译（纯逻辑）。 */
class RepoAutoBindScanTest {

    @org.junit.Test
    fun `识别 git 与 gh 克隆命令`() {
        org.junit.Assert.assertTrue(RepoAutoBindScan.mightChangeRepo("git clone https://example.com/a/b.git"))
        org.junit.Assert.assertTrue(RepoAutoBindScan.mightChangeRepo("cd /tmp && git init repo"))
        org.junit.Assert.assertTrue(RepoAutoBindScan.mightChangeRepo("/usr/bin/git clone x"))
        org.junit.Assert.assertTrue(RepoAutoBindScan.mightChangeRepo("gh repo clone owner/repo"))
        org.junit.Assert.assertTrue(RepoAutoBindScan.mightChangeRepo("glab repo clone owner/repo"))
        org.junit.Assert.assertFalse(RepoAutoBindScan.mightChangeRepo("echo legit"))
        org.junit.Assert.assertFalse(RepoAutoBindScan.mightChangeRepo("cat github.md"))
        org.junit.Assert.assertFalse(RepoAutoBindScan.mightChangeRepo("ls -la"))
    }

    @org.junit.Test
    fun `相对扫描输出映射回工作区根`() {
        val root = "/data/user/0/com.hulicode/files/projects/ws"
        val parsed = RepoAutoBindScan.parseSnapshotOutput(
            "./.git\n./repo/.git\n./a/b/repo/.git\n/tmp/x/.git\n/root/y/.git\nfind: error\n",
            root
        )
        org.junit.Assert.assertEquals(
            setOf(root, "$root/repo", "$root/a/b/repo", "/tmp/x", "/root/y"),
            parsed
        )
    }

    @org.junit.Test
    fun `git -C 路径翻译`() {
        val root = "/data/ws"
        org.junit.Assert.assertEquals(".", RepoAutoBindScan.gitDashCPath(root, root))
        org.junit.Assert.assertEquals("repo", RepoAutoBindScan.gitDashCPath("$root/repo", root))
        org.junit.Assert.assertEquals("/tmp/repo", RepoAutoBindScan.gitDashCPath("/tmp/repo", root))
    }

    @org.junit.Test
    fun `工作树探测拒绝借父仓库的残缺目录`() {
        org.junit.Assert.assertTrue(RepoAutoBindScan.isWorkTreeProbe("true\n.git", "repo"))
        org.junit.Assert.assertTrue(RepoAutoBindScan.isWorkTreeProbe("true\n/tmp/repo/.git", "repo"))
        org.junit.Assert.assertTrue(
            RepoAutoBindScan.isWorkTreeProbe("true\n/ws/.git/worktrees/repo", "repo")
        )
        // 残缺克隆借父仓库：git-dir 指向父目录，必须拒绝
        org.junit.Assert.assertFalse(RepoAutoBindScan.isWorkTreeProbe("true\n../.git", "repo"))
        org.junit.Assert.assertFalse(RepoAutoBindScan.isWorkTreeProbe("true\n/data/ws/.git", "repo"))
        org.junit.Assert.assertFalse(RepoAutoBindScan.isWorkTreeProbe("false\n.git", "repo"))
        org.junit.Assert.assertFalse(RepoAutoBindScan.isWorkTreeProbe("", "repo"))
    }

    @org.junit.Test
    fun `候选排序工作区优先于 tmp 优先于家目录`() {
        val root = "/data/ws"
        val sorted = listOf("/root/repo", "/tmp/repo", "$root/repo")
            .sortedWith(RepoAutoBindScan.candidateComparator(root))
        org.junit.Assert.assertEquals(listOf("$root/repo", "/tmp/repo", "/root/repo"), sorted)
    }
}
