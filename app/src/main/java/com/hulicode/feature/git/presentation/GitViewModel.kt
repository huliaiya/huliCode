package com.hulicode.feature.git.presentation

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.LineDiff
import com.hulicode.feature.agent.domain.session.ActiveSessionStore
import com.hulicode.feature.agent.domain.session.SessionRepoStore
import com.hulicode.feature.agent.domain.session.SessionRepoAutoBinder
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.workflow.AgentWorkflow
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import com.hulicode.feature.execution.domain.RemoteSshConnection
import com.hulicode.feature.git.domain.GitCommandFailureException
import com.hulicode.feature.git.domain.GitOutputTooLargeException
import com.hulicode.feature.git.domain.GitErrorMessage
import com.hulicode.feature.git.domain.GitRepository
import com.hulicode.feature.git.domain.model.GitBranch
import com.hulicode.feature.git.domain.model.GitCommit
import com.hulicode.feature.git.domain.model.GitFileChange
import com.hulicode.feature.git.domain.model.GitGraph
import com.hulicode.feature.git.domain.model.GitStash
import com.hulicode.feature.git.domain.model.GitStatus
import com.hulicode.feature.git.domain.model.GitTab
import com.hulicode.feature.git.domain.model.GitTag
import com.hulicode.feature.git.domain.model.GitPlatform
import com.hulicode.feature.git.domain.model.GitRemoteInfo
import com.hulicode.feature.git.domain.model.GitRemoteUrlParser
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.git.presentation.component.DiffData
import com.hulicode.feature.git.presentation.component.DiffRow
import com.hulicode.feature.git.presentation.component.highlightCode
import com.hulicode.feature.git.presentation.component.inferSyntaxLanguage
import com.hulicode.feature.settings.data.repository.ThemeSettingsRepository
import com.hulicode.feature.settings.domain.model.AppThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Git 页的 UI 状态与操作。
 *
 * 进入页面即 [refresh] 并发拉取 status/graph/remote，随后异步拉取全量分支/标签；每个写操作
 * （暂存/提交/拉取/推送）执行后自动刷新并通过 [GitUiState.toast] 反馈。[GitUiState.busy]
 * 守卫防止并发写操作相互踩踏。
 */
private fun GitGraph.toGitCommits() =
    commits.map { GitCommit(it.hash, it.shortHash, it.author, it.date, it.message) }

