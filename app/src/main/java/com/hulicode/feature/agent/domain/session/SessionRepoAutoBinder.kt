package com.hulicode.feature.agent.domain.session

import com.hulicode.core.security.GitCommandGuard
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.model.REPO_BOUND_TOOL_NAME
import com.hulicode.feature.execution.domain.CommandEngine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 工具执行后的新仓库检测（只提示、不绑定）与显式绑定入口。
 *
 * 检测方式：在包含 `git`（或 `gh`/`glab`）的命令执行前记录已有的 `.git`，执行后重新扫描，
 * 只认「新增」的 `.git` 所在目录——比解析 `git clone` 命令行更稳，能覆盖
 * `git init`、`git clone`、脚本封装等写法，也不会把工作区里原本就存在的其他仓库误报。
 * 此前检测到就自动绑定（已绑主仓库时自动加附加绑定），用户没同意绑定关系就变了；
 * 现只写一条「未自动绑定」轻提示，绑定只能由用户在 Git 页手动选择，
 * 或 AI 经 appControl set_session_repo 发起并通过逐次强确认。
 * 显式绑定前校验目标确为 git 工作树，失败不假绑定并回报原因。
 *
 * 路径口径（本类最容易踩的坑）：本地容器把宿主工作区目录绑定到容器内 `/root/workspace`，
 * 命令的 cwd 靠绑定翻译，但命令参数里的宿主路径（如 `/data/user/0/.../files/projects/x`）
 * 在容器内并不存在。因此扫描工作区必须用相对路径 `find .`（cwd 即工作区根），再把相对结果
 * 映射回宿主根路径保存；`/tmp`、`~` 是容器/远程都真实存在的绝对路径，可直接扫。
 * 校验仓库同理用 `git -C <相对或绝对路径>`，不能把宿主路径塞进命令参数。
 * 远程 SSH 下工作区路径本身是远程真实路径，相对扫描同样成立。
 */
