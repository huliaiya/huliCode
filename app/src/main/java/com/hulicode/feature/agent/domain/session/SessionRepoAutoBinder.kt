package com.hulicode.feature.agent.domain.session

import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.shellQuote
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.model.REPO_BOUND_TOOL_NAME
import com.hulicode.feature.execution.domain.CommandEngine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 工具执行后的会话仓库自动绑定。
 *
 * 检测方式：在包含 `git` 的命令执行前记录会话目录内已有的 `.git` 目录，执行后重新扫描，
 * 只把「新增」的 `.git` 所在目录绑定到当前会话——比解析 `git clone` 命令行更稳，能覆盖
 * `git init`、`git clone`、脚本封装等写法，也不会把工作区里原本就存在的其他仓库误绑过来。
 * 已经绑定了有效 git 仓库的会话不覆盖（避免抢用户手动选择）。
 */
@Singleton
class SessionRepoAutoBinder @Inject constructor(
    private val commandEngine: CommandEngine,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase
) {
    private companion object {
        const val TAG = "SessionRepoAutoBinder"
        const val MAX_SCAN_DEPTH = 4
        val GIT_COMMAND = Regex("(^|[\\s;&|(`])git([\\s;&|)`]|$)")
    }

    fun mightChangeRepo(command: String): Boolean = GIT_COMMAND.containsMatchIn(command)

    /** 扫描 [root] 下深度受限的全部 git 仓库工作树根目录（`find -name .git`）。 */
    suspend fun snapshotRepos(root: String): Set<String> {
        val cleanRoot = root.trimEnd('/')
        if (cleanRoot.isBlank()) return emptySet()
        val cmd = "find ${shellQuote(cleanRoot)} -maxdepth $MAX_SCAN_DEPTH -name .git -type d 2>/dev/null"
        val output = runCatching { commandEngine.runCommandSync(cmd, cleanRoot, 15_000) }.getOrDefault("")
        return output.lineSequence()
            .map { it.trim().removeSuffix("\r") }
            .filter { it.isNotBlank() }
            .map { it.removeSuffix("/.git").ifBlank { cleanRoot } }
            .toSet()
    }

    /** 命令执行后调用：发现新增的 `.git` 目录就绑定到当前会话，并在对话里写一条轻提示。 */
    suspend fun afterCommand(sessionId: String?, root: String, before: Set<String>) {
        if (sessionId.isNullOrBlank() || root.isBlank()) return
        val session = runCatching { sessionUseCase.getSessionById(sessionId) }.getOrNull() ?: return
        val current = session.repoPath?.trimEnd('/')
        if (!current.isNullOrBlank() && isGitWorkTree(current)) return
        val added = snapshotRepos(root).filter { it !in before }
            .sortedBy { it.length }
            .firstOrNull { it != current } ?: return
        val withinSession = added.startsWith(root.trimEnd('/') + "/") || added == root.trimEnd('/')
        if (!withinSession) return
        val owned = added.contains("/.hulicode-session-repos/") || added.contains(".hulicode-session-repos/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)}")
        runCatching {
            sessionUseCase.updateRepoBinding(sessionId, added, ownedBySession = owned)
            val name = added.substringAfterLast('/').ifBlank { added }
            messagePersistenceUseCase.persist(
                sessionId = sessionId,
                role = MessageRole.TOOL,
                content = "已绑定仓库 $name",
                toolName = REPO_BOUND_TOOL_NAME
            )
            FileLogger.i(TAG, "AI 工具在会话 $sessionId 中新建仓库并自动绑定: $added")
        }.onFailure { FileLogger.w(TAG, "AI 新建仓库自动绑定失败: ${it.message}", it) }
    }

    private suspend fun isGitWorkTree(path: String): Boolean = runCatching {
        commandEngine.runCommandSync("git rev-parse --is-inside-work-tree", path, 10_000).trim() == "true"
    }.getOrElse { false }
}
