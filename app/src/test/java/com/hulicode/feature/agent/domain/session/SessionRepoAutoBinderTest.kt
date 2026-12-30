package com.hulicode.feature.agent.domain.session

import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.execution.domain.CommandEngine
import com.hulicode.feature.execution.domain.CommandResult
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新仓库检测回归：本地容器把宿主工作区绑到 /root/workspace，扫描必须用相对路径
 * `find .` 并把结果映射回宿主路径。检测到 AI 新建/克隆的仓库只提示、
 * 不再自动绑定——绑定必须经用户同意（Git 页手动选择或强确认）。
 */
class SessionRepoAutoBinderTest {

    private val hostRoot = "/data/user/0/com.hulicode/files/projects/ws"

    private fun session(id: String, repoPath: String? = null, parentId: String? = null) =
        ChatSession(
            id = id, title = "t", createdAt = 0, updatedAt = 0,
            workspacePath = hostRoot, repoPath = repoPath, parentId = parentId
        )

    private fun binder(
        engine: CommandEngine,
        sessions: Map<String, ChatSession>,
        sessionUseCase: SessionUseCase = mockk()
    ): Pair<SessionRepoAutoBinder, SessionUseCase> {
        coEvery { sessionUseCase.getSessionById(any()) } answers { sessions[firstArg()] }
        coEvery { sessionUseCase.updateRepoBinding(any(), any(), any()) } just Runs
        coEvery { sessionUseCase.updateExtraRepoPaths(any(), any()) } just Runs
        val messages = mockk<MessagePersistenceUseCase>(relaxed = true)
        return SessionRepoAutoBinder(engine, sessionUseCase, messages) to sessionUseCase
    }