@Singleton
class SessionRepoAutoBinder @Inject constructor(
    private val commandEngine: CommandEngine,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase
) {
    private companion object {
        const val TAG = "SessionRepoAutoBinder"

        /** pending 克隆检测的存活上限：过期即放弃，防陈旧登记把日后无关
         *  新仓库误绑到旧会话（克隆再慢也不应超过半小时无 read/close）。 */
        const val PENDING_TTL_MS = 30L * 60 * 1000
    }

    /** 一次命令后检测的结果；terminal 的 pending 检测据此决定是否继续等待克隆完成。
     *  BOUND 为历史值，现不再自动绑定、不会返回，保留防外部引用断裂。 */
    enum class Outcome { BOUND, SWITCH_PROMPT, FAILED, NO_CHANGE }

    /**
     * 显式绑定/解绑/查询的结果（appControl 会话仓库绑定用）。
     * [sessionId] 为归根后的根会话 id；[previousRepoPath] 为本次操作前的绑定
     * （查询时无变更，等于当前 [repoPath]）；[ownedBySession] 表示仓库是否为
     * 该根会话的专属目录（删除会话时据此清理）；[sharedCount] 为其他根会话中
     * 绑定同一仓库的数量，未绑定时为 0；[workspacePath]、[title] 为根会话的
     * 工作区路径与标题。
     */
    data class ExplicitRepoBinding(
        val sessionId: String,
        val previousRepoPath: String?,
        val repoPath: String?,
        val ownedBySession: Boolean,
        val sharedCount: Int,
        val workspacePath: String,
        val title: String,
        /** 附加绑定的仓库路径（主仓库 [repoPath] 之外，一个对话可绑定多个仓库）。 */
        val extraRepoPaths: List<String> = emptyList()
    )

    /** terminal 里已发出、但克隆可能尚未完成的 git 命令，等待后续 read/close 时再检测。 */
    private data class PendingCheck(
        val sessionId: String,
        val root: String,
        val before: Set<String>,
        val tabId: String,
        val createdAtMs: Long = System.currentTimeMillis()
    )

    private val pendingLock = Any()
    private val pendingChecks = mutableListOf<PendingCheck>(); private fun pruneExpiredPendingLocked() { val nowMs = System.currentTimeMillis(); pendingChecks.removeAll { RepoAutoBindScan.isPendingExpired(it.createdAtMs, nowMs, PENDING_TTL_MS) } }

    fun mightChangeRepo(command: String): Boolean = RepoAutoBindScan.mightChangeRepo(command)

    /**
     * 扫描 [root]（会话工作区）及 `/tmp`、`~` 下深度受限的全部 git 仓库工作树根目录。
     * 工作区内返回以 [root] 为前缀的路径（本地为宿主路径，与手动绑定口径一致），
     * `/tmp`、`~` 下返回容器/远程绝对路径。
     */
    /** before 快照短缓存：连续 git 命令不必每条都全量双扫描等待。 */
    @Volatile
    private var snapshotCache: Triple<String, Long, Set<String>>? = null

    /**
     * 扫描快照；扫描失败（引擎异常/超时/输出截断）返回 null 表示
     * 「未知」，调用方必须放弃本次自动绑定——此前失败返回空集并缓存，
     * before 为空时 after 会把原本就存在的仓库误判为新增而误绑，
     * 失败空集进缓存还会毒化后续连续命令的 before 快照。
     */
    suspend fun snapshotRepos(root: String, fresh: Boolean = false): Set<String>? {
        val cleanRoot = root.trimEnd('/')
        if (!fresh) {
            snapshotCache?.let { (cachedRoot, atMs, repos) ->
                if (cachedRoot == cleanRoot &&
                    System.currentTimeMillis() - atMs < RepoAutoBindScan.SNAPSHOT_CACHE_TTL_MS
                ) return repos
            }
        }
        val commands = mutableListOf<String>()
        if (cleanRoot.isNotBlank()) {
            commands += RepoAutoBindScan.findCommand(".", RepoAutoBindScan.WORKSPACE_MAX_DEPTH)
        }
        if (cleanRoot != "/tmp") {
            commands += RepoAutoBindScan.findCommand("/tmp", RepoAutoBindScan.TMP_MAX_DEPTH)
        }
        commands += RepoAutoBindScan.findCommand("~", RepoAutoBindScan.HOME_MAX_DEPTH)
        val result = runCatching {
            commandEngine.runCommandSyncUnbounded(
                RepoAutoBindScan.snapshotScript(commands),
                cleanRoot.ifBlank { null },
                10_000
            )
        }.getOrElse {
            FileLogger.w(TAG, "仓库快照扫描失败，放弃本次自动绑定检测: ${it.message}")
            return null
        }
        if (result.outputTruncated) {
            FileLogger.w(TAG, "仓库快照扫描输出截断，放弃本次自动绑定检测")
            return null
        }
        return RepoAutoBindScan.parseSnapshotOutput(result.output, cleanRoot).also {
            snapshotCache = Triple(cleanRoot, System.currentTimeMillis(), it)
        }
    }

    /**
     * 命令执行后调用：发现新增的 `.git` 目录只在对话里写一条轻提示，
     * **不再自动绑定**——此前 AI 一克隆/`git init` 就把仓库绑到会话
     * （已绑主仓库时还自动加附加绑定），用户没同意绑定关系就变了。
     * 绑定只能由用户在 Git 页手动选择，或 AI 经 appControl
     * set_session_repo 发起并通过逐次强确认。
     */
    suspend fun afterCommand(sessionId: String?, root: String, before: Set<String>?): Outcome {
        if (sessionId.isNullOrBlank()) return Outcome.NO_CHANGE
        // before 快照未知（扫描失败）时无法区分新增与原有，放弃检测防误报。
        if (before == null) return Outcome.NO_CHANGE
        val session = resolveRootSession(sessionId) ?: return Outcome.NO_CHANGE
        val current = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        val cleanRoot = root.trimEnd('/')
        val discovered = (snapshotRepos(root, fresh = true) ?: return Outcome.NO_CHANGE)
            .filter { it !in before && it != current && it !in session.extraRepoPaths }
        // 跨会话归因收紧：工作区外是多会话共享扫描面，只认工作区内新增，
        // 工作区外仅单个新增时归因本会话（与此前口径一致，只是不再绑定）。
        val added = RepoAutoBindScan.attributeAdded(discovered, cleanRoot)
            .sortedWith(RepoAutoBindScan.candidateComparator(cleanRoot))
        if (added.isEmpty()) return Outcome.NO_CHANGE
        val valid = added.filter { isGitWorkTree(it, cleanRoot) }
        if (valid.isEmpty()) return Outcome.NO_CHANGE
        val names = valid.joinToString("、") { it.substringAfterLast('/').ifBlank { it } }
        persistNote(
            session.id,
            "检测到新仓库 $names，未自动绑定。需要绑定时请在 Git 页手动选择，" +
                "或让 AI 发起绑定并由你确认。"
        )
        FileLogger.i(TAG, "检测到 AI 新建/克隆仓库，未自动绑定: $valid")
        return Outcome.SWITCH_PROMPT
    }

    /**
     * terminal 的 start/send 发出 git 命令后登记待检测项：克隆常超过工具的输出捕获窗口，
     * 当场检测不到新增仓库时，靠后续 read/close 触发 [checkPending] 再绑。
     */
    fun registerPending(sessionId: String?, root: String, before: Set<String>?, tabId: String) {
        // before 未知时不登记：日后检测会把原有仓库误判新增误绑。
        if (sessionId.isNullOrBlank() || tabId.isBlank() || before == null) return
        synchronized(pendingLock) {
            pruneExpiredPendingLocked()
            pendingChecks.removeAll { it.sessionId == sessionId && it.tabId == tabId }
            pendingChecks += PendingCheck(sessionId, root, before, tabId)
            // 防泄漏：只保留最近若干条，旧的未完成检测直接放弃（Git 页兜底仍在）。
            while (pendingChecks.size > 16) pendingChecks.removeAt(0)
        }
    }

    /**
     * 检测该会话/标签登记的待绑定克隆。[finished] 为 true（标签已结束/关闭）时
     * 无论是否发现新仓库都清除登记，避免日后无关的新仓库被误绑到这个会话。
     */
    suspend fun checkPending(sessionId: String?, tabId: String?, finished: Boolean) {
        if (sessionId.isNullOrBlank()) return
        val due = synchronized(pendingLock) {
            pruneExpiredPendingLocked()
            pendingChecks.filter { it.sessionId == sessionId && (tabId == null || it.tabId == tabId) }
        }
        for (pending in due) {
            val outcome = runCatchingCancellable {
                afterCommand(pending.sessionId, pending.root, pending.before)
            }.getOrElse {
                FileLogger.w(TAG, "terminal 克隆自动绑定检测失败: ${it.message}", it)
                Outcome.FAILED
            }
            if (finished || outcome != Outcome.NO_CHANGE) {
                synchronized(pendingLock) { pendingChecks.remove(pending) }
            }
        }
    }

    /**
     * 打开 Git 页时查询当前绑定：只回读已绑定的有效主仓库，
     * **不再自动绑定唯一仓库**——绑定必须由用户在 Git 页手动选择，
     * 没经同意不改变绑定关系。未绑定/绑定失效返回 null，页面走
     * 未绑定空状态由用户选择。
     */
    suspend fun bindExistingIfUnique(sessionId: String?, root: String): String? {
        if (sessionId.isNullOrBlank() || root.isBlank()) return null
        val session = resolveRootSession(sessionId) ?: return null
        val current = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: return null
        return if (isGitWorkTree(current, root.trimEnd('/'))) current else null
    }

    /**
     * 查询会话当前仓库绑定（沿 parentId 归根会话）；会话不存在返回 null。
     * 无变更，[ExplicitRepoBinding.previousRepoPath] 等于当前绑定。
     */
    suspend fun sessionRepoInfo(sessionId: String): ExplicitRepoBinding? {
        if (sessionId.isBlank()) return null
        val session = resolveRootSession(sessionId) ?: return null
        val current = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        return explicitBinding(session, previousRepoPath = current)
    }

    /**
     * 显式把已有仓库绑定到会话（沿 parentId 归根会话），供 appControl 调用。
     * [rawPath] 先经 [RepoAutoBindScan.normalizeExplicitRepoPath] 归一化到
     * [workspaceRoot] 口径，再校验确为 git 工作树根；路径非法或不是仓库根时
     * 抛 [IllegalArgumentException]（中文说明），不落库。与当前绑定相同则
     * 幂等（属主标记也一致时不重复写库）。落库后回读校验，实际绑定与目标
     * 不一致抛 [IllegalStateException]。
     */
    suspend fun bindExplicitRepo(
        sessionId: String,
        rawPath: String,
        workspaceRoot: String
    ): ExplicitRepoBinding {
        if (sessionId.isBlank()) {
            throw IllegalArgumentException("会话 id 不能为空，无法绑定仓库")
        }
        val session = resolveRootSession(sessionId)
            ?: throw IllegalArgumentException("会话不存在，无法绑定仓库：$sessionId")
        val previous = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        val normalized = RepoAutoBindScan.normalizeExplicitRepoPath(rawPath, workspaceRoot)
            ?: throw IllegalArgumentException(
                "仓库路径不合法，未绑定：请传已克隆仓库的根目录路径" +
                    "（工作区相对路径、家目录下 workspace 路径或绝对路径），" +
                    "不要传仓库 URL 或包含 .. 的路径"
            )
        val cleanRoot = workspaceRoot.trim().trimEnd('/')
        if (!isGitWorkTree(normalized, cleanRoot)) {
            throw IllegalArgumentException(
                "目标目录不是 Git 工作树根目录，未绑定：$normalized。" +
                    "请传仓库根目录（包含 .git 的目录）；如尚未克隆，请先克隆再绑定"
            )
        }
        val owned = RepoAutoBindScan.isOwnedSessionRepoPath(normalized, workspaceRoot, session.id)
        val ownedAlready = session.repoOwnerSessionId == session.id
        if (previous != normalized || ownedAlready != owned) {
            sessionUseCase.updateRepoBinding(session.id, normalized, ownedBySession = owned)
            // 一个对话可绑定多个仓库：切换主仓库时旧主仓库降为附加绑定，不丢绑定关系；
            // 新主仓库若原本是附加绑定则从附加列表移除。
            val extras = (session.extraRepoPaths +
                listOfNotNull(previous?.takeIf { it != normalized }))
                .filter { it != normalized }.distinct()
            sessionUseCase.updateExtraRepoPaths(session.id, extras)
        }
        val reread = sessionUseCase.getSessionById(session.id)
            ?: throw IllegalStateException("仓库绑定后回读会话失败：${session.id}")
        val actual = reread.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (actual != normalized || (reread.repoOwnerSessionId == session.id) != owned) {
            throw IllegalStateException(
                "仓库绑定落库校验失败：期望 $normalized，实际 ${actual ?: "未绑定"}"
            )
        }
        FileLogger.i(TAG, "显式绑定仓库: session=${session.id} repo=$normalized owned=$owned")
        return explicitBinding(reread, previousRepoPath = previous)
    }

    /**
     * 显式解绑会话仓库（沿 parentId 归根会话）：只解除绑定，不删除仓库文件。
     * 会话不存在抛 [IllegalArgumentException]；落库后回读校验，仍有绑定
     * 抛 [IllegalStateException]。未绑定时重复解绑幂等。
     */
    suspend fun unbindExplicitRepo(sessionId: String): ExplicitRepoBinding {
        if (sessionId.isBlank()) {
            throw IllegalArgumentException("会话 id 不能为空，无法解绑仓库")
        }
        val session = resolveRootSession(sessionId)
            ?: throw IllegalArgumentException("会话不存在，无法解绑仓库：$sessionId")
        val previous = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        sessionUseCase.updateRepoBinding(session.id, null)
        sessionUseCase.updateExtraRepoPaths(session.id, emptyList())
        val reread = sessionUseCase.getSessionById(session.id)
            ?: throw IllegalStateException("仓库解绑后回读会话失败：${session.id}")
        val actual = reread.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (actual != null || reread.extraRepoPaths.isNotEmpty()) {
            throw IllegalStateException("仓库解绑落库校验失败：实际仍绑定 $actual")
        }
        FileLogger.i(TAG, "显式解绑仓库: session=${session.id} previous=$previous")
        return explicitBinding(reread, previousRepoPath = previous)
    }

    /** 组装 [ExplicitRepoBinding]：共享数现查，未绑定为 0；属主以 repoOwnerSessionId 为准。 */
    private suspend fun explicitBinding(
        session: ChatSession,
        previousRepoPath: String?
    ): ExplicitRepoBinding {
        val repoPath = session.repoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }
        return ExplicitRepoBinding(
            sessionId = session.id,
            previousRepoPath = previousRepoPath,
            repoPath = repoPath,
            ownedBySession = session.repoOwnerSessionId == session.id,
            sharedCount = if (repoPath == null) {
                0
            } else {
                sessionUseCase.countSessionsSharingRepo(repoPath, session.id)
            },
            workspacePath = session.workspacePath,
            title = session.title,
            extraRepoPaths = session.extraRepoPaths
        )
    }

    /** 沿 parentId 找到根会话（子代理克隆归根会话）；找不到/成环时回退原会话。 */
    private suspend fun resolveRootSession(sessionId: String): ChatSession? {
        var session = runCatchingCancellable { sessionUseCase.getSessionById(sessionId) }.getOrNull() ?: return null
        val seen = mutableSetOf(session.id)
        repeat(8) {
            val parentId = session.parentId?.takeIf { it.isNotBlank() && it !in seen } ?: return session
            val parent = runCatchingCancellable { sessionUseCase.getSessionById(parentId) }.getOrNull() ?: return session
            seen += parent.id
            session = parent
        }
        return session
    }

    private suspend fun persistNote(sessionId: String, content: String) {
        runCatchingCancellable {
            messagePersistenceUseCase.persist(
                sessionId = sessionId,
                role = MessageRole.TOOL,
                content = content,
                toolName = REPO_BOUND_TOOL_NAME
            )
        }.onFailure { FileLogger.w(TAG, "写入仓库绑定提示失败: ${it.message}", it) }
    }

    /**
     * [path] 是否为 git 工作树根。优先 `git -C <翻译后路径>`（工作区内用相对路径、
     * `/tmp`/`~` 用绝对路径），失败再用「把 path 本身绑为工作区」的方式兜底
     * （手动绑定了其他宿主工作区目录时，绝对宿主路径在容器内不存在，只能靠绑定）。
     * 同时核对 `--git-dir` 不是父仓库的，避免残缺克隆目录借父仓库蒙混过关。
     */
    private suspend fun isGitWorkTree(path: String, root: String): Boolean {
        val dashC = RepoAutoBindScan.gitDashCPath(path, root)
        val viaDashC = runCatching {
            commandEngine.runCommandSync(
                GitCommandGuard.command(
                    listOf("rev-parse", "--is-inside-work-tree", "--git-dir"), dashC = dashC
                ),
                root.ifBlank { null }, 10_000
            )
        }.getOrDefault("")
        val expectedName = path.trimEnd('/').substringAfterLast('/')
        if (RepoAutoBindScan.isWorkTreeProbe(viaDashC, expectedName)) return true
        if (dashC == path && root.isBlank()) return false
        val viaBinding = runCatching {
            commandEngine.runCommandSync(
                GitCommandGuard.command(listOf("rev-parse", "--is-inside-work-tree", "--git-dir")),
                path, 10_000
            )
        }.getOrDefault("")
        return RepoAutoBindScan.isWorkTreeProbe(viaBinding, expectedName)
    }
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

