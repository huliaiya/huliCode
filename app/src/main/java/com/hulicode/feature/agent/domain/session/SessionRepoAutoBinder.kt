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
 * 已经绑定了有效 git 仓库的会话不覆盖（避免抢用户手动选择），但会明确提示已创建新仓库、
 * 当前仍绑定旧仓库、可在 Git 页切换。绑定前校验目标确为 git 工作树，失败不假绑定并回报原因。
 * 空仓库（无提交且目录只有 .git）在已配置署名时自动写 README 并做初始提交。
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
        /** AI 常把仓库克隆到 /tmp（如 /tmp/poke-pages-git），一并扫描否则永不绑定。 */
        val EXTRA_SCAN_ROOTS = listOf("/tmp" to 2)
        val GIT_COMMAND = Regex("(^|[\\s;&|(`])git([\\s;&|)`]|$)")
    }

    fun mightChangeRepo(command: String): Boolean = GIT_COMMAND.containsMatchIn(command)

    /** 扫描 [root] 下深度受限的全部 git 仓库工作树根目录（`find -name .git`）。 */
    suspend fun snapshotRepos(root: String): Set<String> {
        val cleanRoot = root.trimEnd('/')
        if (cleanRoot.isBlank()) return emptySet()
        val roots = listOf(cleanRoot to MAX_SCAN_DEPTH) + EXTRA_SCAN_ROOTS.filter { it.first != cleanRoot }
        val cmd = roots.joinToString("; ") { (r, d) ->
            "find ${shellQuote(r)} -maxdepth $d -name .git -type d 2>/dev/null"
        }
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
        val current = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        // 优先会话目录内新增仓库，其次 /tmp 等额外扫描根（AI 克隆到 /tmp 也要绑定）。
        val cleanRoot = root.trimEnd('/')
        val added = snapshotRepos(root).filter { it !in before && it != current }
            .sortedWith(compareBy({ !(it == cleanRoot || it.startsWith("$cleanRoot/")) }, { it.length }))
            .firstOrNull() ?: return
        val currentValid = current != null && isGitWorkTree(current)
        when (RepoAutoBindDecision.decide(current, currentValid, added)) {
            RepoAutoBindDecision.Action.IGNORE -> return
            RepoAutoBindDecision.Action.SWITCH_PROMPT -> {
                val newName = added.substringAfterLast('/').ifBlank { added }
                val oldName = current!!.substringAfterLast('/').ifBlank { current }
                persistNote(sessionId, "已创建仓库 $newName，当前对话仍绑定 $oldName；如需切换请到 Git 页更换仓库")
                FileLogger.i(TAG, "会话 $sessionId 已绑定 $current，新建仓库 $added 未自动覆盖")
                return
            }
            RepoAutoBindDecision.Action.BIND -> Unit
        }
        if (!isGitWorkTree(added)) {
            persistNote(sessionId, "仓库自动绑定失败：$added 不是有效的 Git 工作树，未绑定")
            return
        }
        val owned = added.contains("/.hulicode-session-repos/") || added.contains(".hulicode-session-repos/${sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)}")
        runCatching {
            ensureInitialCommit(added)
            sessionUseCase.updateRepoBinding(sessionId, added, ownedBySession = owned)
            val name = added.substringAfterLast('/').ifBlank { added }
            persistNote(sessionId, "已绑定仓库 $name")
            FileLogger.i(TAG, "AI 工具在会话 $sessionId 中新建仓库并自动绑定: $added")
        }.onFailure {
            FileLogger.w(TAG, "AI 新建仓库自动绑定失败: ${it.message}", it)
            persistNote(sessionId, "仓库自动绑定失败：${it.message ?: "未知错误"}，未绑定")
        }
    }

    /**
     * 打开 Git 页时兜底：会话未绑（或绑定失效）且会话目录下恰好一个仓库时自动绑定。
     * 多个仓库不猜，避免绑错；返回绑定后的路径，未绑定返回 null。
     */
    suspend fun bindExistingIfUnique(sessionId: String?, root: String): String? {
        if (sessionId.isNullOrBlank() || root.isBlank()) return null
        val session = runCatching { sessionUseCase.getSessionById(sessionId) }.getOrNull() ?: return null
        val current = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (current != null && isGitWorkTree(current)) return current
        val cleanRoot = root.trimEnd('/')
        val inRoot = snapshotRepos(root).filter { it == cleanRoot || it.startsWith("$cleanRoot/") }
        // 嵌套仓库（仓库内的子克隆）不单独计数，只看最外层。
        val candidates = inRoot.filter { c -> inRoot.none { other -> other != c && c.startsWith("$other/") } }
        val only = candidates.singleOrNull() ?: return null
        if (!isGitWorkTree(only)) return null
        val owned = only.contains("/.hulicode-session-repos/")
        return runCatching {
            sessionUseCase.updateRepoBinding(sessionId, only, ownedBySession = owned)
            persistNote(sessionId, "已绑定仓库 ${only.substringAfterLast('/').ifBlank { only }}")
            FileLogger.i(TAG, "打开 Git 页自动绑定唯一仓库: session=$sessionId repo=$only")
            only
        }.getOrNull()
    }


    private suspend fun persistNote(sessionId: String, content: String) {
        runCatching {
            messagePersistenceUseCase.persist(
                sessionId = sessionId,
                role = MessageRole.TOOL,
                content = content,
                toolName = REPO_BOUND_TOOL_NAME
            )
        }.onFailure { FileLogger.w(TAG, "写入仓库绑定提示失败: ${it.message}", it) }
    }

    /** 空仓库初始化：无提交、目录只有 .git 且已配置署名时写 README 并初始提交；其余情况不动。 */
    private suspend fun ensureInitialCommit(path: String) {
        val hasCommit = runCatching {
            commandEngine.runCommandSync("git rev-parse --verify HEAD", path, 10_000).trim().isNotBlank()
        }.getOrDefault(false)
        if (hasCommit) return
        val entries = runCatching {
            commandEngine.runCommandSync("ls -A ${shellQuote(path)}", path, 10_000)
                .lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        }.getOrDefault(emptyList())
        if (entries.any { it != ".git" }) return
        val identity = runCatching {
            commandEngine.runCommandSync("git config user.name", path, 10_000).trim().isNotBlank() &&
                commandEngine.runCommandSync("git config user.email", path, 10_000).trim().isNotBlank()
        }.getOrDefault(false)
        if (!identity) return
        val name = path.substringAfterLast('/').ifBlank { "repo" }
        commandEngine.runCommandSync(
            "printf '# %s\n' ${shellQuote(name)} > README.md && git add README.md && git commit -m 'Initial commit'",
            path, 30_000
        )
    }

    private suspend fun isGitWorkTree(path: String): Boolean = runCatching {
        commandEngine.runCommandSync("git rev-parse --is-inside-work-tree", path, 10_000).trim() == "true"
    }.getOrElse { false }
}

/** 自动绑定决策（纯逻辑，供单测）：已绑有效仓库不覆盖、只提示切换；未绑/绑定失效则绑定新仓库。 */
internal object RepoAutoBindDecision {
    enum class Action { BIND, SWITCH_PROMPT, IGNORE }

    fun decide(current: String?, currentValid: Boolean, added: String): Action = when {
        added.isBlank() || added == current -> Action.IGNORE
        !current.isNullOrBlank() && currentValid -> Action.SWITCH_PROMPT
        else -> Action.BIND
    }
}