@HiltViewModel
class GitViewModel @Inject constructor(
    private val repository: GitRepository,
    @param:ApplicationContext private val context: Context,
    private val themeSettings: ThemeSettingsRepository,
    private val agentWorkflow: AgentWorkflow,
    private val activeSessionStore: ActiveSessionStore,
    private val sessionUseCase: SessionUseCase,
    private val sessionRepoStore: SessionRepoStore,
    private val workspaceRepository: WorkspaceRepository,
    private val remoteSshConnection: RemoteSshConnection,
    private val credentialRepository: CredentialRepository,
    private val repoAutoBinder: SessionRepoAutoBinder
) : ViewModel() {

    private companion object {
        const val TAG = "GitViewModel"
        /** diff 行数上限：超过则跳过 LCS，避免移动端 O(n·m) 内存压力。与 FileTools 对齐。 */
        const val MAX_DIFF_LINES = 2000
        /** 单行长度上限：超长单行（如压缩的 JSON）渲染会撑爆 Compose Constraints，直接降级提示。 */
        const val MAX_DIFF_LINE_LENGTH = 2000
        /** diff 两侧内容的来源标记，只进 [DiffData.oldRef]/[DiffData.newRef] 供排查，不展示给用户。 */
        const val REF_WORKTREE = "worktree"
        const val REF_INDEX = "index"
        const val REF_EMPTY = "empty"
    }

    data class GitUiState(
        val loading: Boolean = true,
        val notARepo: Boolean = false,
        val status: GitStatus? = null,
        val branches: List<GitBranch> = emptyList(),
        val commits: List<GitCommit> = emptyList(),
        /** 拓扑图视图：提交（含父哈希）+ 引用 + 泳道布局，供 LogTab 绘制彩色分支连线。 */
        val graph: GitGraph = GitGraph.EMPTY,
        val tags: List<GitTag> = emptyList(),
        val tab: GitTab = GitTab.STATUS,
        val busy: Boolean = false,
        val toast: String? = null,
        /** 是否已配置远程仓库，控制拉取/推送按钮可用性。 */
        val hasRemote: Boolean = false,
        /** 是否已配置全局署名 user.name（git config --global），控制提交按钮可用性；无署名提交会成为失败提交。 */
        val hasIdentity: Boolean = false,
        /** 工作区里发现的 git 仓库路径列表（根 + 一层子目录）。 */
        val repos: List<String> = emptyList(),
        /** 当前选中的 git 仓库路径；null 表示未选中（工作区根 + 子目录都非仓库）。 */
        val currentRepo: String? = null,
        /** 工作区根的一层直接子目录（仓库选择弹窗展示扫描范围）。 */
        val subdirs: List<String> = emptyList(),
        /** 当前工作区根路径（仓库选择弹窗的基准目录）。 */
        val workspaceRoot: String = "",
        /** 是否显示仓库选择弹窗。 */
        val repoPickerVisible: Boolean = false,
        /** 当前在详情弹层中查看的提交 hash；null 表示未打开。 */
        val commitDetailHash: String? = null,
        /** 已懒加载的提交文件清单，按 hash 缓存。 */
        val commitFiles: Map<String, List<GitFileChange>> = emptyMap(),
        /** 正在加载文件清单的提交 hash。 */
        val loadingCommit: String? = null,
        /** 正在分页加载更旧的提交（滚动到底触发）。不置 busy，避免阻塞写操作。 */
        val graphLoadingMore: Boolean = false,
        /** 全量分支/标签是否已加载（进入页面即后台拉取，不阻塞首屏；切 BRANCHES tab 时未完成则继续等）。 */
        val branchesLoaded: Boolean = false,
        /** 正在加载全量分支/标签。 */
        val branchesLoading: Boolean = false,
        /** 储藏列表。 */
        val stashes: List<GitStash> = emptyList(),
        /** 正在加载储藏列表。 */
        val stashesLoading: Boolean = false,
        /** 正在切换分支。 */
        val checkoutLoading: String? = null,
        /** 已展开的未跟踪目录 → 其下未跟踪文件清单。git status 把新目录折叠成一行，展开时按需查询。 */
        val untrackedDirFiles: Map<String, List<String>> = emptyMap(),
        /** 正在展开的未跟踪目录路径。 */
        val untrackedDirLoading: String? = null,
        /** 正在生成提交信息。 */
        val generatingCommitMessage: Boolean = false,
        /** 是否显示 diff 全屏页；进入即置 true，diffData 为 null 时页内显示加载中。 */
        val diffVisible: Boolean = false,
        /** 正在查看 diff 的文件路径；加载中（diffData 为 null）时供顶栏显示文件名。 */
        val diffPath: String? = null,
        /** diff 视图数据；非 null 时 diff 页渲染内容。 */
        val diffData: DiffData? = null,
        /** 当前会话 id；Git 页的所有仓库操作都绑定到它。 */
        val sessionId: String? = null,
        /** 当前会话绑定的主仓库路径（null 表示未绑定主仓库）。 */
        val sessionRepoPath: String? = null,
        /** 当前会话附加绑定的仓库路径（一个对话可绑定多个仓库，主仓库之外）。 */
        val extraRepoPaths: List<String> = emptyList(),
        /** 当前会话的工作区根（克隆目标、仓库选择扫描范围）。 */
        val sessionWorkspaceRoot: String = "",
        /** 其他同样绑定该仓库路径的根源会话数量（> 0 提示共享仓库）。 */
        val sharedRepoCount: Int = 0,
        /** 当前远程的平台解析结果（平台图标、网页链接、合并请求入口）。 */
        val platform: com.hulicode.feature.git.domain.model.GitRemoteRef? = null,
        /** 当前仓库的全部远程。 */
        val remotes: List<GitRemoteInfo> = emptyList(),
        /** 当前分支名（合并请求链接需要）。 */
        val currentBranch: String = "",
        /** 仓库选择弹窗扫描到的候选仓库路径。 */
        val pickerCandidates: List<String> = emptyList(),
        val pickerScanning: Boolean = false,
        /** 是否显示解绑确认弹窗。 */
        val showUnbindConfirm: Boolean = false,
        /** 是否显示远程仓库编辑弹窗。 */
        val remoteEditorVisible: Boolean = false,
        val editingRemote: GitRemoteInfo? = null,
        /** 推送时多远程选择弹窗。 */
        val pushRemotePickerVisible: Boolean = false,
        /** 远程地址匹配到多个账号时的账号选择弹窗。 */
        val accountPickerVisible: Boolean = false,
        val accountPickerCandidates: List<GitCredential> = emptyList(),
        val accountPickerHost: String = ""
    )

    private val _state = MutableStateFlow(GitUiState())
    val state: StateFlow<GitUiState> = _state.asStateFlow()
    private var refreshJob: Job? = null

    init {
        viewModelScope.launch {
            activeSessionStore.current
                .flatMapLatest { id ->
                    if (id.isNullOrBlank()) flowOf(null)
                    else sessionUseCase.observeSession(id)
                }
                .map { session ->
                    Triple(
                        session?.id,
                        session?.repoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() },
                        session?.extraRepoPaths.orEmpty()
                    )
                }
                .distinctUntilChanged()
                .collectLatest { (sid, repoPath, extras) -> applySession(sid, repoPath, extras) }
        }
    }

    private var sessionEmissionObserved = false

    /** 切换会话/仓库绑定时重置上一会话的展示状态，避免旧仓库的未提交改动与暂存状态串到新会话。 */
    private suspend fun applySession(sessionId: String?, repoPath: String?, extraRepoPaths: List<String>) {
        val previous = _state.value
        val firstEmission = !sessionEmissionObserved
        sessionEmissionObserved = true
        val bindingChanged = firstEmission || previous.sessionId != sessionId || previous.sessionRepoPath != repoPath
        repository.setSessionRepoPaths(repoPath, extraRepoPaths)
        if (!bindingChanged) {
            // 只增删附加绑定：不重置当前查看仓库的状态，只同步绑定列表。
            _state.update {
                it.copy(
                    extraRepoPaths = extraRepoPaths,
                    repos = repository.boundRepoPaths,
                    currentRepo = it.currentRepo?.takeIf { repo -> repo in repository.boundRepoPaths }
                        ?: repoPath
                )
            }
            return
        }
        repository.setRepoPath(repoPath)
        _state.update {
            it.copy(
                sessionId = sessionId,
                sessionRepoPath = repoPath,
                extraRepoPaths = extraRepoPaths,
                sessionWorkspaceRoot = resolveWorkspaceRoot(sessionId),
                sharedRepoCount = 0,
                platform = null,
                remotes = emptyList(),
                currentBranch = "",
                currentRepo = repoPath,
                repos = repository.boundRepoPaths
            )
        }
        if (bindingChanged) {
            _state.update {
                it.copy(
                    loading = true,
                    notARepo = false,
                    status = null,
                    graph = GitGraph.EMPTY,
                    commits = emptyList(),
                    branches = emptyList(),
                    tags = emptyList(),
                    stashes = emptyList(),
                    stashesLoading = false,
                    hasRemote = false,
                    branchesLoaded = false,
                    branchesLoading = false,
                    untrackedDirFiles = emptyMap(),
                    untrackedDirLoading = null,
                    commitDetailHash = null,
                    commitFiles = emptyMap(),
                    diffVisible = false,
                    diffPath = null,
                    diffData = null
                )
            }
            refresh()
        }
    }

    private suspend fun resolveWorkspaceRoot(sessionId: String?): String {
        val session = sessionId?.let { runCatching { sessionUseCase.getSessionById(it) }.getOrNull() }
            ?: return ""
        val ws = session.workspaceRef?.let { workspaceRepository.resolveWorkspace(it) }
            ?: workspaceRepository.resolveLegacyWorkspace(session.workspacePath)
        return ws?.path ?: session.workspacePath
    }

    private suspend fun resolveWorkspace(sessionId: String?): com.hulicode.core.workspace.model.Workspace? {
        val session = sessionId?.let { runCatching { sessionUseCase.getSessionById(it) }.getOrNull() }
            ?: return null
        return session.workspaceRef?.let { workspaceRepository.resolveWorkspace(it) }
            ?: workspaceRepository.resolveLegacyWorkspace(session.workspacePath)
    }

    /** 计算当前会话的专属工作目录（克隆目标与未绑定时的默认初始化目录）。 */
    private suspend fun sessionWorkspaceDir(sessionId: String): String? {
        val session = sessionUseCase.getSessionById(sessionId) ?: return null
        val workspace = resolveWorkspace(sessionId)
        sessionRepoStore.create(workspace, sessionId)?.let { return it }
        val root = (workspace?.path ?: session.workspacePath).trimEnd('/')
        if (root.isBlank()) return null
        val safe = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        val path = "$root/.hulicode-session-repos/$safe"
        runCatching { repository.ensureDirectory(path) }
        return path
    }

    /** 仓库快照：并发拉取 status/graph/remote（+可选 identity）的结果。不含全量分支/标签——
     * 那些在 [refresh] 成功后异步拉取（[loadBranches]），避免阻塞首屏。
     * graph 的 refs 标注只用本地分支（[repository.localRefsOnly]，亚秒级），远程/标签标注由 [loadBranches] 补全。 */
    private data class RepoSnapshot(
        val status: GitStatus,
        val graph: GitGraph,
        val hasRemote: Boolean,
        val hasIdentity: Boolean = false,
        val untrackedDirFiles: Map<String, List<String>> = emptyMap()
    )

    /** 并发拉取轻量快照：status + graph(本地 refs) + remote + 可选 identity。 */
    private suspend fun loadSnapshot(includeIdentity: Boolean): RepoSnapshot = coroutineScope {
        val s = async { repository.status() }
        val localRefs = async { repository.localRefsOnly() }
        val r = async { repository.hasRemote() }
        val id = async { if (includeIdentity) repository.getUserName().isNotBlank() else false }
        val g = async { repository.graph(refs = localRefs.await()) }
        val status = s.await()
        RepoSnapshot(status, g.await(), r.await(), id.await(), reloadExpandedUntrackedDirs(status))
    }

    /**
     * 刷新后重查已展开的未跟踪目录，保住展开态。只保留仍出现在 [GitStatus.untracked] 里的目录——
     * 目录被暂存或删除后就不该再留着陈旧的文件列表。
     */
    private suspend fun reloadExpandedUntrackedDirs(status: GitStatus): Map<String, List<String>> {
        val dirs = _state.value.untrackedDirFiles.keys.filter { it in status.untracked }
        if (dirs.isEmpty()) return emptyMap()
        return coroutineScope {
            dirs.map { dir -> dir to async { repository.untrackedFilesIn(dir) } }
                .associate { (dir, deferred) -> dir to deferred.await() }
        }
    }

    fun setTab(tab: GitTab) {
        _state.update { it.copy(tab = tab) }
        // 兜底：进入页面即已异步加载；若尚未开始/完成（如加载失败后重进），切 tab 时再补一次。
        if (tab == GitTab.BRANCHES && !_state.value.branchesLoaded && !_state.value.branchesLoading) {
            loadBranches()
        }
    }

    /**
     * 加载全量分支/标签（进入页面 [refresh] 成功后即触发，无需等切 BRANCHES tab）。
     * 一次 [repository.loadAllRefs] 拉取，填充 branches/tags 并用全量 refs 更新 graph 的标注。
     * 不置 busy，只读不阻塞写操作。已加载过则跳过；写操作后需手动调 [refreshBranchesIfLoaded] 同步。
     */
    fun loadBranches() {
        if (_state.value.branchesLoading || _state.value.branchesLoaded) return
        val capturedRepo = _state.value.currentRepo
        val capturedSession = _state.value.sessionId
        _state.update { it.copy(branchesLoading = true) }
        viewModelScope.launch {
            try {
                val allRefs = repository.loadAllRefs()
                if (_state.value.currentRepo != capturedRepo || _state.value.sessionId != capturedSession) return@launch
                // 用全量 refs 更新 graph 标注（远程分支+标签补全）。
                val graph = repository.graphAppend(_state.value.graph.commits, allRefs.refsByCommit)
                val commits = graph.toGitCommits()
                _state.update {
                    it.copy(branches = allRefs.branches, tags = allRefs.tags, graph = graph, commits = commits, branchesLoading = false, branchesLoaded = true)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载分支列表失败", e)
                _state.update { it.copy(branchesLoading = false, toast = context.getString(R.string.git_toast_load_branches_failed, e.message)) }
            }
        }
    }

    /**
     * 写操作后同步刷新已加载的分支/标签（若已加载过）。未加载过则不主动拉，保持延迟加载语义。
     */
    private fun refreshBranchesIfLoaded() {
        if (!_state.value.branchesLoaded) return
        val capturedRepo = _state.value.currentRepo
        viewModelScope.launch {
            try {
                val allRefs = repository.loadAllRefs()
                if (_state.value.currentRepo != capturedRepo) return@launch
                _state.update { it.copy(branches = allRefs.branches, tags = allRefs.tags) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "刷新分支列表失败", e)
            }
        }
    }

    fun refresh() {
        if (_state.value.busy) return
        // 容器未就绪时不执行 git 命令，直接提示用户去终端页完成初始化，避免误显示"非 Git 仓库"。
        repository.notReadyHint()?.let { hint ->
            _state.update { it.copy(loading = false, toast = hint) }
            return
        }
        _state.update { it.copy(loading = true, toast = null) }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                val sid = _state.value.sessionId
                var boundRepo = _state.value.sessionRepoPath
                val wsRoot = resolveWorkspaceRoot(sid)
                // 打开 Git 页兜底：未绑/失效且会话目录下恰好一个仓库时自动绑定并立即显示。
                if ((boundRepo.isNullOrBlank() || !repository.isGitRepo(boundRepo.orEmpty())) && sid != null) {
                    repoAutoBinder.bindExistingIfUnique(sid, wsRoot)?.let { auto ->
                        boundRepo = auto
                        repository.setSessionRepoPath(auto)
                        _state.update { it.copy(sessionRepoPath = auto) }
                    }
                }
                val subdirs = repository.listSubdirectoriesAt(wsRoot)
                // 多仓库绑定：当前查看的仓库可以是附加绑定；失效/未选时回退主仓库，
                // 主仓库为空但有附加绑定时直接看第一个附加仓库，不显示空状态。
                val boundPaths = (listOfNotNull(boundRepo?.takeIf { it.isNotBlank() }) +
                    _state.value.extraRepoPaths).distinct()
                val preferred = _state.value.currentRepo?.takeIf { it in boundPaths }
                val bound = preferred?.takeIf { repository.isGitRepo(it) }
                    ?: boundPaths.firstOrNull { repository.isGitRepo(it) }
                    ?: preferred ?: boundPaths.firstOrNull()
                repository.setSessionRepoPaths(boundRepo, _state.value.extraRepoPaths)
                repository.setRepoPath(bound)
                if (bound.isNullOrBlank()) {
                    _state.update { it.copy(
                        loading = false, notARepo = true, repos = emptyList(), subdirs = subdirs,
                        workspaceRoot = wsRoot, currentRepo = null, status = null, graph = GitGraph.EMPTY,
                        commits = emptyList(), branches = emptyList(), tags = emptyList(), hasRemote = false,
                        platform = null, remotes = emptyList(), currentBranch = "", sharedRepoCount = 0,
                        branchesLoaded = false, branchesLoading = false, untrackedDirFiles = emptyMap()
                    ) }
                    return@launch
                }
                if (!repository.isGitRepo(bound)) {
                    _state.update { it.copy(
                        loading = false, notARepo = true, repos = emptyList(), subdirs = subdirs,
                        workspaceRoot = wsRoot, currentRepo = null, status = null, graph = GitGraph.EMPTY,
                        commits = emptyList(), branches = emptyList(), tags = emptyList(), hasRemote = false,
                        platform = null, remotes = emptyList(), currentBranch = "", sharedRepoCount = 0,
                        branchesLoaded = false, branchesLoading = false, untrackedDirFiles = emptyMap()
                    ) }
                    return@launch
                }
                val snap = loadSnapshot(includeIdentity = true)
                val remotes = repository.listRemotes().map { (name, url) ->
                    GitRemoteInfo(name, url, GitRemoteUrlParser.parse(url))
                }
                val primary = remotes.firstOrNull { it.name == "origin" } ?: remotes.firstOrNull()
                val branch = repository.currentBranch()
                val shared = sid?.let { runCatching { sessionUseCase.countSessionsSharingRepo(bound, it) }.getOrDefault(0) } ?: 0
                val commits = snap.graph.toGitCommits()
                _state.update {
                    it.copy(
                        loading = false, notARepo = false, status = snap.status, commits = commits,
                        graph = snap.graph, hasRemote = snap.hasRemote, hasIdentity = snap.hasIdentity,
                        untrackedDirFiles = snap.untrackedDirFiles, branchesLoaded = false, branchesLoading = false,
                        branches = emptyList(), tags = emptyList(), repos = boundPaths, subdirs = subdirs,
                        workspaceRoot = wsRoot, currentRepo = bound, remotes = remotes,
                        platform = primary?.ref, currentBranch = branch, sharedRepoCount = shared
                    )
                }
                // 页面已打开：后台拉取全量分支/标签，用户切到 BRANCHES tab 时无需再等。
                loadBranches()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "刷新失败", e)
                _state.update { it.copy(loading = false, toast = context.getString(R.string.git_toast_refresh_failed, e.message)) }
            }
        }
    }

    /** 执行一个写操作：置 busy → 跑命令 → 刷新 → 反馈。操作间互斥。 */
    private fun runAction(
        @StringRes nameRes: Int,
        action: suspend () -> String,
        onComplete: (suspend () -> Unit)? = null
    ) {
        if (_state.value.busy) return
        val capturedRepo = _state.value.currentRepo
        val capturedSession = _state.value.sessionId
        _state.update { it.copy(busy = true, toast = null) }
        viewModelScope.launch {
            val name = context.getString(nameRes)
            val msg = try {
                if (_state.value.currentRepo != capturedRepo || _state.value.sessionId != capturedSession ||
                    capturedRepo !in repository.boundRepoPaths) {
                    throw GitCommandFailureException("仓库已切换，操作已取消")
                }
                action()
                context.getString(R.string.git_toast_action_success, name)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "${name}失败", e)
                val reason = (e as? GitCommandFailureException)?.output ?: e.message
                context.getString(R.string.git_toast_action_failed, name, GitErrorMessage.friendly(context, reason ?: ""))
            }
            // 刷新以反映新状态；失败也刷新，让 UI 与仓库一致。
            try {
                if (repository.isRepo()) {
                    val snap = loadSnapshot(includeIdentity = false)
                    val commits = snap.graph.toGitCommits()
                    val branch = repository.currentBranch()
                    _state.update { it.copy(busy = false, status = snap.status, commits = commits, graph = snap.graph, hasRemote = snap.hasRemote, untrackedDirFiles = snap.untrackedDirFiles, notARepo = false, toast = msg, currentBranch = branch) }
                    refreshBranchesIfLoaded()
                    onComplete?.invoke()
                } else {
                    _state.update { it.copy(busy = false, notARepo = true, toast = msg) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(busy = false, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
            }
        }
    }

    fun stage(path: String) = runAction(R.string.git_stage, { repository.stage(path) })
    fun unstage(path: String) = runAction(R.string.git_unstage, { repository.unstage(path) })
    fun stageAll() = runAction(R.string.git_action_stage_all, { repository.stageAll() })
    fun unstageAll() = runAction(R.string.git_action_unstage_all, { repository.unstageAll() })

    /**
     * 回退单个文件的改动。[staged] 为 true 时连已暂存内容一起还原到上次提交，否则只回退未暂存改动
     * （被删除的文件由此取回）。改动未提交过，回退后无法再找回，故 UI 侧须先二次确认。
     */
    fun revertFile(path: String, staged: Boolean) =
        runAction(R.string.git_action_revert, {
            if (staged) repository.revertToHead(path) else repository.revertWorktree(path)
        })

    /** 回退全部未暂存改动，已暂存内容保持不动。 */
    fun revertAllUnstaged() = runAction(R.string.git_action_revert_all, { repository.revertAllWorktree() })

    /** 删除未跟踪的文件或目录。这些文件从未提交过，删除后 git 无法恢复。 */
    fun deleteUntracked(path: String) =
        runAction(R.string.git_action_delete_file, { repository.deleteUntracked(path) })

    /**
     * 展开/收起一个折叠的未跟踪目录（`git status` 把新目录显示成 `dir/` 一行）。展开时按需查询目录下
     * 未跟踪文件，使其可单独查看差异或删除。不置 busy——只读查询不该阻塞写操作。
     */
    fun toggleUntrackedDir(dir: String) {
        if (dir in _state.value.untrackedDirFiles) {
            _state.update { it.copy(untrackedDirFiles = it.untrackedDirFiles - dir) }
            return
        }
        if (_state.value.untrackedDirLoading != null) return
        _state.update { it.copy(untrackedDirLoading = dir) }
        viewModelScope.launch {
            val files = try {
                repository.untrackedFilesIn(dir)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载未跟踪目录失败: $dir", e)
                emptyList()
            }
            _state.update {
                it.copy(untrackedDirFiles = it.untrackedDirFiles + (dir to files), untrackedDirLoading = null)
            }
        }
    }
    fun commit(message: String, amend: Boolean = false) =
        runAction(R.string.git_action_commit, { repository.commit(message, amend) })

    /**
     * 调用 AI 根据暂存差异生成提交信息。
     */
    fun generateCommitMessage(onResult: (String) -> Unit) {
        if (_state.value.generatingCommitMessage) return
        _state.update { it.copy(generatingCommitMessage = true) }
        viewModelScope.launch {
            try {
                val diff = repository.diffForCommitMessage()
                if (diff.isBlank()) {
                    _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_no_diff_for_commit)) }
                    return@launch
                }
                val message = agentWorkflow.generateCommitMessage(diff)
                _state.update { it.copy(generatingCommitMessage = false) }
                if (!message.isNullOrBlank()) {
                    onResult(message)
                } else {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_generate_commit_failed)) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "生成提交信息异常", e)
                _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_generate_commit_failed)) }
            }
        }
    }
    /** 在当前会话绑定的仓库（或会话专属目录）执行 `git init`。 */
    fun initRepo() {
        val sid = _state.value.sessionId
        if (sid.isNullOrBlank()) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_action_failed, context.getString(R.string.git_action_init), context.getString(R.string.git_empty_title))) }
            return
        }
        var switchedFrom: String? = null
        var boundTarget: String? = null
        runAndRefresh(R.string.git_action_init, successMessage = {
            val targetName = boundTarget?.substringAfterLast('/')?.ifBlank { boundTarget } ?: ""
            val old = switchedFrom
            if (old != null) context.getString(
                R.string.git_bind_switched, targetName,
                old.substringAfterLast('/').ifBlank { old }
            ) else context.getString(R.string.git_bind_success, targetName)
        }) {
            val sessionWs = sessionWorkspaceDir(sid) ?: error(context.getString(R.string.git_session_workspace_unavailable))
            val bound = _state.value.sessionRepoPath?.takeIf { it.isNotBlank() }
            val target = when {
                bound == null -> sessionWs
                !repository.isGitRepo(bound) -> bound
                bound.startsWith("${resolveWorkspaceRoot(sid).trimEnd('/')}/.hulicode-session-repos/") -> bound
                else -> sessionWs
            }
            if (bound != null && bound != target && repository.isGitRepo(bound)) switchedFrom = bound
            repository.ensureDirectory(target)
            repository.initRepoAt(target)
            if (!repository.isGitRepo(target)) error(context.getString(R.string.git_bind_failed_not_repo, target))
            runCatching { repository.ensureInitialCommit(target) }
                .onFailure { FileLogger.w(TAG, "初始提交失败（仓库已绑定）: ${it.message}") }
            repository.setSessionRepoPath(target)
            bindSession(sid, target, owned = target == sessionWs || target.contains("/.hulicode-session-repos/"))
            boundTarget = target
        }
    }

    /** 显示仓库选择弹窗，并扫描工作区里的候选仓库。 */
    fun showRepoPicker() {
        _state.update { it.copy(repoPickerVisible = true, pickerScanning = true, pickerCandidates = emptyList()) }
        viewModelScope.launch {
            val root = _state.value.workspaceRoot.ifBlank { resolveWorkspaceRoot(_state.value.sessionId) }
            val found = runCatching { repository.scanRepos(root, maxDepth = 4) }.getOrDefault(emptyList())
            _state.update { it.copy(pickerCandidates = found, pickerScanning = false, subdirs = repository.listSubdirectoriesAt(root)) }
        }
    }

    /** 关闭仓库选择弹窗。 */
    fun hideRepoPicker() = _state.update { it.copy(repoPickerVisible = false) }

    /**
     * 从仓库选择弹窗点选一个仓库：
     * - 已绑定（主仓库或附加仓库）→ 只切换 Git 页当前查看的仓库，不改绑定关系；
     * - 未绑定且已有主仓库 → 作为附加仓库绑定到当前对话（一个对话可绑定多个仓库），并切过去看；
     * - 还没有主仓库 → 绑为主仓库（原有空状态流程）。
     */
    fun switchRepo(path: String) {
        if (_state.value.busy) return
        _state.update { it.copy(repoPickerVisible = false) }
        val sid = _state.value.sessionId
        if (sid.isNullOrBlank()) return
        viewModelScope.launch {
            try {
                val clean = path.trim().trimEnd('/')
                if (!repository.isGitRepo(clean)) {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_not_repo)) }
                    return@launch
                }
                val state = _state.value
                when {
                    clean == state.sessionRepoPath || clean in state.extraRepoPaths -> {
                        repository.setRepoPath(clean)
                        _state.update { it.copy(currentRepo = clean) }
                        refresh()
                    }
                    state.sessionRepoPath.isNullOrBlank() -> {
                        bindSession(sid, clean, owned = clean.contains("/.hulicode-session-repos/"))
                        _state.update { it.copy(toast = context.getString(R.string.git_bind_success, clean.substringAfterLast('/').ifBlank { clean })) }
                        refresh()
                    }
                    else -> {
                        val extras = (state.extraRepoPaths + clean).distinct()
                        sessionUseCase.updateExtraRepoPaths(sid, extras)
                        repository.setSessionRepoPaths(state.sessionRepoPath, extras)
                        repository.setRepoPath(clean)
                        _state.update {
                            it.copy(
                                extraRepoPaths = extras, currentRepo = clean,
                                repos = repository.boundRepoPaths,
                                toast = context.getString(
                                    R.string.git_bind_extra_success,
                                    clean.substringAfterLast('/').ifBlank { clean },
                                    extras.size + 1
                                )
                            )
                        }
                        refresh()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "绑定/切换仓库失败", e)
                _state.update { it.copy(toast = context.getString(R.string.git_toast_switch_repo_failed, e.message)) }
            }
        }
    }

    /**
     * 在仓库选择弹窗里勾选/取消勾选附加绑定（弹窗不关闭，可连续绑多个）。
     * 主仓库不能在这里取消（走解绑流程，解绑主仓库时第一个附加仓库自动升为主仓库）。
     */
    fun toggleExtraRepo(path: String) {
        if (_state.value.busy) return
        val sid = _state.value.sessionId ?: return
        val clean = path.trim().trimEnd('/')
        if (clean.isBlank() || clean == _state.value.sessionRepoPath) return
        viewModelScope.launch {
            try {
                val state = _state.value
                if (clean in state.extraRepoPaths) {
                    val extras = state.extraRepoPaths - clean
                    sessionUseCase.updateExtraRepoPaths(sid, extras)
                    repository.setSessionRepoPaths(state.sessionRepoPath, extras)
                    val viewed = if (state.currentRepo == clean) state.sessionRepoPath else state.currentRepo
                    repository.setRepoPath(viewed)
                    _state.update {
                        it.copy(
                            extraRepoPaths = extras, currentRepo = viewed,
                            repos = repository.boundRepoPaths,
                            toast = context.getString(R.string.git_unbind_success)
                        )
                    }
                    if (state.currentRepo == clean) refresh()
                } else {
                    if (!repository.isGitRepo(clean)) {
                        _state.update { it.copy(toast = context.getString(R.string.git_toast_not_repo)) }
                        return@launch
                    }
                    if (state.sessionRepoPath.isNullOrBlank()) {
                        // 还没有主仓库时勾选即绑为主仓库。
                        bindSession(sid, clean, owned = clean.contains("/.hulicode-session-repos/"))
                        _state.update { it.copy(toast = context.getString(R.string.git_bind_success, clean.substringAfterLast('/').ifBlank { clean })) }
                        refresh()
                        return@launch
                    }
                    val extras = (state.extraRepoPaths + clean).distinct()
                    sessionUseCase.updateExtraRepoPaths(sid, extras)
                    repository.setSessionRepoPaths(state.sessionRepoPath, extras)
                    _state.update {
                        it.copy(
                            extraRepoPaths = extras, repos = repository.boundRepoPaths,
                            toast = context.getString(
                                R.string.git_bind_extra_success,
                                clean.substringAfterLast('/').ifBlank { clean },
                                extras.size + 1
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "附加绑定切换失败", e)
                _state.update { it.copy(toast = context.getString(R.string.git_toast_switch_repo_failed, e.message)) }
            }
        }
    }

    /** 把某个已绑定的附加仓库设为主仓库；原主仓库降为附加绑定，不丢绑定关系。 */
    fun promoteRepo(path: String) {
        if (_state.value.busy) return
        val sid = _state.value.sessionId ?: return
        val clean = path.trim().trimEnd('/')
        if (clean.isBlank() || clean == _state.value.sessionRepoPath) return
        viewModelScope.launch {
            try {
                if (!repository.isGitRepo(clean)) {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_not_repo)) }
                    return@launch
                }
                bindSession(sid, clean, owned = clean.contains("/.hulicode-session-repos/"))
                _state.update {
                    it.copy(toast = context.getString(
                        R.string.git_promote_primary_success,
                        clean.substringAfterLast('/').ifBlank { clean }
                    ))
                }
                refresh()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "设为主仓库失败", e)
                _state.update { it.copy(toast = context.getString(R.string.git_toast_switch_repo_failed, e.message)) }
            }
        }
    }

    /** 切换 Git 页当前查看的已绑定仓库（不改绑定关系）。 */
    fun viewBoundRepo(path: String) {
        val clean = path.trim().trimEnd('/')
        if (clean !in repository.boundRepoPaths) return
        repository.setRepoPath(clean)
        _state.update { it.copy(currentRepo = clean) }
        refresh()
    }

    /** 请求解绑当前会话仓库（仅解除绑定，不删文件）。 */
    fun requestUnbind() = _state.update { it.copy(showUnbindConfirm = true) }
    fun dismissUnbind() = _state.update { it.copy(showUnbindConfirm = false) }
    fun confirmUnbind() {
        val sid = _state.value.sessionId ?: return
        _state.update { it.copy(showUnbindConfirm = false) }
        viewModelScope.launch {
            val state = _state.value
            val viewed = state.currentRepo ?: state.sessionRepoPath
            when {
                viewed != null && viewed in state.extraRepoPaths -> {
                    // 解绑附加仓库：只解除这一条绑定，主仓库和其余附加绑定不动。
                    val extras = state.extraRepoPaths - viewed
                    sessionUseCase.updateExtraRepoPaths(sid, extras)
                    repository.setSessionRepoPaths(state.sessionRepoPath, extras)
                    repository.setRepoPath(state.sessionRepoPath)
                    _state.update {
                        it.copy(
                            extraRepoPaths = extras, currentRepo = state.sessionRepoPath,
                            repos = repository.boundRepoPaths,
                            toast = context.getString(R.string.git_unbind_success)
                        )
                    }
                    refresh()
                }
                state.extraRepoPaths.isNotEmpty() -> {
                    // 解绑主仓库但还有附加绑定：第一个附加仓库升为主仓库，对话不回到未绑定状态。
                    val promoted = state.extraRepoPaths.first()
                    val extras = state.extraRepoPaths - promoted
                    sessionUseCase.updateRepoBinding(sid, promoted, ownedBySession = false)
                    sessionUseCase.updateExtraRepoPaths(sid, extras)
                    repository.setSessionRepoPaths(promoted, extras)
                    repository.setRepoPath(promoted)
                    _state.update {
                        it.copy(
                            sessionRepoPath = promoted, extraRepoPaths = extras,
                            currentRepo = promoted, repos = repository.boundRepoPaths,
                            toast = context.getString(R.string.git_unbind_success)
                        )
                    }
                    refresh()
                }
                else -> {
                    sessionUseCase.updateRepoBinding(sid, null)
                    sessionUseCase.updateExtraRepoPaths(sid, emptyList())
                    // 解绑仓库不撤销远程凭据注入：自动注入默认开、与单个仓库绑定
                    // 无关，撤销只发生在凭证页关开关或断开连接时。
                    repository.setSessionRepoPaths(null, emptyList())
                    repository.setRepoPath(null)
                    _state.update {
                        it.copy(
                            sessionRepoPath = null, extraRepoPaths = emptyList(),
                            currentRepo = null, repos = emptyList(),
                            notARepo = true, loading = false,
                            status = null, graph = GitGraph.EMPTY, commits = emptyList(), branches = emptyList(),
                            tags = emptyList(), stashes = emptyList(), hasRemote = false, platform = null,
                            remotes = emptyList(), sharedRepoCount = 0, toast = context.getString(R.string.git_unbind_success)
                        )
                    }
                }
            }
        }
    }

    /** 克隆远程仓库到当前会话工作目录并绑定到当前会话。 */
    fun cloneRepo(url: String) {
        val sid = _state.value.sessionId
        if (sid.isNullOrBlank()) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_action_failed, context.getString(R.string.git_action_clone), context.getString(R.string.git_empty_title))) }
            return
        }
        maybePickCredential(url) { startClone(url, sid) }
    }

    private fun startClone(url: String, sid: String) {
        var switchedFrom: String? = null
        var boundTarget: String? = null
        runAndRefresh(R.string.git_action_clone, successMessage = {
            val targetName = boundTarget?.substringAfterLast('/')?.ifBlank { boundTarget } ?: ""
            val old = switchedFrom
            if (old != null) context.getString(
                R.string.git_bind_switched, targetName,
                old.substringAfterLast('/').ifBlank { old }
            ) else context.getString(R.string.git_bind_success, targetName)
        }) {
            val wsRoot = resolveWorkspaceRoot(sid)
            val sessionWs = sessionWorkspaceDir(sid) ?: error(context.getString(R.string.git_session_workspace_unavailable))
            val parsed = GitRemoteUrlParser.parse(url)
            val suggested = parsed?.repoName?.takeIf { it.isNotBlank() } ?: "repo"
            val bound = _state.value.sessionRepoPath?.takeIf { it.isNotBlank() }
            val target = when {
                bound == null -> if (repository.isDirectoryEmpty(sessionWs, wsRoot)) sessionWs else uniquePath(sessionWs, suggested, wsRoot)
                !repository.isGitRepo(bound) && bound == sessionWs -> if (repository.isDirectoryEmpty(sessionWs, wsRoot)) sessionWs else uniquePath(sessionWs, suggested, wsRoot)
                !repository.isGitRepo(bound) -> bound
                else -> uniquePath(sessionWs, suggested, wsRoot)
            }
            if (bound != null && bound != target && repository.isGitRepo(bound)) switchedFrom = bound
            repository.cloneInto(url, target, wsRoot.ifBlank { sessionWs })
            if (!repository.isGitRepo(target)) error(context.getString(R.string.git_bind_failed_not_repo, target))
            repository.setSessionRepoPath(target)
            bindSession(sid, target, owned = target.startsWith(sessionWs.trimEnd('/')))
            boundTarget = target
            target
        }
    }

    private suspend fun uniquePath(baseDir: String, name: String, commandBase: String): String {
        val root = baseDir.trimEnd('/')
        val cleanName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.', '-').ifBlank { "repo" }
        var candidate = "$root/$cleanName"
        var suffix = 2
        while (repository.pathExists(candidate, commandBase.ifBlank { root })) {
            candidate = "$root/$cleanName-$suffix"
            suffix++
        }
        return candidate
    }

    private suspend fun bindSession(sessionId: String, path: String, owned: Boolean) {
        val clean = path.trim().trimEnd('/')
        val oldPrimary = _state.value.sessionRepoPath?.takeIf { it.isNotBlank() && it != clean }
        // 一个对话可绑定多个仓库：换主仓库（克隆/初始化/设为主）时旧主仓库降为附加绑定，
        // 不再像以前那样被替换掉绑定关系；旧主仓库不是有效 git 仓库时不保留。
        val extras = (_state.value.extraRepoPaths +
            listOfNotNull(oldPrimary?.takeIf { repository.isGitRepo(it) }))
            .filter { it != clean }.distinct()
        sessionUseCase.updateRepoBinding(sessionId, clean, ownedBySession = owned)
        sessionUseCase.updateExtraRepoPaths(sessionId, extras)
        repository.setSessionRepoPaths(clean, extras)
        repository.setRepoPath(clean)
        _state.update {
            it.copy(
                sessionId = sessionId, sessionRepoPath = clean, extraRepoPaths = extras,
                currentRepo = clean, repos = repository.boundRepoPaths, notARepo = false
            )
        }
    }

    /** 执行写操作后完整刷新（包括远程、平台、共享仓库状态）。 */
    private fun runAndRefresh(
        @StringRes nameRes: Int,
        successMessage: (() -> String)? = null,
        action: suspend () -> Any?
    ) {
        if (_state.value.busy) return
        val capturedRepo = _state.value.currentRepo
        val capturedSession = _state.value.sessionId
        _state.update { it.copy(busy = true, toast = null) }
        viewModelScope.launch {
            val name = context.getString(nameRes)
            val msg = try {
                if (_state.value.currentRepo != capturedRepo || _state.value.sessionId != capturedSession ||
                    capturedRepo !in repository.boundRepoPaths) {
                    throw GitCommandFailureException("仓库已切换，操作已取消")
                }
                action()
                successMessage?.invoke() ?: context.getString(R.string.git_toast_action_success, name)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "${name}失败", e)
                val reason = (e as? GitCommandFailureException)?.output ?: e.message
                context.getString(R.string.git_toast_action_failed, name, GitErrorMessage.friendly(context, reason ?: ""))
            }
            _state.update { it.copy(busy = false, toast = msg) }
            refresh()
        }
    }

    fun pull() {
        if (!_state.value.hasRemote) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_no_remote_pull)) }
            return
        }
        runAction(R.string.git_pull, { repository.pull() })
    }

    fun push(onPromptRenameMaster: () -> Unit = {}) {
        val remotes = _state.value.remotes
        if (!_state.value.hasRemote || remotes.isEmpty()) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_no_remote_push)) }
            return
        }
        if (remotes.size > 1) {
            _state.update { it.copy(pushRemotePickerVisible = true) }
            this.pendingPushPrompt = onPromptRenameMaster
            return
        }
        pushToRemote(remotes.first().name, onPromptRenameMaster)
    }

    private var pendingPushPrompt: (() -> Unit)? = null
    private var pendingPushRemote: String? = null

    fun hidePushRemotePicker() = _state.update { it.copy(pushRemotePickerVisible = false) }

    fun choosePushRemote(name: String) {
        _state.update { it.copy(pushRemotePickerVisible = false) }
        pushToRemote(name, pendingPushPrompt ?: {})
    }

    private fun pushToRemote(remote: String, onPromptRenameMaster: () -> Unit) {
        pendingPushRemote = remote
        val remoteUrl = _state.value.remotes.firstOrNull { it.name == remote }?.url.orEmpty()
        maybePickCredential(remoteUrl) {
            viewModelScope.launch {
                if (repository.isFirstPushOfMaster()) {
                    onPromptRenameMaster()
                } else {
                    runAction(R.string.git_push, { repository.push(remote) })
                }
            }
        }
    }

    private var pendingCredentialAction: (() -> Unit)? = null

    /** 按远程地址匹配平台凭证；匹配到多个时弹窗让用户选，选定后设为该主机默认并继续原操作。 */
    private fun maybePickCredential(url: String, onProceed: () -> Unit) {
        if (url.isBlank()) {
            onProceed()
            return
        }
        viewModelScope.launch {
            val candidates = runCatching { credentialRepository.findForRemote(url) }.getOrDefault(emptyList())
            if (candidates.size > 1) {
                pendingCredentialAction = onProceed
                val host = GitRemoteUrlParser.parse(url)?.host ?: url
                _state.update {
                    it.copy(
                        accountPickerVisible = true,
                        accountPickerCandidates = candidates,
                        accountPickerHost = host
                    )
                }
            } else {
                candidates.firstOrNull()?.let { cred ->
                    runCatching { credentialRepository.setDefault(cred.id) }
                }
                onProceed()
            }
        }
    }

    fun hideAccountPicker() {
        pendingCredentialAction = null
        _state.update {
            it.copy(accountPickerVisible = false, accountPickerCandidates = emptyList(), accountPickerHost = "")
        }
    }

    fun chooseAccount(credentialId: String) {
        _state.update { it.copy(accountPickerVisible = false, accountPickerCandidates = emptyList(), accountPickerHost = "") }
        viewModelScope.launch {
            runCatching { credentialRepository.setDefault(credentialId) }
            val action = pendingCredentialAction
            pendingCredentialAction = null
            action?.invoke()
        }
    }

    /** 用户在首次推送 master 时选择重命名为 main 并推送。 */
    fun pushRenameMasterToMain() =
        runAction(R.string.git_push, { repository.renameMasterToMainAndPush(pendingPushRemote) })

    /** 用户在首次推送 master 时选择保留 master 直接推送。 */
    fun pushDirectly() =
        runAction(R.string.git_push, { repository.push(pendingPushRemote) })

    // ---------- 远程与平台 ----------

    fun showRemoteEditor(remote: GitRemoteInfo? = null) =
        _state.update { it.copy(remoteEditorVisible = true, editingRemote = remote) }

    fun hideRemoteEditor() = _state.update { it.copy(remoteEditorVisible = false, editingRemote = null) }

    fun saveRemote(name: String, url: String) {
        val cleanName = name.trim().ifBlank { "origin" }
        if (url.isBlank()) return
        _state.update { it.copy(remoteEditorVisible = false, editingRemote = null) }
        runAndRefresh(R.string.git_remote_edit) {
            repository.setRemote(cleanName, url.trim())
        }
    }

    fun deleteRemote(name: String) {
        if (name.isBlank()) return
        runAndRefresh(R.string.git_remote_edit) { repository.removeRemote(name) }
    }

    /** 推送时按远程地址匹配平台，选择对应凭证（匹配不到时用默认行为，不串用其他平台令牌）。 */
    fun remoteForName(name: String): GitRemoteInfo? = _state.value.remotes.firstOrNull { it.name == name }

    /**
     * 打开某条提交的详情弹层。若文件清单尚未加载则懒加载（不置 [GitUiState.busy]，
     * 因为这是只读查看，不应阻塞 status/branches 的写操作）。
     */
    fun openCommitDetail(hash: String) {
        val current = _state.value
        if (current.commitDetailHash == hash) return
        _state.update { it.copy(commitDetailHash = hash) }
        if (hash in current.commitFiles) return
        _state.update { it.copy(loadingCommit = hash) }
        viewModelScope.launch {
            val files = try {
                repository.commitFiles(hash)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载提交文件失败: $hash", e)
                emptyList()
            }
            _state.update {
                it.copy(commitFiles = it.commitFiles + (hash to files), loadingCommit = null)
            }
        }
    }

    fun closeCommitDetail() = _state.update { it.copy(commitDetailHash = null) }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    /**
     * 分页加载更旧的提交。UI 滚到底时调用：取已加载提交作为锚点，[repository.graphAppend] 用
     * `--skip` 取下一页并整体重算泳道布局，返回完整图直接替换 state.graph。不置 busy，避免阻塞写操作。
     * 守卫：正在加载或无更多时直接返回。失败 toast 提示且保留 hasMore 允许重试。
     */
    fun loadMoreCommits() {
        val current = _state.value
        if (current.graphLoadingMore || !current.graph.hasMore) return
        _state.update { it.copy(graphLoadingMore = true) }
        viewModelScope.launch {
            try {
                val graph = repository.graphAppend(current.graph.commits, current.graph.refs)
                val commits = graph.toGitCommits()
                _state.update { it.copy(graph = graph, commits = commits, graphLoadingMore = false) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载更多提交失败", e)
                _state.update { it.copy(graphLoadingMore = false, toast = context.getString(R.string.git_toast_load_more_failed, e.message)) }
            }
        }
    }

    /**
     * 切换到指定分支或标签。成功后刷新全量状态。
     */
    fun checkoutBranch(ref: String, isRemote: Boolean = false) {
        if (_state.value.busy || _state.value.checkoutLoading != null) return
        _state.update { it.copy(checkoutLoading = ref, toast = null) }
        viewModelScope.launch {
            val msg = try {
                repository.checkout(ref, isRemote)
                context.getString(R.string.git_toast_checkout_success, ref)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "切换分支失败", e)
                val reason = (e as? GitCommandFailureException)?.output ?: e.message
                context.getString(R.string.git_toast_checkout_failed, GitErrorMessage.friendly(context, reason ?: ""))
            }
            try {
                if (repository.isRepo()) {
                    val snap = loadSnapshot(includeIdentity = false)
                    val commits = snap.graph.toGitCommits()
                    val branch = repository.currentBranch()
                    _state.update { it.copy(checkoutLoading = null, status = snap.status, commits = commits, graph = snap.graph, hasRemote = snap.hasRemote, notARepo = false, toast = msg, currentBranch = branch) }
                    // 切换分支后分支列表可能变化，若已加载过则刷新。
                    refreshBranchesIfLoaded()
                } else {
                    _state.update { it.copy(checkoutLoading = null, notARepo = true, toast = msg) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(checkoutLoading = null, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
            }
        }
    }

    /**
     * 创建新分支。name 为新分支名；startPoint 为基准分支（null/空 → 从当前 HEAD）；
     * checkout=true 则创建并切换。复用 runAction：置 busy → 跑命令 → 刷新 → toast。
     */
    fun createBranch(name: String, startPoint: String?, checkout: Boolean) {
        if (name.isBlank()) return
        runAction(R.string.git_action_create_branch, { repository.createBranch(name, startPoint, checkout) })
    }

    /**
     * 安全删除本地分支（git branch -d）。未合并或为当前分支时 git 报错，经 runAction toast 透出。
     */
    fun deleteBranch(name: String) {
        if (name.isBlank()) return
        runAction(R.string.git_action_delete_branch, { repository.deleteBranch(name) })
    }

    /**
     * 删除远程分支（git push --delete）。会改远端，失败经 runAction toast 透出。
     */
    fun deleteRemoteBranch(ref: String) {
        if (ref.isBlank()) return
        runAction(R.string.git_action_delete_remote_branch, { repository.deleteRemoteBranch(ref) })
    }

    /**
     * 重命名本地分支（git branch -m）。当前分支也可重命名。失败经 runAction toast 透出。
     */
    fun renameBranch(oldName: String, newName: String) {
        if (oldName.isBlank() || newName.isBlank()) return
        runAction(R.string.git_action_rename_branch, { repository.renameBranch(oldName, newName) })
    }

    /**
     * 创建轻量标签（git tag <name>），指向当前 HEAD 或指定提交。失败经 runAction toast 透出。
     */
    fun createTag(name: String, commitHash: String? = null) {
        if (name.isBlank()) return
        runAction(R.string.git_action_create_tag, { repository.createTag(name, commitHash) })
    }

    /**
     * 重置当前分支到指定提交。
     */
    fun resetToCommit(commitHash: String, mode: String = "mixed") {
        if (commitHash.isBlank()) return
        runAction(R.string.git_reset_to_commit, { repository.resetToCommit(commitHash, mode) })
    }

    /**
     * 添加规则到 .gitignore。
     */
    fun addToGitignore(pattern: String) {
        if (pattern.isBlank()) return
        runAction(R.string.git_add_to_gitignore, { repository.addToGitignore(pattern) })
    }

    /**
     * 删除本地标签（git tag -d）。失败经 runAction toast 透出。
     */
    fun deleteTag(name: String) {
        if (name.isBlank()) return
        runAction(R.string.git_action_delete_tag, { repository.deleteTag(name) })
    }

    /**
     * 合并分支到当前分支。
     */
    fun mergeBranch(branch: String, noFf: Boolean = false) {
        if (branch.isBlank()) return
        runAction(R.string.git_action_merge, { repository.mergeBranch(branch, noFf) })
    }

    /**
     * 中止当前进行中的合并。
     */
    fun abortMerge() {
        runAction(R.string.git_action_abort_merge, { repository.abortMerge() })
    }

    /**
     * 加载储藏列表。
     */
    fun loadStashes() {
        viewModelScope.launch {
            _state.update { it.copy(stashesLoading = true) }
            val list = runCatching { repository.stashList() }.getOrDefault(emptyList())
            _state.update { it.copy(stashes = list, stashesLoading = false) }
        }
    }

    /**
     * 储藏工作区改动。
     */
    fun stashSave(message: String? = null, includeUntracked: Boolean = false) {
        runAction(R.string.git_action_stash, { repository.stashSave(message, includeUntracked) }) {
            loadStashes()
        }
    }

    /**
     * 弹出指定储藏（应用并删除）。
     */
    fun stashPop(index: String = "stash@{0}") {
        runAction(R.string.git_stash_pop, { repository.stashPop(index) }) {
            loadStashes()
        }
    }

    /**
     * 应用指定储藏（保留记录）。
     */
    fun stashApply(index: String = "stash@{0}") {
        runAction(R.string.git_stash_apply, { repository.stashApply(index) }) {
            loadStashes()
        }
    }

    /**
     * 丢弃指定储藏。
     */
    fun stashDrop(index: String) {
        runAction(R.string.git_stash_drop, { repository.stashDrop(index) }) {
            loadStashes()
        }
    }

    /**
     * 清空全部储藏记录。
     */
    fun stashClear() {
        runAction(R.string.git_stash_clear, { repository.stashClear() }) {
            loadStashes()
        }
    }

    /**
     * 退出 diff 视图，清空 diff 状态。
     */
    fun clearDiff() = _state.update { it.copy(diffVisible = false, diffPath = null, diffData = null) }

    /**
     * 加载某次提交中某文件的差异（改动前 vs 改动后）。
 * hash 为提交 hash，path 为文件路径。后台线程算 diff + 高亮，完成后填 diffData。
 */
    fun loadCommitFileDiff(hash: String, path: String) {
        openDiff(path)
        viewModelScope.launch {
            val data = runCatching { computeDiff(path, "${hash}^", hash, repository::showFileContent) }
                .getOrElse { e ->
                    FileLogger.e(TAG, "加载提交文件 diff 失败: $path", e)
                    null
                }
            finishDiff(data)
        }
    }

    /**
     * 加载工作区某文件的未暂存差异（HEAD vs 工作区当前内容）。
 * path 为文件路径。用 showFileContent("HEAD", path) 取版本库快照，用 worktreeFileContent(path) 取工作区当前内容。
 */
    fun loadWorktreeDiff(path: String) {
        loadDiff(path, "HEAD", REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p)
            else repository.showFileContent(ref, p)
        }
    }

    /** 加载某文件的暂存区差异（HEAD vs index）。 */
    fun loadStagedDiff(path: String) {
        loadDiff(path, "HEAD", REF_INDEX) { ref, p ->
            if (ref == REF_INDEX) repository.indexFileContent(p)
            else repository.showFileContent(ref, p)
        }
    }

    /**
     * 加载未跟踪文件的差异：版本库里没有任何版本，旧侧恒为空，整个文件按全新增呈现。
     */
    fun loadUntrackedDiff(path: String) {
        loadDiff(path, REF_EMPTY, REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p) else ""
        }
    }

    private fun loadDiff(
        path: String,
        oldRef: String,
        newRef: String,
        contentProvider: suspend (String, String) -> String
    ) {
        openDiff(path)
        viewModelScope.launch {
            val data = runCatching {
                computeDiff(path, oldRef, newRef, contentProvider)
            }.getOrElse { e ->
                FileLogger.e(TAG, "加载 diff 失败: $path", e)
                null
            }
            finishDiff(data)
        }
    }

    /** 进入 diff 全屏页（页内加载中），已有 diff 页打开时忽略。 */
    private fun openDiff(path: String) {
        if (_state.value.diffVisible) return
        _state.update { it.copy(diffVisible = true, diffPath = path, diffData = null) }
    }

    /** diff 计算完成：成功填数据，失败关闭 diff 页并 toast。 */
    private fun finishDiff(data: DiffData?) {
        if (data == null) {
            _state.update { it.copy(diffVisible = false, diffData = null, toast = context.getString(R.string.git_toast_diff_failed)) }
        } else {
            _state.update { it.copy(diffData = data) }
        }
    }

    /**
     * 取旧/新两份文件内容，用 [LineDiff] 算行级差异，对每行做语法高亮，组装成 [DiffData]。
 * 二进制文件（含 NUL 字节）或超大文件（任一侧超 [MAX_DIFF_LINES]）降级处理。
 * [contentProvider] 负责按 ref 取文件内容，供提交 diff 和工作区 diff 复用。
 */
    private suspend fun computeDiff(
        path: String,
        oldRef: String,
        newRef: String,
        contentProvider: suspend (String, String) -> String
    ): DiffData = withContext(Dispatchers.Default) {
        val oldContent: String
        val newContent: String
        try {
            oldContent = contentProvider(oldRef, path)
            newContent = contentProvider(newRef, path)
        } catch (e: GitOutputTooLargeException) {
            FileLogger.i(TAG, "文件过大，跳过 diff 内容: $path")
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isLarge = true)
        }

        // 二进制检测：git show 对二进制文件返回乱码，直接看是否含 NUL。
        if (oldContent.contains('\u0000') || newContent.contains('\u0000')) {
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isBinary = true)
        }

        val oldLines = oldContent.split('\n')
        val newLines = newContent.split('\n')
        if (maxOf(oldLines.size, newLines.size) > MAX_DIFF_LINES ||
            oldLines.any { it.length > MAX_DIFF_LINE_LENGTH } ||
            newLines.any { it.length > MAX_DIFF_LINE_LENGTH }
        ) {
            return@withContext DiffData(path, oldRef, newRef, emptyList(), 0, 0, isLarge = true)
        }

        val diffLines = LineDiff.diff(oldContent, newContent)
        val language = inferSyntaxLanguage(path)

        // 对旧/新文件整体各跑一次高亮，拿到全文的 token 区间；渲染时按行偏移截取对应 SpanStyle。
        // 语法主题跟随当前 UI 主题，避免深色模式下 light 主题的 token 色（如 = 和 {}）看不清。
        // 两侧并行算（高亮是 diff 耗时主体），整体已在 Default 线程池，不碰主线程。
        val darkMode = currentDarkMode()
        val (oldHighlighted, newHighlighted) = coroutineScope {
            val old = async { highlightCode(oldContent, language, darkMode) }
            val new = async { highlightCode(newContent, language, darkMode) }
            old.await() to new.await()
        }

        // 构建行号 + 高亮截取。oldLineOffsets/newLineOffsets 为每行在全文中的起始偏移。
        val oldOffsets = lineOffsets(oldContent)
        val newOffsets = lineOffsets(newContent)

        var oldNum = 0
        var newNum = 0
        val rows = diffLines.map { line ->
            val (oldN, newN) = when (line.type) {
                LineDiff.LineType.CONTEXT -> { oldNum++; newNum++; oldNum to newNum }
                LineDiff.LineType.REMOVE -> { oldNum++; oldNum to null }
                LineDiff.LineType.ADD -> { newNum++; null to newNum }
            }
            // 截取该行在高亮全文中的 SpanStyle。行索引 = 行号 - 1（0-based）。
            val highlighted = when (line.type) {
                LineDiff.LineType.REMOVE -> sliceLineHighlight(oldHighlighted, oldOffsets, oldN?.let { it - 1 })
                LineDiff.LineType.ADD -> sliceLineHighlight(newHighlighted, newOffsets, newN?.let { it - 1 })
                LineDiff.LineType.CONTEXT -> sliceLineHighlight(oldHighlighted, oldOffsets, oldN?.let { it - 1 })
            }
            DiffRow(line.type, line.text, highlighted, oldN, newN)
        }

        val added = rows.count { it.type == LineDiff.LineType.ADD }
        val removed = rows.count { it.type == LineDiff.LineType.REMOVE }
        return@withContext DiffData(path, oldRef, newRef, rows, added, removed)
    }

    /**
     * 当前实际深色模式：AUTO 跟随系统，与 MainActivity 里 AIEditorTheme 的 darkTheme 判定保持一致。
     */
    private suspend fun currentDarkMode(): Boolean {
        val themeMode = themeSettings.themeModeFlow.first()
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (themeMode) {
            AppThemeMode.AUTO -> systemDark
            AppThemeMode.DARK -> true
            AppThemeMode.LIGHT -> false
        }
    }

    /**
     * 从全文高亮 AnnotatedString 中截取某行的 SpanStyle，返回只含该行文本+样式的新 AnnotatedString。
 * lineIndex 超出范围或高亮为 null 时返回 null（降级纯文本）。
 */
    private fun sliceLineHighlight(
        highlighted: androidx.compose.ui.text.AnnotatedString?,
        offsets: IntArray,
        lineIndex: Int?
    ): androidx.compose.ui.text.AnnotatedString? {
        if (highlighted == null || lineIndex == null || lineIndex < 0 || lineIndex >= offsets.size) return null
        val start = offsets[lineIndex]
        val end = if (lineIndex + 1 < offsets.size) offsets[lineIndex + 1] - 1 else highlighted.length
        if (start >= highlighted.length || end <= start) return null
        return highlighted.subSequence(start, end)
    }

    /** 计算每行在全文中的起始偏移（含末行后的虚拟偏移 = 全文长度）。 */
    private fun lineOffsets(text: String): IntArray {
        val lines = text.split('\n')
        val offsets = IntArray(lines.size + 1)
        var pos = 0
        for (i in lines.indices) {
            offsets[i] = pos
            pos += lines[i].length + 1 // +1 为换行符
        }
        offsets[lines.size] = pos
        return offsets
    }
}