/** 扫描命令构造与输出解析（纯逻辑，供单测）。 */
internal object RepoAutoBindScan {
    /** 工作区内 `find .` 的最大深度：仓库目录最深在根下 4 层（`.git` 在第 5 层）。 */
    const val WORKSPACE_MAX_DEPTH = 5
    const val TMP_MAX_DEPTH = 3
    const val HOME_MAX_DEPTH = 3

    /** before 快照缓存有效期：只省连续命令的重复扫描，after 检测强制 fresh。 */
    const val SNAPSHOT_CACHE_TTL_MS = 1_500L

    /** pending 登记是否已过期（纯逻辑，供单测）。 */
    fun isPendingExpired(createdAtMs: Long, nowMs: Long, ttlMs: Long): Boolean =
        nowMs - createdAtMs > ttlMs

    /**
     * 初始提交前 config 预检是否干净（纯逻辑，供单测）：fail-closed
     * ——退出码非 0（含超时/异常的 null）、输出截断、或扫到危险
     * 命令键都算不干净，调用方跳过初始提交。
     */
    fun isConfigScanClean(
        exitCode: Int?,
        outputTruncated: Boolean,
        output: String
    ): Boolean =
        exitCode == 0 && !outputTruncated &&
            GitCommandGuard.dangerousConfigKeys(output).isEmpty()