    /** engine mock：快照输出按队列返回；工作树校验恒 true；初始提交探测视为已有提交。 */
    private fun engineWithSnapshots(vararg snapshots: String): CommandEngine {
        val engine = mockk<CommandEngine>()
        val queue = ArrayDeque(snapshots.toList())
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            CommandResult(if (queue.size > 1) queue.removeFirst() else queue.firstOrNull().orEmpty(), 0)
        }
        coEvery { engine.runCommandSync(any(), any(), any()) } answers {
            val cmd = firstArg<String>()
            when {
                "--verify HEAD" in cmd -> "abc123"
                "--is-inside-work-tree" in cmd ->
                    if ("/tmp/" in cmd) "true\n/tmp/repo/.git" else "true\n.git"
                else -> ""
            }
        }
        return engine
    }

    @Test
    fun `工作区内克隆只提示不自动绑定`() = runTest {
        val engine = engineWithSnapshots("./old/.git\n", "./old/.git\n./newrepo/.git\n")
        val (binder, useCase) = binder(engine, mapOf("s1" to session("s1")))
        val before = binder.snapshotRepos(hostRoot)
        assertEquals(setOf("$hostRoot/old"), before)
        val outcome = binder.afterCommand("s1", hostRoot, before)
        assertEquals(SessionRepoAutoBinder.Outcome.SWITCH_PROMPT, outcome)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
        coVerify(exactly = 0) { useCase.updateExtraRepoPaths(any(), any()) }
    }

    @Test
    fun `已绑有效仓库时新仓库不加附加绑定只提示`() = runTest {
        val engine = engineWithSnapshots("./old/.git\n./newrepo/.git\n")
        val (binder, useCase) = binder(
            engine, mapOf("s1" to session("s1", repoPath = "$hostRoot/old"))
        )
        val outcome = binder.afterCommand("s1", hostRoot, setOf("$hostRoot/old"))
        assertEquals(SessionRepoAutoBinder.Outcome.SWITCH_PROMPT, outcome)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
    }

    @Test
    fun `克隆到 tmp 只提示不自动绑定`() = runTest {
        val engine = engineWithSnapshots("/tmp/repo/.git\n")
        val (binder, useCase) = binder(engine, mapOf("s1" to session("s1")))
        val outcome = binder.afterCommand("s1", hostRoot, emptySet())
        assertEquals(SessionRepoAutoBinder.Outcome.SWITCH_PROMPT, outcome)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
    }

    @Test
    fun `子代理会话克隆只提示不自动绑定`() = runTest {
        val engine = engineWithSnapshots("./newrepo/.git\n")
        val (binder, useCase) = binder(
            engine,
            mapOf(
                "s1" to session("s1"),
                "s2" to session("s2", parentId = "s1")
            )
        )
        val outcome = binder.afterCommand("s2", hostRoot, emptySet())
        assertEquals(SessionRepoAutoBinder.Outcome.SWITCH_PROMPT, outcome)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
    }

    @Test
    fun `terminal pending 克隆未完成时保留 完成后只提示一次不绑定`() = runTest {
        // 快照序列：checkPending 第一次无新仓库，第二次出现新仓库只提示，第三次不重复提示。
        val engine = engineWithSnapshots("./old/.git\n", "./old/.git\n./newrepo/.git\n")
        val (binder, useCase) = binder(engine, mapOf("s1" to session("s1")))
        binder.registerPending("s1", hostRoot, setOf("$hostRoot/old"), "term-1")
        binder.checkPending("s1", "term-1", finished = false)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
        binder.checkPending("s1", "term-1", finished = false)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
        binder.checkPending("s1", "term-1", finished = true)
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
    }

    @Test
    fun `打开 Git 页不自动绑定唯一仓库`() = runTest {
        val engine = engineWithSnapshots("./only/.git\n/tmp/other/.git\n")
        val (binder, useCase) = binder(engine, mapOf("s1" to session("s1")))
        assertNull(binder.bindExistingIfUnique("s1", hostRoot))
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
    }

    @Test
    fun `快照扫描失败返回未知且不误绑原有仓库`() = runTest {
        val engine = mockk<CommandEngine>()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } throws
            RuntimeException("engine down")
        coEvery { engine.runCommandSync(any(), any(), any()) } returns "true\n.git"
        val (binder, useCase) = binder(engine, mapOf("s1" to session("s1")))
        // 失败快照为 null（未知），不是空集；不进缓存毒化后续扫描。
        assertNull(binder.snapshotRepos(hostRoot))
        assertNull(binder.snapshotRepos(hostRoot))
        // before 未知时 afterCommand 放弃绑定，不把原有仓库误判新增。
        assertEquals(
            SessionRepoAutoBinder.Outcome.NO_CHANGE,
            binder.afterCommand("s1", hostRoot, null)
        )
        coVerify(exactly = 0) { useCase.updateRepoBinding(any(), any(), any()) }
    }

    @Test
    fun `并行快照脚本每路输出独立临时文件不交错`() {
        val script = RepoAutoBindScan.snapshotScript(
            listOf("find . -name .git", "find /tmp -name .git", "find ~ -name .git")
        )
        assertTrue(script.contains("mktemp -d"))
        assertTrue(script.contains(">/tmp") || script.contains(">$d/0"))
        assertTrue(script.contains("$d/0") && script.contains("$d/1") && script.contains("$d/2"))
        assertTrue(script.contains("wait; cat"))
    }

    @Test
    fun `初始提交预检 fail-closed`() {
        // 干净扫描（退出码 0、未截断、无危险键）才放行初始提交。
        assertTrue(
            RepoAutoBindScan.isConfigScanClean(
                0, false, "local\tremote.origin.url=https://github.com/a/b.git\n"
            )
        )
        // 危险键、非零退出、超时（退出码 null）、输出截断一律不干净。
        org.junit.Assert.assertFalse(
            RepoAutoBindScan.isConfigScanClean(
                0, false, "local\tfilter.evil.clean=evil %f\n"
            )
        )
        org.junit.Assert.assertFalse(
            RepoAutoBindScan.isConfigScanClean(1, false, "")
        )
        org.junit.Assert.assertFalse(
            RepoAutoBindScan.isConfigScanClean(null, false, "")
        )
        org.junit.Assert.assertFalse(
            RepoAutoBindScan.isConfigScanClean(0, true, "")
        )
    }

    @Test
    fun `pending 过期与跨会话归因收紧`() {
        assertTrue(RepoAutoBindScan.isPendingExpired(0L, 31L * 60 * 1000, 30L * 60 * 1000))
        org.junit.Assert.assertFalse(
            RepoAutoBindScan.isPendingExpired(0L, 29L * 60 * 1000, 30L * 60 * 1000)
        )
        // 工作区内新增优先，只认工作区内。
        assertEquals(
            listOf("$hostRoot/a"),
            RepoAutoBindScan.attributeAdded(listOf("$hostRoot/a", "/tmp/b"), hostRoot)
        )
        // 工作区外单个新增可归因，多个无法归因不绑。
        assertEquals(
            listOf("/tmp/b"),
            RepoAutoBindScan.attributeAdded(listOf("/tmp/b"), hostRoot)
        )
        assertEquals(
            emptyList<String>(),
            RepoAutoBindScan.attributeAdded(listOf("/tmp/b", "/tmp/c"), hostRoot)
        )
    }
}
