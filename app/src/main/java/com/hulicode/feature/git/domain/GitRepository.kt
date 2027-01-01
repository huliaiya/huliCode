package com.hulicode.feature.git.domain

import com.hulicode.core.security.GitCommandGuard
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.shellQuote
import com.hulicode.feature.execution.domain.CommandEngine
import com.hulicode.feature.git.domain.model.GitBranch
import com.hulicode.feature.git.domain.model.GitCommit
import com.hulicode.feature.git.domain.model.GitFileChange
import com.hulicode.feature.git.domain.model.GitGraph
import com.hulicode.feature.git.domain.model.GitGraphRef
import com.hulicode.feature.git.domain.model.GraphCommit
import com.hulicode.feature.git.domain.model.GitStash
import com.hulicode.feature.git.domain.model.GitStatus
import com.hulicode.feature.git.domain.model.GitTag
import com.hulicode.feature.execution.domain.ExecutionModeHolder
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GitRepository"

/**
 * 在容器内执行 git 命令并解析输出。
 *
 * 直接复用 [LinuxContainerEngine.runCommandSync]（cwd = 当前工作区，绑定挂载到 ~/workspace），
 * 不经 agent 工具链 / 权限引擎——Git 页是用户主动操作。所有输出解析为纯领域模型。
 *
 * 命令经 [shellQuote] 逐参数转义后拼成单条 `git ...` 字符串交给 `/bin/sh -c`，故格式串里的
 * `|`、`%(...)`、含空格的路径都能安全传递。
 *
 * 所有命令带 `-c core.quotepath=false`：git 默认把路径里的非 ASCII 字节转成八进制转义
 * （`中文` → `\344\270\255\346\226\207`），关掉后直接输出 UTF-8 原文，中文目录/文件名不再乱码。
 */