    /**
     * 新增仓库归因（纯逻辑，供单测）：工作区内新增优先且只认工作区内；
     * 工作区外（共享扫描面）仅单个新增时归因本会话，多个无法区分来源
     * 一律不归因，防跨会话误绑。
     */
    fun attributeAdded(discovered: List<String>, root: String): List<String> {
        val cleanRoot = root.trimEnd('/')
        val inRoot = discovered.filter {
            cleanRoot.isNotBlank() && (it == cleanRoot || it.startsWith("$cleanRoot/"))
        }
        if (inRoot.isNotEmpty()) return inRoot
        return if (discovered.size == 1) discovered else emptyList()
    }

    /**
     * 命令是否可能新建仓库：`git`/`gh`/`glab` 作为独立词出现（含 `/usr/bin/git` 这类
     * 路径限定写法、`gh repo clone`）。`legit`、`github` 之类不命中。
     */
    private val GIT_COMMAND =
        Regex("""(^|[\s;&|(`])(?:[A-Za-z0-9_.\-/]*/)?(?:git|gh|glab)(?=[\s;&|)`]|$)""")

    fun mightChangeRepo(command: String): Boolean = GIT_COMMAND.containsMatchIn(command)

    /** 扫描 [start] 下 `.git`（目录或 worktree 的文件形式），剪掉依赖/缓存大目录与 `.git` 内部。 */
    fun findCommand(start: String, maxDepth: Int): String =
        "find $start -maxdepth $maxDepth " +
            "\\( -name node_modules -o -name .gradle -o -name .next -o -name .cache " +
            "-o -name .npm -o -name .hulicode \\) -prune " +
            "-o -name .git -print -prune 2>/dev/null"

    /**
     * 三路 find 并行扫描脚本（纯逻辑，供单测）：每路输出重定向到独立
     * 临时文件，wait 后顺序 cat——此前三路共用同一 stdout 并行写，
     * 输出行可交错拼坏路径，解析丢弃后把原有仓库误判新增。
     * mktemp 不可用时退化为串行执行（仍正确，只是慢）。
     */
    fun snapshotScript(commands: List<String>): String {
        if (commands.size <= 1) return commands.firstOrNull().orEmpty()
        val parallel = commands.mapIndexed { index, command ->
            "( $command ) >\$d/$index 2>/dev/null &"
        }.joinToString(" ")
        val cat = commands.indices.joinToString(" ") { "\$d/$it" }
        return "d=\$(mktemp -d 2>/dev/null); " +
            "if [ -n \"\$d\" ]; then $parallel wait; cat $cat 2>/dev/null; rm -rf \"\$d\"; " +
            "else ${commands.joinToString("; ")}; fi"
    }

    /**
     * 解析 find 输出为仓库根路径集合：`./x/.git` 映射回 [root]/x（本地宿主路径口径），
     * `/tmp/.../.git`、家目录绝对路径原样保留；非 `.git` 结尾的行（错误文本等）忽略。
     */
    fun parseSnapshotOutput(output: String, root: String): Set<String> {
        val cleanRoot = root.trimEnd('/')
        return output.lineSequence()
            .map { it.trim().removeSuffix("\r") }
            .filter { it.endsWith("/.git") || it == "./.git" }
            .map { line ->
                val dir = line.removeSuffix("/.git")
                when {
                    dir == "." || dir.isBlank() -> cleanRoot
                    dir.startsWith("./") ->
                        if (cleanRoot.isBlank()) dir.removePrefix("./") else "$cleanRoot/${dir.removePrefix("./")}"
                    else -> dir
                }
            }
            .filter { it.isNotBlank() }
            .toSet()
    }