@Singleton
class GitRepository @Inject constructor(
    private val engine: CommandEngine,
    private val workspaceRepository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder
) {
    /** 当前选中的 git 仓库路径；null 表示未指定（用工作区根）。 */
    @Volatile
    var currentRepoPath: String? = null
        private set

    /** 会话主仓库路径；非空时 Git 页默认操作该仓库。 */
    @Volatile
    var sessionRepoPath: String? = null
        private set

    /** 会话附加绑定的仓库路径（一个对话可绑定多个仓库；主仓库之外）。 */
    @Volatile
    var sessionExtraRepoPaths: List<String> = emptyList()
        private set

    /** 当前会话绑定的全部仓库（主仓库在前、附加仓库在后）。 */
    val boundRepoPaths: List<String>
        get() = (listOfNotNull(sessionRepoPath) + sessionExtraRepoPaths).distinct()

    private companion object {
        /** 提交拓扑图每页加载条数。首批与每次「加载更多」都取这么多条，超过的需滚到底再拉。 */
        const val GRAPH_PAGE_SIZE = 100

        /** diff 允许读取的单侧文件字节上限：超过则不拉内容，直接降级为「文件过大」。 */
        const val MAX_DIFF_FILE_BYTES = 2L * 1024 * 1024

        /** config 预检缓存有效期：只覆盖一次刷新内 status/log 连发。 */
        const val CONFIG_SCAN_CACHE_TTL_MS = 2_000L

        /** 执行后须清预检缓存的子命令（可能改动 .git/config）。 */
        val CONFIG_MUTATING_SUBCOMMANDS = setOf(
            "config", "clone", "init", "checkout", "switch", "pull", "fetch",
            "merge", "rebase", "reset", "remote", "branch", "tag", "stash",
            "submodule", "worktree", "cherry-pick", "revert", "am", "apply"
        )
    }
    /**
     * 执行一条 `git` 子命令，返回合并后的 stdout+stderr 文本。仅用于只读命令（status/branches/log/remote 等）：
     * 这些靠输出解析、容错，git 非零退出码不会让 UI 误判（解析得空罢了）。凭据由 `credential.helper=store`
     * 经凭据文件自动注入（见 [com.hulicode.feature.credentials.data.repository.FileCredentialRepository]），
     * 不在此按命令塞 `http.extraHeader`。
     * 每条参数经 [shellQuote] 单引号转义，含空格/特殊字符的值（提交消息、含空格路径等）安全传递。
     */
    private suspend fun git(
        vararg args: String
    ): String = gitRaw(args)

    /**
     * 当前 git 命令的执行目录：用户在绑定仓库间选中的那个优先（多仓库切换查看），
     * 其次会话主仓库，最后工作区内选中的子目录仓库/工作区根。
     */
    private fun repoCwd(): String {
        val selected = currentRepoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (selected != null && selected in boundRepoPaths) return selected
        sessionRepoPath?.trimEnd('/')?.takeIf { it.isNotBlank() }?.let { return it }
        val workspace = workspaceRepository.currentPath().trimEnd('/')
        return selected?.takeIf { it == workspace || it.startsWith("$workspace/") } ?: workspace
    }

    /** 设置当前选中的 git 仓库路径（null 回到工作区根）。 */
    fun setRepoPath(path: String?) {
        currentRepoPath = path
    }

    /** 切换当前会话的主仓库；null 表示回退到共享工作区模式。附加绑定中与新主仓库重复的自动剔除。 */
    fun setSessionRepoPath(path: String?) {
        sessionRepoPath = path?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        sessionExtraRepoPaths = sessionExtraRepoPaths.filter { it != sessionRepoPath }
    }

    /** 一次写入会话的全部绑定仓库（主仓库 + 附加仓库）；选中仓库不在绑定内时回退主仓库。 */
    fun setSessionRepoPaths(primary: String?, extras: List<String>) {
        sessionRepoPath = primary?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        sessionExtraRepoPaths = extras.asSequence()
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() && it != sessionRepoPath }
            .distinct()
            .toList()
        val selected = currentRepoPath?.trim()?.trimEnd('/')
        if (selected != null && selected !in boundRepoPaths) {
            currentRepoPath = sessionRepoPath
        }
    }

    /**
     * 发现工作区里的 git 仓库：工作区根 + 一层直接子目录。
     * 本地模式用 File 列子目录；远程模式下 File 操作无效（路径是远程的），runCatching 捕获后
     * 自动退化为只检查工作区根。返回按「根优先、子目录按名称排序」的路径列表。
     */
    suspend fun discoverRepos(): List<String> {
        val bound = boundRepoPaths
        if (bound.isNotEmpty()) {
            return bound.filter { isGitRepo(it) }
        }
        val root = workspaceRepository.currentPath()
        val candidates = mutableListOf(root)
        if (!executionModeHolder.capabilities().isRemoteEnvironment) {
            runCatching {
                java.io.File(root).listFiles { f -> f.isDirectory }
                    ?.sortedBy { it.name }
                    ?.forEach { candidates.add(it.absolutePath) }
            }
        }
        return candidates.filter { isGitRepo(it) }
    }

    /**
     * 指定路径是否处于 git 工作树内（用于仓库发现与手动指定校验）。
     *
     * 两种路径口径都要能验：工作区内的宿主路径靠「把该目录绑为工作区」执行
     * （宿主绝对路径在容器内不存在，不能塞进命令参数）；AI 克隆到 `/tmp`、家目录等
     * 工作区外的容器/远程绝对路径则靠 `git -C <path>`（把 /tmp 绑为工作区会因宿主
     * 无此目录而失败）。按路径形态决定先试哪种，任一成功即为仓库。
     */
    suspend fun isGitRepo(path: String): Boolean {
        val clean = path.trim().trimEnd('/')
        if (clean.isBlank()) return false
        val workspace = workspaceRepository.currentPath().trimEnd('/')
        val outsideWorkspace = workspace.isBlank() ||
            (clean != workspace && !clean.startsWith("$workspace/"))
        val dashCFirst = outsideWorkspace && workspace.isNotBlank() &&
            (executionModeHolder.capabilities().isRemoteEnvironment ||
                clean == "/tmp" || clean.startsWith("/tmp/") ||
                clean.startsWith("/root/") || clean.startsWith("/home/"))
        suspend fun probeDashC(): Boolean = runCatchingNonFatal {
            engine.runCommandSyncUnbounded(
                GitCommandGuard.command(
                    listOf("rev-parse", "--is-inside-work-tree", "--git-dir"), dashC = clean
                ), workspace
            ).output.let { out ->
                val lines = out.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
                val gitDir = lines.getOrNull(1)
                lines.firstOrNull() == "true" && gitDir != null && when {
                    gitDir == ".git" -> true
                    "/.git/worktrees/" in gitDir || "/.git/modules/" in gitDir -> true
                    gitDir.endsWith("/.git") ->
                        gitDir.removeSuffix("/.git").substringAfterLast('/') ==
                            clean.substringAfterLast('/')
                    else -> false
                }
            }
        }.getOrElse { false }
        suspend fun probeBinding(): Boolean = runCatching {
            engine.runCommandSyncUnbounded(
                GitCommandGuard.command(listOf("rev-parse", "--is-inside-work-tree")), clean
            )
                .output.trim() == "true"
        }.getOrElse { false }
        return if (dashCFirst) {
            probeDashC() || probeBinding()
        } else {
            probeBinding() || (workspace.isNotBlank() && probeDashC())
        }
    }

    /**
     * 列出工作区根的一层直接子目录（供仓库选择弹窗展示扫描范围）。
     * 本地模式用 File 列；远程模式下 File 操作无效（路径是远程的），runCatching 捕获后返回空。
     */
    fun listSubdirectories(): List<String> {
        if (sessionRepoPath != null) return emptyList()
        if (executionModeHolder.capabilities().isRemoteEnvironment) return emptyList()
        val root = workspaceRepository.currentPath()
        return runCatching {
            java.io.File(root).listFiles { f -> f.isDirectory }
                ?.sortedBy { it.name }
                ?.map { it.absolutePath }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    /** 当前工作区根路径（会话专属仓库存在时返回会话仓库路径）。 */
    fun workspaceRoot(): String = sessionRepoPath ?: workspaceRepository.currentPath()

    /**
     * 执行一条 `git` **写**子命令，据退出码判成败：非零（真实失败）抛 [GitCommandFailureException]
     * 携带 git 输出文本，上层 [com.hulicode.feature.git.presentation.GitViewModel.runAction] 据此如实显示
     * 「失败 + 原因」而非误报成功。代表场景：未配置署名提交、未授权推送、合并冲突。空退出码（超时/异常）
     * 同样按失败抛，避免静默成功。
     */
    private suspend fun gitChecked(
        vararg args: String
    ): String = gitCheckedWithTimeout(CommandEngine.DEFAULT_TIMEOUT_MS, *args)

    /** 工作区外仓库的执行方式缓存：[dashCRepoPath] 探测过后记住用 `git -C` 还是绑定目录。 */
    @Volatile
    private var dashCRepoPath: String? = null

    @Volatile
    private var dashCMode: Boolean = false

    /**
     * 解析 git 命令的执行目录与可选 `-C` 路径。仓库在工作区内时把仓库目录绑为工作区执行；
     * 仓库在工作区外（AI 克隆到 `/tmp`、家目录，或远程其它目录）时在工作区目录下用
     * `git -C <仓库路径>`，否则把容器路径绑为工作区会因宿主无此目录而全部失败。
     * 手动绑定了其它宿主工作区时 `-C` 探测失败，自动回退绑定方式。结果按仓库路径缓存。
     */
    private suspend fun resolveGitInvocation(): Pair<String, String?> {
        val repo = repoCwd()
        val workspace = workspaceRepository.currentPath().trimEnd('/')
        if (workspace.isBlank() || repo == workspace || repo.startsWith("$workspace/")) {
            return repo to null
        }
        if (dashCRepoPath == repo) return if (dashCMode) workspace to repo else repo to null
        val probe = runCatching {
            // 探测本身也先预检：危险 config 仓库探测失败回退绑定方式，
            // 随后 gitRaw 的预检会正式拒绝并说明原因。
            ensureSafeRepoConfig(workspace, repo, arrayOf("rev-parse"))
            engine.runCommandSyncUnbounded(
                GitCommandGuard.command(listOf("rev-parse", "--is-inside-work-tree"), dashC = repo),
                workspace, 10_000
            ).output.trim() == "true"
        }.getOrElse { false }
        dashCRepoPath = repo
        dashCMode = probe
        return if (probe) workspace to repo else repo to null
    }

    private suspend fun gitCheckedWithTimeout(
        timeoutMs: Long,
        vararg args: String,
        cwdOverride: String? = null
    ): String {
        // 用不限幅执行：diff 内容/文件内容可能远超 AI 工具链路的 4 万字符限幅，
        // 截断占位符会混入 diff 数据流被 UI 渲染成伪 diff 行。
        val (cwd, dashC) = if (cwdOverride != null) cwdOverride to null else resolveGitInvocation()
        ensureSafeRepoConfig(cwd, dashC, args)
        val result = engine.runCommandSyncUnbounded(buildGitCommand(args, dashC), cwd, timeoutMs)
        invalidateConfigScanCacheIfMutating(args)
        if (result.outputTruncated) throw GitOutputTooLargeException()
        if (result.exitCode == 0) return result.output
        throw GitCommandFailureException(result.output.ifBlank { "git 退出码 ${result.exitCode}" })
    }

    /** 拼命令并跑（不判退出码），[git] 与 [gitChecked] 复用。 */
    private suspend fun gitRaw(args: Array<out String>): String {
        val (cwd, dashC) = resolveGitInvocation()
        ensureSafeRepoConfig(cwd, dashC, args)
        val result = engine.runCommandSyncUnbounded(buildGitCommand(args, dashC), cwd)
        invalidateConfigScanCacheIfMutating(args)
        if (result.outputTruncated) throw GitOutputTooLargeException()
        return result.output
    }

    /**
     * 拼成交给 `/bin/sh -c` 的单条命令字符串。统一经 [GitCommandGuard]：
     * 仓库 `.git/config` 预置的 credential.helper/core.sshCommand/askPass/
     * gitProxy/hooksPath/fsmonitor/ext/fd 等命令键全部被命令级 `-c`/环境
     * 覆盖，打开不可信仓库 pull/push/checkout/merge 不执行预置命令。
     * credential.helper 重置后只挂 App 自己的 helper（本地容器固定路径；
     * 远程带 NO_PROMPT 读注入的凭据文件），凭据链行为不变。
     */
    private fun buildGitCommand(args: Array<out String>, dashC: String? = null): String {
        val helper = if (executionModeHolder.capabilities().isRemoteEnvironment) {
            "!HULICODE_CRED_NO_PROMPT=1 \"\$HOME/.hulicode/git-credential-hulicode\""
        } else {
            "/root/.hulicode/git-credential-hulicode"
        }
        return GitCommandGuard.command(args.toList(), dashC = dashC, credentialHelper = helper)
    }

    /** config 预检缓存：key=cwd|dashC，value=(过期时刻, 危险键列表)。 */
    private val configScanCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /**
     * 通配族命令键预检（filter/merge/diff driver、credential.<url>.helper、
     * url.insteadOf、remote.<name>.vcs、branch.<name>.mergeoptions、
     * plain http.* 等无法用单个 `-c` 覆盖的键，见 [GitCommandGuard]）：
     * 执行前扫一遍 local/worktree config，命中即拒绝。clone/init/config/
     * symbolic-ref 本身不触发 driver/helper，跳过（clone 的目标仓库尚未
     * 落地，init 是新建）。
     *
     * **fail-closed**：扫描异常/超时/非零退出/输出截断一律拒绝执行，
     * 不再把空输出当「无危险键」放行——扫描失败时 git 命令本身多半
     * 也会失败，拒绝并说明原因比盲执行安全。失败结果不进缓存。
     *
     * 缓存窗口收紧到 2 秒（只覆盖 status/log 一次刷新连发），且任何
     * 可能改 config 的子命令执行后立即失效（见
     * [invalidateConfigScanCacheIfMutating]），config 变更不靠等过期。
     */
    private suspend fun ensureSafeRepoConfig(cwd: String, dashC: String?, args: Array<out String>) {
        val sub = args.firstOrNull() ?: return
        if (sub in setOf("clone", "init", "config", "symbolic-ref")) return
        val cacheKey = "$cwd|${dashC.orEmpty()}"
        val now = System.currentTimeMillis()
        val cached = configScanCache[cacheKey]
        val dangerous = if (cached != null && cached.first > now) {
            cached.second
        } else {
            val result = runCatching {
                engine.runCommandSyncUnbounded(
                    GitCommandGuard.configScanCommand(dashC), cwd, 10_000
                )
            }.getOrElse {
                throw GitCommandFailureException(
                    "无法扫描仓库 .git/config（${it.message ?: "扫描失败"}），" +
                        "为防不可信仓库预置命令，已拒绝执行。请确认仓库可访问后重试。"
                )
            }
            if (result.exitCode != 0 || result.outputTruncated) {
                throw GitCommandFailureException(
                    "无法扫描仓库 .git/config（git config 退出码 ${result.exitCode}），" +
                        "为防不可信仓库预置命令，已拒绝执行。请检查仓库配置后重试。"
                )
            }
            GitCommandGuard.dangerousConfigKeys(result.output).also {
                configScanCache[cacheKey] = (now + CONFIG_SCAN_CACHE_TTL_MS) to it
            }
        }
        if (dangerous.isNotEmpty()) {
            throw GitCommandFailureException(
                "仓库 .git/config 含可执行命令的配置键（${dangerous.joinToString("、")}），" +
                    "为防打开不可信仓库时执行预置命令，已拒绝执行。请检查并移除这些配置后重试。"
            )
        }
    }

    /**
     * 可能改动仓库 config 的子命令执行后清预检缓存：config 写入、
     * clone/init 新建、checkout/pull/fetch/merge 等可能更新 remote/
     * branch/submodule 配置，下一次命令必须重新扫描，不能吃旧缓存。
     */
    private fun invalidateConfigScanCacheIfMutating(args: Array<out String>) {
        val sub = args.firstOrNull() ?: return
        if (sub in CONFIG_MUTATING_SUBCOMMANDS) configScanCache.clear()
    }

    /** 当前工作区是否处于一个 git 工作树内。SSH 未连接等异常时返回 false 而非抛出，避免 UI 崩溃。 */
    suspend fun isRepo(): Boolean {
        return runCatching { git("rev-parse", "--is-inside-work-tree").trim() == "true" }
            .getOrElse { false }
    }

    /** 在当前执行环境创建目录（mkdir -p）；远程 SSH 会话据此创建会话仓库目录。 */
    suspend fun ensureDirectory(path: String) {
        val base = workspaceRepository.currentPath()
        engine.runCommandSyncUnbounded("mkdir -p ${shellQuote(path)}", base)
    }

    /**
     * 执行一条自定义目录下的只读 git 命令（仓库探测用）。先把目录绑为工作区执行；
     * 无输出时再用 `git -C <目录>` 在当前工作区下重试（`/tmp` 等容器路径只能走后者）。
     */
    suspend fun runGitRead(cwd: String, vararg args: String): String {
        // 只读探测同样先预检（此前 runGitRead 无预检，危险 config 仓库
        // 的 rev-parse/config 探测绕过通配族扫描）。第一种执行方式
        // （绑定目录）失败可能是路径口径问题，留待 -C 方式再判；
        // -C 方式的预检失败/命中危险键直接抛，不盲执行。
        val out = runCatching {
            ensureSafeRepoConfig(cwd, null, args)
            engine.runCommandSyncUnbounded(buildGitCommand(args), cwd).output
        }.getOrDefault("")
        if (out.isNotBlank()) return out
        val workspace = workspaceRepository.currentPath().trimEnd('/')
        if (workspace.isBlank() || cwd.trimEnd('/') == workspace) {
            // 无第二种执行方式时把预检结论抛出来，不把危险仓库误报为空。
            ensureSafeRepoConfig(cwd, null, args)
            return out
        }
        ensureSafeRepoConfig(workspace, cwd.trimEnd('/'), args)
        return runCatching {
            engine.runCommandSyncUnbounded(buildGitCommand(args, cwd.trimEnd('/')), workspace).output
        }.getOrDefault(out)
    }

    private fun validateGitUrl(raw: String): String {
        val url = raw.trim()
        if (url.isBlank() || url.startsWith("-") || url.any { it.isISOControl() }) throw GitCommandFailureException("非法仓库地址")
        val lower = url.lowercase()
        if (lower.startsWith("ext::") || lower.startsWith("fd::")) throw GitCommandFailureException("不支持的仓库传输协议")
        val scheme = lower.substringBefore("://", "")
        if ("://" in url && scheme !in setOf("https", "http", "ssh", "git")) throw GitCommandFailureException("不支持的仓库协议：$scheme")
        if ("::" in url.substringBefore('/')) throw GitCommandFailureException("不支持的仓库传输协议")
        return url
    }
    private fun validateRef(raw: String, what: String = "分支"): String {
        val v = raw.trim()
        if (v.isBlank() || v.startsWith("-") || v.startsWith("/") || v.contains("..") ||
            v.contains("//") || v.endsWith("/") || v.endsWith(".lock") ||
            v.any { it.isISOControl() || it in " ~^:?*[\\" }) throw GitCommandFailureException("非法${what}名：$raw")
        return v
    }
    private fun validateRemoteName(raw: String): String {
        val v = raw.trim()
        if (!v.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) throw GitCommandFailureException("非法远程名：$raw")
        return v
    }

    /** stash 引用只认 `stash@{n}` 形态，防 index 参数注入 `--index` 等选项。 */
    private fun validateStashRef(raw: String): String {
        val v = raw.trim()
        if (!v.matches(Regex("stash@\\{\\d{1,6}\\}"))) throw GitCommandFailureException("非法储藏引用：$raw")
        return v
    }

    /**
     * 工作区相对 pathspec 校验：拒绝绝对路径、`..` 段与 pathspec magic
     * （`:(exclude)`/`:/` 等可扩大作用范围），文件操作只作用于仓库内单文件。
     */
    private fun validatePathspec(raw: String): String {
        val v = raw.trim()
        if (v.isBlank() || v.startsWith("/") || v.startsWith(":") || v.startsWith("-") ||
            v.split('/').any { it == ".." } || v.any { it.isISOControl() }
        ) throw GitCommandFailureException("非法文件路径：$raw")
        return v
    }

    /** 在指定目录克隆仓库：目标目录存在且为空时克隆到 `.`，否则作为新目录名。 */
    suspend fun cloneInto(url: String, targetDir: String, baseDir: String): String {
        val safeUrl = validateGitUrl(url)
        val target = targetDir.trimEnd('/')
        val exists = engine.runCommandSyncWithExit("test -e ${shellQuote(target)}", baseDir).exitCode == 0
        val empty = exists && engine.runCommandSyncWithExit(
            "test -z \"\$(ls -A ${shellQuote(target)} 2>/dev/null)\"",
            baseDir
        ).exitCode == 0
        return if (empty) {
            gitCheckedWithTimeout(600_000L, "clone", "--", safeUrl, ".", cwdOverride = target)
        } else {
            val parent = target.substringBeforeLast('/', missingDelimiterValue = "")
            if (parent.isNotBlank()) ensureDirectory(parent)
            gitCheckedWithTimeout(600_000L, "clone", "--", safeUrl, target.ifBlank { "." }, cwdOverride = baseDir)
        }
    }

    /** 列出全部远程名称。 */
    suspend fun remoteNames(): List<String> =
        git("remote").lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()

    /** 列出全部远程（name + url），解析失败的行跳过。 */
    suspend fun listRemotes(): List<Pair<String, String>> {
        val raw = git("remote", "-v")
        val result = LinkedHashMap<String, String>()
        raw.lineSequence().forEach { line ->
            val trimmed = line.removeSuffix("\r").trim()
            if (trimmed.isBlank()) return@forEach
            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size >= 2 && parts[0] !in result) result[parts[0]] = parts[1]
        }
        return result.map { it.key to it.value }
    }

    /**
     * 扫描 [root] 下深度受限的 git 仓库根目录（供空状态选择已有仓库）。
     * 必须用相对路径 `find .`：本地容器把 [root] 绑到 `/root/workspace`，命令参数里的
     * 宿主绝对路径在容器内不存在，直接 `find <宿主路径>` 永远扫不到。相对结果映射回 [root]。
     */
    suspend fun scanRepos(root: String, maxDepth: Int = 3): List<String> {
        val clean = root.trimEnd('/')
        if (clean.isBlank()) return emptyList()
        val cmd = "find . -maxdepth $maxDepth " +
            "\\( -name node_modules -o -name .gradle -o -name .next -o -name .cache " +
            "-o -name .npm -o -name .hulicode \\) -prune " +
            "-o -name .git -print -prune 2>/dev/null"
        val out = runCatching { engine.runCommandSyncUnbounded(cmd, clean, 20_000).output }.getOrDefault("")
        return parseScanReposOutput(out, clean)
    }

    /** 列出指定目录的一层直接子目录（仓库选择弹窗）。 */
    fun listSubdirectoriesAt(root: String): List<String> {
        if (executionModeHolder.capabilities().isRemoteEnvironment) return emptyList()
        return runCatching {
            java.io.File(root).listFiles { f -> f.isDirectory }
                ?.sortedBy { it.name }
                ?.map { it.absolutePath }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    /** 路径是否存在（目录或文件）。 */
    suspend fun pathExists(path: String, base: String): Boolean =
        engine.runCommandSyncWithExit("test -e ${shellQuote(path.trimEnd('/'))}", base).exitCode == 0

    /** 目录是否存在且为空。 */
    suspend fun isDirectoryEmpty(path: String, base: String): Boolean {
        val clean = path.trimEnd('/')
        val exists = engine.runCommandSyncWithExit("test -d ${shellQuote(clean)}", base).exitCode == 0
        if (!exists) return false
        return engine.runCommandSyncWithExit(
            "test -z \"\$(ls -A ${shellQuote(clean)} 2>/dev/null)\"",
            base
        ).exitCode == 0
    }

    /** 设置远程地址：已存在则 set-url，不存在则 add。 */
    suspend fun setRemote(name: String, url: String): String {
        val cleanName = validateRemoteName(name.trim().ifBlank { "origin" })
        val exists = remoteNames().contains(cleanName)
        return if (exists) {
            if (url.isBlank()) gitChecked("remote", "remove", cleanName)
            else gitChecked("remote", "set-url", cleanName, validateGitUrl(url))
        } else {
            if (url.isBlank()) throw GitCommandFailureException("远程地址不能为空")
            gitChecked("remote", "add", cleanName, validateGitUrl(url))
        }
    }

    /** 删除远程。 */
    suspend fun removeRemote(name: String): String = gitChecked("remote", "remove", validateRemoteName(name))

    /** 读取指定远程的 URL；remote 缺省 origin。 */
    suspend fun getRemoteUrl(remote: String = "origin"): String =
        runCatching { git("config", "--get", "remote.${validateRemoteName(remote)}.url").trim() }
            .getOrDefault("").removeSuffix("\r")

    /** 当前分支名；detached HEAD 或失败返回空串。 */
    suspend fun currentBranch(): String =
        runCatching { git("rev-parse", "--abbrev-ref", "HEAD").trim() }
            .getOrDefault("").removeSuffix("\r").takeIf { it != "HEAD" && !it.startsWith("fatal") }.orEmpty()

    /** 容器是否就绪可执行 git 命令；未就绪时返回引导文案（供 Git 页在刷新前提示用户去终端页初始化）。 */
    fun notReadyHint(): String? = engine.notReadyHint()

    /**
     * 在当前工作区初始化 git 仓库。
     *
     * 默认分支优先使用现代标准的 `main`（Git 2.28+ 支持 `git init -b main`），
     * 若环境 Git 版本较低不支持 `-b` 参数，降级为先 `git init` 再将未初始化的 HEAD 指向 `refs/heads/main`。
     */
    suspend fun initRepo(): String {
        return runCatching { gitChecked("init", "-b", "main") }
            .getOrElse {
                val out = gitChecked("init")
                runCatching { git("symbolic-ref", "HEAD", "refs/heads/main") }
                out
            }
    }

    /** 在指定目录初始化 git 仓库（默认分支 main，旧版 git 降级为 init 后指向 main）。 */
    suspend fun initRepoAt(path: String): String {
        return runCatching { gitCheckedWithTimeout(CommandEngine.DEFAULT_TIMEOUT_MS, "init", "-b", "main", cwdOverride = path) }
            .getOrElse {
                val out = gitCheckedWithTimeout(CommandEngine.DEFAULT_TIMEOUT_MS, "init", cwdOverride = path)
                runCatching {
                    gitCheckedWithTimeout(CommandEngine.DEFAULT_TIMEOUT_MS, "symbolic-ref", "HEAD", "refs/heads/main", cwdOverride = path)
                }
                out
            }
    }

    /**
     * 空仓库初始化：无提交、目录只有 `.git` 且已配置署名时写 README 并做初始提交。
     * 已有文件/提交或未配置署名时不动（不擅自提交用户文件）。返回是否做了初始提交。
     */
    suspend fun ensureInitialCommit(path: String): Boolean {
        val hasCommit = runGitRead(path, "rev-parse", "--verify", "HEAD").trim().isNotBlank()
        if (hasCommit) return false
        val entries = runCatching {
            engine.runCommandSyncUnbounded("ls -A ${shellQuote(path)}", path).output
                .lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        }.getOrDefault(emptyList())
        if (entries.any { it != ".git" }) return false
        val identity = runGitRead(path, "config", "user.name").trim().isNotBlank() &&
            runGitRead(path, "config", "user.email").trim().isNotBlank()
        if (!identity) return false
        val name = path.trimEnd('/').substringAfterLast('/').ifBlank { "repo" }
        // 预置 .git/config 的 filter/hooks 等命令键在此同样拦截：
        // add 会触发 clean filter、commit 会触发 hooks，必须先预检。
        ensureSafeRepoConfig(path, null, arrayOf("commit"))
        val result = engine.runCommandSyncUnbounded(
            "printf '# %s\n' ${shellQuote(name)} > README.md && " +
                buildGitCommand(arrayOf("add", "README.md")) + " && " +
                buildGitCommand(arrayOf("commit", "-m", "Initial commit")),
            path
        )
        return result.exitCode == 0
    }

    /** 克隆远程仓库到当前工作区根目录（`git clone <url> .`）。据退出码判成败，失败抛 [GitCommandFailureException]。 */
    suspend fun cloneRepo(url: String): String =
        gitCheckedWithTimeout(600_000L, "clone", "--", validateGitUrl(url), ".")

    /** 是否已配置至少一个远程仓库（`git remote` 输出非空）。拉取/推送前据此门控。 */
    suspend fun hasRemote(): Boolean = git("remote").trim().isNotEmpty()

    /** `git status` 聚合视图。 */
    suspend fun status(): GitStatus {
        val raw = git("status", "--porcelain=v1", "-b")
        val lines = raw.split('\n').map { it.removeSuffix("\r") }

        var branch = "(unknown)"
        var upstream: String? = null
        var isDetached = false
        var ahead = 0
        var behind = 0
        val staged = mutableListOf<GitFileChange>()
        val unstaged = mutableListOf<GitFileChange>()
        val untracked = mutableListOf<String>()
        val conflicted = mutableListOf<GitFileChange>()

        for (line in lines) {
            if (line.isBlank()) continue
            if (line.startsWith("## ")) {
                val header = line.removePrefix("## ")
                isDetached = header.startsWith("HEAD (no branch)")
                val tracking = header.substringBefore(" [")
                if (isDetached) {
                    branch = "HEAD"
                } else {
                    branch = tracking.substringBefore("...").ifBlank { tracking }
                    upstream = tracking.substringAfter("...", "").ifBlank { null }
                }
                val bracket = header.substringAfter(" [", "")
                if (bracket.isNotBlank()) {
                    bracket.removeSuffix("]").split(",").forEach { tok ->
                        val t = tok.trim()
                        val n = t.filter { it.isDigit() }.toIntOrNull() ?: 0
                        if (t.startsWith("ahead")) ahead = n
                        else if (t.startsWith("behind")) behind = n
                    }
                }
                continue
            }
            if (line.length < 3) continue
            val x = line[0]
            val y = line[1]
            val rawPath = line.substring(3)
            // 重命名形如 "old -> new"，展示新路径。
            val path = unquoteGitPath(rawPath.substringAfter(" -> ").trim())

            if (x == '?' && y == '?') {
                untracked.add(path)
                continue
            }
            // 未合并冲突（Unmerged）：UU, AA, DD, AU, UD, UA, DU 等
            val isConflict = x == 'U' || y == 'U' || (x == 'A' && y == 'A') || (x == 'D' && y == 'D')
            if (isConflict) {
                conflicted.add(GitFileChange(path, "$x$y", staged = false))
                continue
            }
            if (x != ' ' && x != '?') {
                staged.add(GitFileChange(path, x.toString(), staged = true))
            }
            if (y != ' ' && y != '?') {
                unstaged.add(GitFileChange(path, y.toString(), staged = false))
            }
        }
        val isMerging = hasMergeHead() || conflicted.isNotEmpty()
        return GitStatus(branch, ahead, behind, staged, unstaged, untracked, conflicted, isMerging, upstream, isDetached)
    }

    /** 本地 + 远程分支列表，当前分支高亮。 */
    suspend fun branches(): List<GitBranch> = loadAllRefs().branches

    /**
     * 仅拉本地分支的 refs-by-commit 映射（`for-each-ref refs/heads`，大仓库亚秒级），
     * 供首屏轻量快照的 graph 标注当前分支位置。远程分支与标签标注延迟到 BRANCHES tab 全量加载。
     */
    suspend fun localRefsOnly(): Map<String, List<GitGraphRef>> = withContext(Dispatchers.Default) {
        val raw = runCatching {
            git("for-each-ref", "--format=%(refname:short)\u001f%(objectname)\u001f%(HEAD)\u001f%(refname)", "refs/heads")
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext emptyMap()
        val result = mutableMapOf<String, MutableList<GitGraphRef>>()
        for (line in raw.split('\n')) {
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) continue
            val parts = l.split('\u001f')
            if (parts.size < 4) continue
            val isHead = parts[2].trim() == "*"
            result.getOrPut(parts[1]) { mutableListOf() }
                .add(GitGraphRef(parts[0], isBranch = true, isCurrent = isHead, isRemote = false))
        }
        result
    }

    /** 最近 [limit] 条提交。 */
    suspend fun log(limit: Int = 50): List<GitCommit> {
        val raw = git("log", "--pretty=format:%H%x1f%h%x1f%an%x1f%ar%x1f%s", "-n", limit.toString())
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val parts = line.removeSuffix("\r").split('\u001f')
            if (parts.size < 5) null
            else GitCommit(parts[0], parts[1], parts[2], parts[3], parts[4])
        }
    }

    /**
     * 拓扑图视图：提交（含父哈希）+ 引用（分支/标签）+ 泳道布局。
     *
     * `git log --pretty=format:...%P` 在常规字段后追加父哈希列表（空格分隔，多个即合并提交）；
     * `git for-each-ref` 一次拿全部分支/标签及其指向的提交哈希与是否 HEAD。提交与引用解析后，
     * 在 [Dispatchers.Default] 上跑纯 Kotlin 泳道分配算法（见 [GitGraphBuilder]），产出 [GitGraph]。
     * 失败（非仓库/无提交）返回 [GitGraph.EMPTY]，不抛——UI 据空图显示空态。
     *
     * 首批加载取 [GRAPH_PAGE_SIZE] 条；[hasMore] 按本批返回条数是否达到页大小判定，UI 滚到底据此
     * 触发 [graphAppend] 追加下一页。提交数不足页大小时 hasMore=false，UI 不再显示加载更多。
     *
     * [refs] 为外部传入的 refs-by-commit 映射（来自 [loadAllRefs]），避免 graph 内部重复拉全量 refs。
     * 为空时 graph 不标注任何 ref（首屏轻量快照场景：只拉本地分支，远程/标签标注延迟到 BRANCHES tab）。
     */
    suspend fun graph(
        limit: Int = GRAPH_PAGE_SIZE,
        refs: Map<String, List<GitGraphRef>> = emptyMap()
    ): GitGraph =
        graphAppend(emptyList(), refs, limit)

    /**
     * 分页加载下一批提交并整体重算泳道布局。
     *
     * 从已加载数量处 `git log --skip=<existingCommits.size> -n <limit>` 取下一批提交，与 [existingCommits]
     * 合并为完整列表后整体调 [GitGraphBuilder] 重算布局——泳道分配依赖全局子父顺序，父提交可能跨批次
     * 指向已加载提交，单算新批次会让列号与旧布局冲突导致连线断裂，故必须整图重算。重算开销 O(已加载数)，
     * 移动端纯内存 Kotlin 计算毫秒级，可接受。
     *
     * 返回含全部已加载提交（旧+新）的完整 [GitGraph]，ViewModel 直接整体替换 state.graph；UI 的 LazyColumn
     * 因 `item(key=...)` 机制只增量重组新行不闪烁。[hasMore] = 新批次返回条数达到页大小（未到则历史末尾）。
     */
    suspend fun graphAppend(
        existingCommits: List<GraphCommit>,
        refs: Map<String, List<GitGraphRef>> = emptyMap(),
        limit: Int = GRAPH_PAGE_SIZE
    ): GitGraph = withContext(Dispatchers.Default) {
        val skip = existingCommits.size
        val logRaw = runCatching { git("log", "--topo-order", "--pretty=format:%H%x1f%h%x1f%an%x1f%ar%x1f%s%x1f%P%x1f%b", "--skip", skip.toString(), "-n", limit.toString()) }
            .getOrDefault("")
        if (logRaw.isBlank() || logRaw.startsWith("fatal:")) {
            return@withContext if (existingCommits.isEmpty()) GitGraph.EMPTY
            else GitGraphBuilder.buildGraph(existingCommits, refs, hasMore = false)
        }

        val newCommits = GitGraphBuilder.parseGraphCommits(logRaw)
        if (newCommits.isEmpty() && existingCommits.isEmpty()) return@withContext GitGraph.EMPTY

        // 合并去重：新批次理论上不会与已加载重复（--skip 跳过已加载数量），但防御性按 hash 去重保顺序。
        val existingHashes = existingCommits.mapTo(HashSet()) { it.hash }
        val merged = existingCommits + newCommits.filter { it.hash !in existingHashes }
        GitGraphBuilder.buildGraph(merged, refs, hasMore = newCommits.size >= limit)
    }

    /**
     * 一次拉取全部分支/标签及其指向的提交哈希，解析为三份切面：[AllRefs.branches] 列表、[AllRefs.tags] 列表、
     * [AllRefs.refsByCommit] 映射。`branches()`、`listTags()`、graph 的 refs 标注共用此一次调用，
     * 消除原先三条独立 `for-each-ref`/`tag` 命令（大仓库各 8-20s）。
     *
     * `%(refname:short)` 短名、`%(objectname)` 指向的完整哈希、`%(HEAD)` 标记当前分支（输出 `*` 或空）。
     * 本地分支（refs/heads）isRemote=false，远程分支（refs/remotes）isRemote=true，标签（refs/tags）isBranch=false。
     * 标签按 refname 倒序（纯字符串比较，不读对象内容），避免 `--sort=-creatordate` 遍历所有 tag 对象的 8s 开销。
     */
    data class AllRefs(
        val branches: List<GitBranch>,
        val tags: List<GitTag>,
        val refsByCommit: Map<String, List<GitGraphRef>>
    )

    suspend fun loadAllRefs(): AllRefs = withContext(Dispatchers.Default) {
        val raw = runCatching {
            git(
                "for-each-ref",
                "--format=%(refname:short)\u001f%(objectname)\u001f%(HEAD)\u001f%(refname)\u001f%(upstream:short)\u001f%(upstream:track)",
                "refs/heads", "refs/remotes", "refs/tags"
            )
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext AllRefs(emptyList(), emptyList(), emptyMap())
        val branches = mutableListOf<GitBranch>()
        val tags = mutableListOf<GitTag>()
        val refsByCommit = mutableMapOf<String, MutableList<GitGraphRef>>()
        for (line in raw.split('\n')) {
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) continue
            val parts = l.split('\u001f')
            if (parts.size < 4) continue
            val name = parts[0]
            val hash = parts[1]
            val isHead = parts[2].trim() == "*"
            val refname = parts[3]
            val upstream = parts.getOrNull(4)?.ifBlank { null }
            val track = parts.getOrNull(5).orEmpty()
            val ahead = Regex("ahead (\\d+)").find(track)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val behind = Regex("behind (\\d+)").find(track)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val isRemote = refname.startsWith("refs/remotes")
            val isBranch = refname.startsWith("refs/heads") || isRemote
            refsByCommit.getOrPut(hash) { mutableListOf() }
                .add(GitGraphRef(name, isBranch, isHead && !isRemote, isRemote))
            if (isBranch) {
                branches.add(GitBranch(name, current = isHead && !isRemote, remote = isRemote, upstream = upstream, ahead = ahead, behind = behind))
            } else {
                // 标签：objectname 取短哈希（前 7 位）与原 listTags 行为一致。
                tags.add(GitTag(name, hash.take(7)))
            }
        }
        // for-each-ref 默认按 refname 排序（本地分支、远程分支、标签各自有序），标签再倒序与原行为对齐。
        tags.reverse()
        AllRefs(branches, tags, refsByCommit)
    }

    /**
     * 某次提交改动的文件清单。用 `diff-tree --root` 以兼容无父的根提交；`--no-renames` 让重命名
     * 退化为「删除旧 + 新增新」，状态码取首字符即可复用 [com.hulicode.feature.git.domain.model.GitFileChange]。
     * 返回空列表表示该提交无文件改动（如空提交）。
     */
    suspend fun commitFiles(hash: String): List<GitFileChange> {
        val raw = git("diff-tree", "--no-commit-id", "-r", "--root", "--name-status", "--no-renames", "--no-textconv", validateRef(hash, "提交"))
        return withContext(Dispatchers.Default) {
            raw.lineSequence().mapNotNull { line ->
                val l = line.removeSuffix("\r").trim()
                val tab = l.indexOf('\t')
                if (l.isBlank() || tab < 0) null
                else {
                    val status = l.substring(0, tab).trim()
                    val path = unquoteGitPath(l.substring(tab + 1).trim())
                    GitFileChange(path, status, staged = false)
                }
            }.toList()
        }
    }

    suspend fun stage(path: String) = gitChecked("add", "--", validatePathspec(path))
    suspend fun unstage(path: String) = gitChecked("reset", "HEAD", "--", validatePathspec(path))
    suspend fun stageAll() = gitChecked("add", "-A")
    suspend fun unstageAll() = gitChecked("reset")
    suspend fun commit(message: String, amend: Boolean = false) =
        if (amend) gitChecked("commit", "--amend", "-m", message)
        else gitChecked("commit", "-m", message)

    /**
     * 获取用于 AI 生成提交信息的差异文本。
     * 优先获取暂存区差异（`git diff --cached`）；如果暂存区为空，则获取工作区差异（`git diff`）。
     */
    suspend fun diffForCommitMessage(): String {
        val staged = gitRaw(arrayOf("diff", "--cached", "--no-color", "--no-ext-diff", "--no-textconv"))
        if (staged.isNotBlank() && !staged.startsWith("fatal:")) return staged
        val worktree = gitRaw(arrayOf("diff", "--no-color", "--no-ext-diff", "--no-textconv"))
        return if (!worktree.startsWith("fatal:")) worktree else ""
    }

    /**
     * 回退单个文件的未暂存改动：把工作区还原成暂存区内容（`git checkout -- <path>`），
     * 被删除的文件由此重新出现。用 `checkout` 而非 `restore`——后者需 git 2.23+，
     * 远程 SSH 模式下服务器 git 可能更老。
     */
    suspend fun revertWorktree(path: String): String = gitChecked("checkout", "--", validatePathspec(path))

    /**
     * 回退单个文件的全部改动（已暂存 + 未暂存），还原到上次提交：先 `reset` 让索引回到 HEAD，
     * 再从索引还原工作区。文件在 HEAD 中不存在时（新增文件）reset 已让它退回未跟踪，
     * 此时跳过 checkout——否则 git 会以 `pathspec did not match` 失败。
     * 仓库尚无任何提交时无 HEAD 可比，只能 `rm --cached` 退回未跟踪。
     */
    suspend fun revertToHead(path: String): String {
        if (!hasHead()) return gitChecked("rm", "-q", "--cached", "--", path)
        gitChecked("reset", "-q", "HEAD", "--", path)
        return if (existsInHead(path)) gitChecked("checkout", "--", path) else ""
    }

    /**
     * 回退全部未暂存改动。pathspec `:/` 指仓库根，工作区是仓库子目录时也能覆盖全仓库改动
     * （`--  .` 只作用于当前目录）。已暂存的内容不受影响。
     */
    suspend fun revertAllWorktree(): String = gitChecked("checkout", "--", ":/")

    /**
     * 删除未跟踪的文件或目录（`git clean -f -d`）。`-d` 覆盖 status 折叠成一行的新目录；
     * 不带 `-x`，被 .gitignore 忽略的文件保持不动。这些文件从未进入版本库，删除后 git 无法恢复。
     */
    suspend fun deleteUntracked(path: String): String = gitChecked("clean", "-f", "-d", "--", validatePathspec(path))

    /**
     * 某个未跟踪目录下的未跟踪文件清单。`git status` 默认把新目录折叠成 `dir/` 一行，
     * 里面的文件不单独列出；UI 展开该目录时按需调用此方法，避免 `-uall` 在大目录下一次列出上千条。
     */
    suspend fun untrackedFilesIn(dir: String): List<String> {
        val raw = git("ls-files", "--others", "--exclude-standard", "--", dir)
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n').mapNotNull { it.removeSuffix("\r").trim().ifBlank { null } }
            .map { unquoteGitPath(it) }
    }

    /** 仓库是否已有提交（HEAD 可解析）。空仓库里 `reset HEAD` / `ls-tree HEAD` 都会失败。 */
    private suspend fun hasHead(): Boolean =
        runCatching { git("rev-parse", "--verify", "HEAD").trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /** 指定路径在 HEAD 提交中是否存在。 */
    private suspend fun existsInHead(path: String): Boolean =
        runCatching { git("ls-tree", "HEAD", "--", path).trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /**
     * 拉取：直接 `git pull`，凭据由容器 `credential.helper` 链自动注入——`store` 命中已有凭据秒过，
     * 未命中时自定义 helper 经文件 IPC 触发 app 弹窗回填，git 自动续跑（见 [CredentialRequestBridge]）。
     * 故不再在此预查 host 凭据：三端（UI/终端/AI）共用同一 helper 兜底，逻辑单一来源。remote 不存在
     * 或真实失败由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun pull(): String = gitChecked("pull")

    /**
     * 推送：有上游则 `git push`；当前分支无上游时自动 `git push --set-upstream <remote> <branch>` 首推建关联，
     * 仿 Win/Mac git 客户端「首次推送自动建上游」体验，避免用户撞到 `fatal: has no upstream branch` 原始报错。
     * remote 取 `git remote` 首个（多 remote 默认第一；无 remote 已被上层 hasRemote 门控挡掉）；
     * 分支取 `git rev-parse --abbrev-ref HEAD`。凭据仍由容器 credential.helper 链兜底注入。
     */
    suspend fun push(remote: String? = null): String {
        if (!remote.isNullOrBlank()) {
            val branch = git("rev-parse", "--abbrev-ref", "HEAD").removeSuffix("\r").trim()
                .takeIf { it.isNotBlank() && it != "HEAD" }
                ?: throw GitCommandFailureException("无法确定当前分支（处于 detached HEAD）")
            val hasUpstream = runCatching {
                git("config", "--get", "branch.${branch.trim()}.remote").trim()
            }.getOrDefault("").isNotBlank()
            val safeRemote = validateRemoteName(remote)
            return if (hasUpstream) gitChecked("push", safeRemote)
            else gitChecked("push", "--set-upstream", safeRemote, validateRef(branch))
        }
        val hasUpstream = runCatching { git("rev-parse", "--abbrev-ref", "@{upstream}").trim() }
            .getOrDefault("")
            .takeIf { it.isNotBlank() && it != "HEAD" && !it.startsWith("fatal") } != null
        if (hasUpstream) return gitChecked("push")
        val remoteName = git("remote").split('\n').firstOrNull { it.removeSuffix("\r").isNotBlank() }?.removeSuffix("\r")?.trim()
            ?: throw GitCommandFailureException("未配置远程仓库")
        val branch = git("rev-parse", "--abbrev-ref", "HEAD").removeSuffix("\r").trim()
            .takeIf { it.isNotBlank() && it != "HEAD" }
            ?: throw GitCommandFailureException("无法确定当前分支（处于 detached HEAD）")
        return gitChecked("push", "--set-upstream", validateRemoteName(remoteName), validateRef(branch))
    }

    /**
     * 当前是否为 master 分支的首次推送（即当前分支为 master 且尚未建立 upstream 跟踪关系）。
     * 供 UI 弹窗询问用户是否重命名为现代通用的 main 分支。
     */
    suspend fun isFirstPushOfMaster(): Boolean {
        val hasUpstream = runCatching { git("rev-parse", "--abbrev-ref", "@{upstream}").trim() }
            .getOrDefault("")
            .takeIf { it.isNotBlank() && it != "HEAD" && !it.startsWith("fatal") } != null
        if (hasUpstream) return false
        val branch = git("rev-parse", "--abbrev-ref", "HEAD").removeSuffix("\r").trim()
        return branch == "master"
    }

    /** 将当前 master 分支重命名为 main 并执行首次推送。 */
    suspend fun renameMasterToMainAndPush(remote: String? = null): String {
        renameBranch("master", "main")
        return push(remote)
    }

    /** 本地标签列表，按创建时间倒序（最新在前）。 */
    suspend fun listTags(): List<GitTag> = loadAllRefs().tags

    /**
     * 创建新分支。name 为新分支名；startPoint 为基准分支名（null/空 → 从当前 HEAD）；
     * checkout=true 则创建并切换（`git checkout -b`），否则仅创建不切换（`git branch`）。
     * 起点不存在或分支名非法时由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun createBranch(name: String, startPoint: String?, checkout: Boolean): String {
        val safeName = validateRef(name)
        val safeStart = startPoint?.takeIf { it.isNotBlank() }?.let { validateRef(it, "起点") }
        return if (checkout) {
            if (safeStart == null) gitChecked("checkout", "-b", safeName)
            else gitChecked("checkout", "-b", safeName, safeStart)
        } else {
            if (safeStart == null) gitChecked("branch", safeName)
            else gitChecked("branch", safeName, safeStart)
        }
    }

    /**
     * 安全删除本地分支（`git branch -d`）：仅删除已合并到上游的分支，未合并时 git 报错
     * 由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。当前分支不可删（git 自身拦截）。
     */
    suspend fun deleteBranch(name: String): String = gitChecked("branch", "-d", validateRef(name))

    /**
     * 重命名本地分支（`git branch -m <old> <new>`）。当前分支也可重命名：传单参数 `git branch -m <new>`
     * 重命名当前分支；这里统一用双参数形式，由上层保证 oldName 非空。名字非法或已存在时由 [gitChecked]
     * 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun renameBranch(oldName: String, newName: String): String =
        gitChecked("branch", "-m", validateRef(oldName), validateRef(newName))

    /**
     * 创建轻量标签（`git tag <name>`），指向当前 HEAD 或指定提交。
     */
    suspend fun createTag(name: String, commitHash: String? = null): String =
        if (commitHash.isNullOrBlank()) gitChecked("tag", validateRef(name, "标签"))
        else gitChecked("tag", validateRef(name, "标签"), validateRef(commitHash, "提交"))

    /**
     * 重置当前分支到指定提交。
     * [mode] 可以是 "soft" 或 "mixed"。
     */
    suspend fun resetToCommit(commitHash: String, mode: String = "mixed"): String {
        val safeMode = mode.lowercase().takeIf { it in setOf("soft", "mixed") }
            ?: throw GitCommandFailureException("非法 reset 模式：$mode")
        return gitChecked("reset", "--$safeMode", validateRef(commitHash, "提交"))
    }

    /**
     * 将忽略规则追加到工作区的 .gitignore 文件中。
     * 无论 .gitignore 是否已存在均可自动创建与追加；通过 engine 执行以同时兼容本地与远程模式。
     */
    suspend fun addToGitignore(pattern: String): String {
        val normalized = pattern.trim()
        if (normalized.isBlank()) return ""
        // 先检查 .gitignore 是否已有该规则
        val checkCmd = "grep -F -x -- ${shellQuote(normalized)} .gitignore"
        val checkResult = engine.runCommandSyncUnbounded(checkCmd, repoCwd())
        if (checkResult.exitCode == 0) return normalized // 已存在，无需重复追加

        // 不存在则通过 printf 安全追加（如果文件不存在则自动创建）
        val appendCmd = "printf '%s\\n' ${shellQuote(normalized)} >> .gitignore"
        val appendResult = engine.runCommandSyncUnbounded(appendCmd, repoCwd())
        if (appendResult.exitCode != 0) {
            throw GitCommandFailureException(appendResult.output.ifBlank { "写入 .gitignore 失败" })
        }
        return normalized
    }

    /**
     * 删除本地标签（`git tag -d <name>`）。不存在时由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun deleteTag(name: String): String = gitChecked("tag", "-d", validateRef(name, "标签"))

    /**
     * 删除远程分支（`git push <remote> --delete <branch>`）。ref 形如 `origin/feature`，拆出 remote 与分支名；
     * 无 remote 前缀时按 `origin` 兜底。会改远端，失败由 [gitChecked] 抛 [GitCommandFailureException]。
     */
    suspend fun deleteRemoteBranch(ref: String): String {
        val remote = validateRemoteName(ref.substringBefore('/', "origin"))
        val branch = validateRef(ref.substringAfter('/', ref))
        return gitChecked("push", remote, "--delete", branch)
    }

    /** 是否正在处于未完成的合并状态（MERGE_HEAD 存在）。 */
    private suspend fun hasMergeHead(): Boolean =
        runCatching { git("rev-parse", "-q", "--verify", "MERGE_HEAD").trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /**
     * 切换到指定分支或标签。branch 可以是本地分支名、远程分支名或 tag 名。
     * 远程分支用 `git checkout -b <local> <remote>` 创建本地跟踪分支，去掉远程前缀（如 origin/）。
     */
    suspend fun checkout(branch: String, isRemote: Boolean): String {
        return if (isRemote) {
            val safe = validateRef(branch)
            val localName = validateRef(safe.substringAfter('/', safe))
            gitChecked("checkout", "-b", localName, "--track", safe)
        } else {
            gitChecked("checkout", validateRef(branch))
        }
    }

    /**
     * 合并指定分支到当前分支。
     * [branch] 为目标分支名。
     * [noFf] 为 true 时即使可快进也强制生成合并提交（`--no-ff`）。
     * 遇到冲突或脏工作区时由 [gitChecked] 抛 [GitCommandFailureException]。
     */
    suspend fun mergeBranch(branch: String, noFf: Boolean = false): String {
        val safe = validateRef(branch)
        return if (noFf) gitChecked("merge", "--no-ff", safe)
        else gitChecked("merge", safe)
    }

    /**
     * 中止当前进行中的合并（`git merge --abort`）。
     */
    suspend fun abortMerge(): String = gitChecked("merge", "--abort")

    /**
     * 列出所有储藏记录。
     */
    suspend fun stashList(): List<GitStash> = withContext(Dispatchers.Default) {
        val raw = runCatching { git("stash", "list", "--pretty=format:%gd%x1f%s%x1f%ar") }
            .getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext emptyList()
        raw.split('\n').mapNotNull { line ->
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) return@mapNotNull null
            val parts = l.split('\u001f')
            if (parts.size < 3) null
            else GitStash(index = parts[0], message = parts[1], date = parts[2])
        }
    }

    /**
     * 储藏工作区改动。
     * [message] 可选说明；[includeUntracked] 为 true 时包含未跟踪文件（`-u`）。
     */
    suspend fun stashSave(message: String? = null, includeUntracked: Boolean = false): String {
        val args = mutableListOf("stash", "push")
        if (includeUntracked) args.add("-u")
        if (!message.isNullOrBlank()) {
            args.add("-m")
            args.add(message.trim())
        }
        return gitChecked(*args.toTypedArray())
    }

    /**
     * 弹出指定储藏（应用并删除），默认为最近的一条 `stash@{0}`。
     */
    suspend fun stashPop(index: String = "stash@{0}"): String =
        gitChecked("stash", "pop", validateStashRef(index))

    /**
     * 应用指定储藏（保留记录），默认为最近的一条 `stash@{0}`。
     */
    suspend fun stashApply(index: String = "stash@{0}"): String =
        gitChecked("stash", "apply", validateStashRef(index))

    /**
     * 丢弃指定储藏，默认为 `stash@{0}`。
     */
    suspend fun stashDrop(index: String = "stash@{0}"): String =
        gitChecked("stash", "drop", validateStashRef(index))

    /**
     * 清空所有储藏记录。
     */
    suspend fun stashClear(): String = gitChecked("stash", "clear")

    /**
     * 写入提交署名，**优先项目级**：当前工作区（~/workspace/.git/config）已有项目级署名时写 local，
     * 否则写 global（容器 `GIT_CONFIG_GLOBAL=/root/.hulicode/.gitconfig`，持久挂载，跨 rootfs 升级不丢）作默认。
     * 这样 UI 与终端 `git config user.name` 读到的同一份——优先项目级、无则退全局，对齐 git 自身解析顺序。
     * 空值跳过对应项不动现有配置。由 UI 在用户保存身份时显式调用。
     */
    suspend fun setUserIdentity(name: String, email: String) {
        setUserIdentity(name, email, local = null)
    }

    /** @param local true 写项目级 / false 写全局 / null 自动（已有本地配置写本地，否则写全局）。 */
    suspend fun setUserIdentity(name: String, email: String, local: Boolean?) {
        val scope = when (local) {
            true -> "--local"
            false -> "--global"
            null -> if (hasLocalConfig("user.name") || hasLocalConfig("user.email")) "--local" else "--global"
        }
        if (name.isNotBlank()) gitChecked("config", scope, "user.name", name)
        if (email.isNotBlank()) gitChecked("config", scope, "user.email", email)
    }

    /** 项目级 user.name（未配置返回空串）。 */
    suspend fun getLocalUserName(): String =
        runCatching { git("config", "--local", "--get", "user.name").trim() }.getOrDefault("").removeSuffix("\r")

    /** 项目级 user.email（未配置返回空串）。 */
    suspend fun getLocalUserEmail(): String =
        runCatching { git("config", "--local", "--get", "user.email").trim() }.getOrDefault("").removeSuffix("\r")

    /** 全局 user.name（未配置返回空串）。 */
    suspend fun getGlobalUserName(): String =
        runCatching { git("config", "--global", "--get", "user.name").trim() }.getOrDefault("").removeSuffix("\r")

    /** 全局 user.email（未配置返回空串）。 */
    suspend fun getGlobalUserEmail(): String =
        runCatching { git("config", "--global", "--get", "user.email").trim() }.getOrDefault("").removeSuffix("\r")

    /** 当前工作区是否有项目级（`--local`）配置值。非 git 仓库或无值时返回 false。 */
    private suspend fun hasLocalConfig(key: String): Boolean =
        runCatching { git("config", "--local", "--get", key).trim() }.getOrDefault("").isNotBlank()

    /** 读取 git 当前实际生效的 user.name（按 git 解析顺序：local→global→system），UI 回显与提交按钮判空用。失败返回空串。 */
    suspend fun getUserName(): String =
        runCatching { git("config", "--get", "user.name").trim() }.getOrDefault("").removeSuffix("\r")

    /** 读取 git 当前实际生效的 user.email（local→global→system），UI 回显与编辑框初值。失败返回空串。 */
    suspend fun getUserEmail(): String =
        runCatching { git("config", "--get", "user.email").trim() }.getOrDefault("").removeSuffix("\r")

    /**
     * 写入仓库地址 remote.origin.url，**仅写项目级**：remote.origin.url 是单个仓库的远端地址，
     * 与 user.name/email 这种「身份默认值」不同——它绝不该写 global。一旦写进 global，后续 `git clone`
     * 任何新仓库时，git 会同时解析出全局与 clone 写入的 local 两个 origin.url，导致 fetch 走全局旧值、
     * push 出现多条指向不同仓库的条目（实测复现），clone 下来的仓库 fetch 到的是错误仓库。
     *
     * 故此处始终写 `--local`（当前工作区须是 git 仓库），非仓库时抛 [GitCommandFailureException] 提示用户，
     * 不再退到 global 兑底。同时顺手清掉全局可能残留的 remote.origin.url（历史版本误写下的），一次性消除污染。
     */
    suspend fun setRepoUrl(url: String) {
        if (url.isNotBlank()) {
            gitChecked("config", "--local", "remote.origin.url", url)
        } else {
            // 空值删除 local 的 remote.origin.url，git config --unset 对不存在的 key 返回非零但不影响其它配置
            runCatching { gitChecked("config", "--local", "--unset", "remote.origin.url") }
        }
        // 清除全局残留的 remote.origin.url（历史误写），避免污染后续 git clone 等命令。
        runCatching { git("config", "--global", "--unset", "remote.origin.url") }
    }

    /** 读取 git 当前实际生效的 remote.origin.url（local→global→system），UI 回显与编辑框初值。失败返回空串。 */
    suspend fun getRepoUrl(): String =
        runCatching { git("config", "--get", "remote.origin.url").trim() }.getOrDefault("").removeSuffix("\r")

    /**
     * 读取指定 ref（提交/分支/标签）下某文件的完整内容（`git show <ref>:<path>`）。
     * 用于提交文件 diff：取 `<hash>^:<path>`（改动前）与 `<hash>:<path>`（改动后）对比。
     * 文件在指定 ref 不存在时（如新增文件的首个提交）git 报错输出 `fatal:`，此处检测到即返回空串，
     * 上层据空串判定为「新增/删除」，整个文件按全增或全删呈现。
     */
    suspend fun showFileContent(ref: String, path: String): String {
        val safeRef = validateRef(ref.trim().removeSuffix("^"), "提交") +
            if (ref.trim().endsWith("^")) "^" else ""
        val safePath = validatePathspec(path)
        if (refBlobSize("$safeRef:$safePath") > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val out = git("show", "--no-textconv", "$safeRef:$safePath")
        // git show 对不存在的路径输出 fatal 到 stderr，runCommandSync 合并了 stdout+stderr。
        // 检测到 fatal 前缀视为该版本无此文件，返回空串让 diff 按全增/全删处理。
        return if (out.startsWith("fatal:") || out.startsWith("error:")) "" else out
    }

    /** 指定 ref 下文件（`<ref>:<path>` / `:<path>`）的字节数；取不到（不存在/非法 ref）时返回 0。 */
    private suspend fun refBlobSize(spec: String): Long =
        runCatching { git("cat-file", "-s", spec).trim().toLong() }.getOrDefault(0L)

    /**
     * 读取工作区当前文件内容。用于工作区改动 diff：与 `HEAD:<path>` 对比看出未暂存的改动。
     * 文件不存在或读取失败返回空串。
     *
     * 本地模式工作区就在 app 私有目录，直接用 [java.io.File] 读最快；远程 SSH 模式下
     * [WorkspaceRepository.currentPath] 是远端绝对路径，本地 File 读不到（会静默变空串，
     * diff 显示成整文件删除），故退回在执行后端里 `cat` 取内容。
     */
    suspend fun worktreeFileContent(path: String): String {
        val safePath = validatePathspec(path)
        val local = withContext(Dispatchers.IO) {
            runCatching {
                val root = java.io.File(repoCwd()).canonicalFile
                java.io.File(root, safePath).canonicalFile
                    .takeIf { it.path == root.path || it.path.startsWith(root.path + java.io.File.separator) }
                    ?.takeIf { it.isFile }
                    ?.also { if (it.length() > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException() }
                    ?.readText()
            }.getOrElse { e ->
                if (e is GitOutputTooLargeException) throw e
                null
            }
        }
        if (local != null) return local
        val result = engine.runCommandSyncUnbounded(
            "cat -- ${shellQuote(safePath)}",
            repoCwd()
        )
        if (result.outputTruncated) throw GitOutputTooLargeException()
        return if (result.exitCode == 0) result.output else ""
    }

    /** 读取暂存区当前文件内容（index）。文件尚未暂存时返回空串。 */
    suspend fun indexFileContent(path: String): String {
        val safePath = validatePathspec(path)
        if (refBlobSize(":$safePath") > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val out = git("show", "--no-textconv", ":$safePath")
        return if (out.startsWith("fatal:") || out.startsWith("error:")) "" else out
    }

    /**
     * 对单个 shell 参数做单引号转义。含「安全字符」之外的字符（空格、`|`、`$`、反引号、`*` 等）时
     * 整体包单引号，内嵌单引号用 `'\''` 关闭-转义-重开。格式串（带 `|`、`%(...)`）、含空格路径、
     * 提交消息均由此安全传递。注意 `|` 是 shell 管道符，**不可**列入安全集。
     */
    private fun shellQuote(arg: String): String {
        if (arg.isEmpty()) return "''"
        if (arg.all { it.isLetterOrDigit() || it in "_.@/:=+,%-" }) return arg
        return "'" + arg.replace("'", "'\\''") + "'"
    }
}

/**
 * porcelain v1 / ls-files / diff-tree 对含引号、反斜杠、空格或控制字符的路径会整体加引号并做
 * C 风格转义（如 `"a\"b.txt"`、`"a\tb.txt"`、八进制 `\NNN`），这里做反向解析还原真实路径。
 * 未加引号的普通路径原样返回。
 *
 * 八进制转义是**逐字节**的：一个汉字三个字节会转成三段 `\NNN`，逐段 `toChar()` 只能得到
 * 三个 Latin-1 字符（即乱码），故连续的 `\NNN` 先攒成字节序列再整体按 UTF-8 解码。
 */
internal fun unquoteGitPath(raw: String): String {
    if (!raw.startsWith("\"")) return raw
    val inner = raw.removeSurrounding("\"")
    val sb = StringBuilder(inner.length)
    var i = 0
    while (i < inner.length) {
        val c = inner[i]
        if (c != '\\' || i + 1 >= inner.length) {
            sb.append(c)
            i += 1
            continue
        }
        if (inner[i + 1] in '0'..'7') {
            val bytes = mutableListOf<Byte>()
            while (i + 1 < inner.length && inner[i] == '\\' && inner[i + 1] in '0'..'7') {
                val octal = inner.substring(i + 1, minOf(i + 4, inner.length)).takeWhile { it in '0'..'7' }
                if (octal.length != 3) break
                bytes.add(octal.toInt(8).toByte())
                i += 4
            }
            if (bytes.isEmpty()) {
                sb.append(c)
                i += 1
            } else {
                sb.append(String(bytes.toByteArray(), Charsets.UTF_8))
            }
            continue
        }
        val decoded = when (inner[i + 1]) {
            'a' -> '\u0007'
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'v' -> '\u000B'
            '"' -> '"'
            '\\' -> '\\'
            else -> null
        }
        if (decoded == null) {
            sb.append(c)
            i += 1
        } else {
            sb.append(decoded)
            i += 2
        }
    }
    return sb.toString()
}

/** 解析 `find . -name .git` 相对输出为以 [root] 为前缀的仓库路径（纯逻辑，供单测）。 */
internal fun parseScanReposOutput(output: String, root: String): List<String> {
    val clean = root.trimEnd('/')
    return output.lineSequence()
        .map { it.trim().removeSuffix("\r") }
        .filter { it.endsWith("/.git") || it == "./.git" }
        .map { line ->
            val dir = line.removeSuffix("/.git")
            when {
                dir == "." || dir.isBlank() -> clean
                dir.startsWith("./") -> "$clean/${dir.removePrefix("./")}"
                else -> dir
            }
        }
        .filter { it.isNotBlank() }
        .distinct()
        .sorted()
        .toList()
}