    /** 新增候选排序：工作区内优先，其次 `/tmp`，再其它（家目录等）；同组短路径优先。 */
    fun candidateComparator(root: String): Comparator<String> = compareBy(
        { path: String ->
            when {
                root.isNotBlank() && (path == root || path.startsWith("$root/")) -> 0
                path == "/tmp" || path.startsWith("/tmp/") -> 1
                else -> 2
            }
        },
        { it.length }
    )

    /**
     * 把仓库路径翻译成可塞进命令参数的 `git -C` 路径：工作区内用相对路径
     * （本地宿主绝对路径在容器内不存在），工作区外（`/tmp`、家目录、远程路径）用绝对路径。
     */
    fun gitDashCPath(path: String, root: String): String {
        val cleanPath = path.trimEnd('/')
        val cleanRoot = root.trimEnd('/')
        return when {
            cleanRoot.isBlank() -> cleanPath
            cleanPath == cleanRoot -> "."
            cleanPath.startsWith("$cleanRoot/") -> cleanPath.removePrefix("$cleanRoot/")
            else -> cleanPath
        }
    }

    /** 显式绑定路径的 URL scheme 前缀（如 https、ssh）；命中即拒绝，不是本地路径。 */
    private val EXPLICIT_REPO_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    /**
     * 显式绑定路径归一化（纯逻辑，供单测）：trim 并去尾部斜杠、折叠重复斜杠
     * 与 `.` 段；拒绝空路径、控制字符、带 scheme 的 URL、含 `..` 段的路径与
     * `~user` 形式，非法返回 null。容器内工作区别名 `/root/workspace` 及其
     * 子路径映射到 [workspaceRoot] 口径；相对路径（含 `./x`、`.`）拼到
     * [workspaceRoot] 下；家目录下 workspace 同样映射，其余家目录路径映射到
     * `/root` 下，单独的家目录符号映射为 `/root`；其余绝对路径原样。
     * [workspaceRoot] 为空时相对路径与 workspace 别名无从映射，返回 null。
     */
    fun normalizeExplicitRepoPath(rawPath: String, workspaceRoot: String): String? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isISOControl() }) return null
        if (EXPLICIT_REPO_SCHEME.containsMatchIn(trimmed)) return null
        if (trimmed.length > 1 && trimmed[0] == '~' && trimmed[1] != '/') return null
        val segments = trimmed.split('/')
        if (segments.any { it == ".." }) return null
        val rootTrimmed = workspaceRoot.trim()
        val cleanRoot = if (rootTrimmed.isEmpty()) {
            null
        } else {
            rootTrimmed.trimEnd('/').ifEmpty { "/" }
        }
        fun joinWorkspace(rest: List<String>): String? = when {
            cleanRoot == null -> null
            rest.isEmpty() -> cleanRoot
            cleanRoot == "/" -> "/" + rest.joinToString("/")
            else -> cleanRoot + "/" + rest.joinToString("/")
        }
        val body = segments.filter { it.isNotEmpty() && it != "." }
        return when {
            trimmed == "~" || trimmed.startsWith("~/") -> {
                val rest = body.drop(1)
                when {
                    rest.isEmpty() -> "/root"
                    rest.first() == "workspace" -> joinWorkspace(rest.drop(1))
                    else -> "/root/" + rest.joinToString("/")
                }
            }
            trimmed.startsWith("/") -> when {
                body.isEmpty() -> null
                body.first() == "root" && body.getOrNull(1) == "workspace" ->
                    joinWorkspace(body.drop(2))
                else -> "/" + body.joinToString("/")
            }
            else -> joinWorkspace(body)
        }
    }

    /**
     * 显式绑定属主严格判定（纯逻辑，供单测）：仅当 [path] 恰为根会话专属目录
     * `<workspaceRoot>/.hulicode-session-repos/<safeId>` 或在其之下才算属主，
     * safeId 规则同 SessionRepoStore（非法字符替换为下划线、截断 80）。
     * 其他会话的专属目录、容器目录本身、工作区外路径一律不算，避免删除
     * 会话时误删不属于它的仓库。
     */
    fun isOwnedSessionRepoPath(
        path: String,
        workspaceRoot: String,
        rootSessionId: String
    ): Boolean {
        val rootTrimmed = workspaceRoot.trim()
        if (rootTrimmed.isEmpty() || rootSessionId.isBlank()) return false
        val safeId = rootSessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        if (safeId.isBlank() || safeId == "." || safeId == "..") return false
        val cleanRoot = rootTrimmed.trimEnd('/')
        val ownedRoot = if (cleanRoot.isEmpty()) {
            "/.hulicode-session-repos/$safeId"
        } else {
            "$cleanRoot/.hulicode-session-repos/$safeId"
        }
        val cleanPath = path.trim().trimEnd('/')
        return cleanPath == ownedRoot || cleanPath.startsWith("$ownedRoot/")
    }

    /**
     * 解析 `git rev-parse --is-inside-work-tree --git-dir` 输出：须在工作树内，
     * 且 git-dir 确实属于本目录——残缺克隆（空 `.git`）会借父仓库，git-dir 指向
     * 父目录的 `.git`（相对 `../.git` 或父目录绝对路径），必须拒绝。
     * [expectedName] 为仓库目录名，绝对 git-dir 的父目录名须与之相同；
     * worktree / submodule 的 git-dir 在主仓库 `.git/worktrees|modules/` 下，单独放行。
     */
    fun isWorkTreeProbe(output: String, expectedName: String): Boolean {
        val lines = output.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if (lines.firstOrNull() != "true") return false
        val gitDir = lines.getOrNull(1) ?: return false
        return when {
            gitDir == ".git" -> true
            "/.git/worktrees/" in gitDir || "/.git/modules/" in gitDir -> true
            gitDir.endsWith("/.git") ->
                gitDir.removeSuffix("/.git").substringAfterLast('/') == expectedName
            else -> false
        }
    }
}
