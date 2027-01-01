package com.hulicode.feature.agent.presentation.session

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.model.TodoItem
import com.hulicode.feature.agent.domain.notification.AgentNotificationKind
import com.hulicode.feature.agent.domain.notification.AgentNotificationCenter
import com.hulicode.feature.agent.domain.notification.NotificationOutcome
import com.hulicode.feature.agent.domain.notification.PendingNotification
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.preferences.SessionModeMemory
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.repository.TodoRepository
import com.hulicode.feature.agent.domain.session.ActiveSessionStore
import com.hulicode.feature.agent.domain.session.ChatObservationEvents
import com.hulicode.feature.agent.domain.session.SessionRepoStore
import com.hulicode.feature.agent.domain.session.SessionSelectionStore
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSummary
import com.hulicode.feature.agent.domain.subagent.SubAgentEventBus
import com.hulicode.feature.agent.domain.checkpoint.CheckpointManager
import com.hulicode.feature.agent.domain.workflow.AgentWorkflowRegistry
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.presentation.WorkspaceSessionGroup
import com.hulicode.feature.agent.presentation.run.AgentRunManager
import com.hulicode.feature.backup.domain.BackupManager
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import com.hulicode.feature.execution.domain.RemoteSshConnection
import com.hulicode.feature.imbridge.data.ImBridgeStore
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.OutputStream
import java.util.UUID
import javax.inject.Inject
import java.util.concurrent.ConcurrentHashMap

/**
 * 会话协调器：工作区焦点与可见会话范围、会话列表、选中会话、启动与切区时的会话落点、会话增删改与分叉，
 * 以及会话级设置（模式、思考强度、快速模式、工作流、模型）。
 *
 * 不持有协程作用域：Room 查询以冷流交出，由聊天页 ViewModel 用 viewModelScope 订阅；
 * 启动落点、当前工作区与选中持久化是长生命周期收集，由 ViewModel 调用 [observeCurrentWorkspace]、
 * [observeWorkspaceFocus] 与 [observeSelectionPersistence] 启动。需要聊天页承接的动作经 [Host] 回调。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionCoordinator @Inject constructor(
    private val chatSessionRepository: ChatSessionRepository,
    private val messageRepository: MessageRepository,
    private val todoRepository: TodoRepository,
    private val sessionUseCase: SessionUseCase,
    private val sessionSelectionStore: SessionSelectionStore,
    private val workspaceRepository: WorkspaceRepository,
    private val mcpManager: McpManager,
    private val generalSettingsRepository: AgentRuntimeSettings,
    private val sessionModeMemory: SessionModeMemory,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val subAgentEventBus: SubAgentEventBus,
    private val checkpointManager: CheckpointManager,
    private val backupManager: BackupManager,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val observationEvents: ChatObservationEvents,
    private val agentRunManager: AgentRunManager,
    private val activeSessionStore: ActiveSessionStore,
    private val sessionRepoStore: SessionRepoStore,
    private val imBridgeStore: ImBridgeStore,
    private val remoteSshConnection: RemoteSshConnection,
    @param:ApplicationContext private val context: Context
) {
    /** 协调器需要聊天页承接的动作：切区后清搜索状态、跳到指定消息、离开或重置外部会话、清理已删会话的草稿。 */
    interface Host {
        fun onFocusReplaced()

        /** 滚动到指定消息（必要时先抬高历史分页上限）；异步执行。 */
        fun revealMessage(sessionId: String, messageId: String)

        fun leaveExternalSession()

        fun resetExternalForWorkspaceSwitch()

        fun onSessionsDeleted(sessionIds: Set<String>)
    }

    private val streamingAssistantOwner = Any()

    /**
     * 新建会话串行锁：连点排队而非丢弃。旧全局 AtomicBoolean 防重会把
     * 进行中期间的后续点击一律丢掉——切到另一工作区再点新建也被误丢。
     * 串行后同工作区连点的后到者会复用先到者建好的空会话（见
     * [newSessionLocked] 的可复用判定），不堆积空会话；不同工作区的
     * 新建按点击顺序依次生效，最后一次点击的落点为准。
     */
    private val newSessionMutex = Mutex()

    private val _currentSessionId = MutableStateFlow<String?>(null)
    val currentSessionId: StateFlow<String?> = _currentSessionId.asStateFlow()

    private val _isLoadingSessions = MutableStateFlow(false)
    val isLoadingSessions: StateFlow<Boolean> = _isLoadingSessions.asStateFlow()

    private var restoreSavedSessionOnInitialWorkspace = false
    private var restoreSavedSessionConfigured = false

    @Volatile
    private var pendingInitialWorkspace: Workspace? = null

    private val _currentWorkspace = MutableStateFlow("")
    val currentWorkspace: StateFlow<String> = _currentWorkspace.asStateFlow()

    private val _currentWorkspaceModel = MutableStateFlow<Workspace?>(null)
    val currentWorkspaceModel: StateFlow<Workspace?> = _currentWorkspaceModel.asStateFlow()

    fun configureSavedSessionRestore(restoreSavedSession: Boolean, host: Host) {
        if (restoreSavedSessionConfigured) return
        restoreSavedSessionConfigured = true
        restoreSavedSessionOnInitialWorkspace = restoreSavedSession
        pendingInitialWorkspace?.let { workspace ->
            pendingInitialWorkspace = null
            applyCurrentWorkspace(workspace, host)
        }
    }

    /** 选中会话：通知运行器只保留该会话的流式消息，并向观察者发布选中事件。 */
    fun select(sessionId: String?) {
        val previous = _currentSessionId.value
        agentRunManager.setSelectedLocalSession(streamingAssistantOwner, sessionId)
        _currentSessionId.value = sessionId
        sessionUseCase.currentSessionId = sessionId
        activeSessionStore.set(sessionId)
        if (sessionId != null) observationEvents.sessionSelected(previous, sessionId)
    }

    fun selectIfChanged(sessionId: String) {
        if (_currentSessionId.value == sessionId) return
        select(sessionId)
    }

    /** 聊天页销毁：运行器不再为本页保留任何会话的流式消息。 */
    fun onHostCleared() {
        agentRunManager.setSelectedLocalSession(streamingAssistantOwner, null)
    }

    private data class PendingFollowSession(
        val ref: WorkspaceRef,
        val workspacePath: String,
        val sessionId: String,
        val messageId: String?
    )

    @Volatile
    private var pendingFollowSession: PendingFollowSession? = null

    /** 组内新建：切区落地后再创建会话，避免用旧工作区路径落库。 */
    @Volatile
    private var pendingNewSessionWorkspace: Pair<WorkspaceRef, String>? = null

    /**
     * 焦点抖动快照：SSH 断开重连、容器重启、切后端时 current 工作区会短暂变 null
     * 或换 ref，抖动前选中的会话记在这里；焦点在窗口内回到同一 ref+path 时恢复它，
     * 不按启动模式落到新空会话（用户看到的「上面的消息全没了」多半是被切走了）。
     */
    private data class FocusLossSnapshot(
        val ref: WorkspaceRef?,
        val path: String,
        val sessionId: String,
        val atMs: Long
    )

    // 按工作区分槽位：单槽位时 A->B 记录 A、B->A 又覆盖成 B，
    // 几秒内切回 A 也恢复不了原会话，表现为上下文莫名丢失。
    private val focusLossSnapshots = java.util.concurrent.ConcurrentHashMap<String, FocusLossSnapshot>()

    private fun focusLossKey(ref: WorkspaceRef?, path: String) = "${ref?.stableKey.orEmpty()}\u0000$path"

    private fun recordFocusLoss() {
        val sessionId = _currentSessionId.value ?: return
        val focus = _workspaceFocus.value
        if (focus.path.isBlank()) return
        focusLossSnapshots[focusLossKey(focus.ref, focus.path)] =
            FocusLossSnapshot(focus.ref, focus.path, sessionId, System.currentTimeMillis())
    }

    private fun freshFocusLossSnapshot(ref: WorkspaceRef?, path: String): FocusLossSnapshot? =
        focusLossSnapshots[focusLossKey(ref, path)]?.takeIf {
            it.ref == ref && it.path == path &&
                System.currentTimeMillis() - it.atMs in 0..FOCUS_JITTER_WINDOW_MS
        }

    fun prepareFollowSession(
        workspaceRef: WorkspaceRef,
        workspacePath: String,
        sessionId: String,
        messageId: String? = null,
        host: Host
    ) {
        if (workspacePath.isBlank() || sessionId.isBlank()) return
        pendingNewSessionWorkspace = null
        val focus = _workspaceFocus.value
        if (focus.path == workspacePath && focus.ref == workspaceRef) {
            pendingFollowSession = null
            host.leaveExternalSession()
            selectIfChanged(sessionId)
            if (messageId != null) host.revealMessage(sessionId, messageId)
            return
        }
        pendingFollowSession = PendingFollowSession(workspaceRef, workspacePath, sessionId, messageId)
        host.leaveExternalSession()
    }

    /** 组内新建：切区落地后再创建会话；焦点已在目标工作区时返回 true，由调用方立即新建。 */
    fun prepareNewSessionInWorkspace(workspaceRef: WorkspaceRef, workspacePath: String, host: Host): Boolean {
        if (workspacePath.isBlank()) return false
        pendingFollowSession = null
        val focus = _workspaceFocus.value
        if (focus.ref == workspaceRef && focus.path == workspacePath) {
            return true
        }
        pendingNewSessionWorkspace = workspaceRef to workspacePath
        host.leaveExternalSession()
        return false
    }

    /** 若当前选中的本地会话已被删除或移走，切到当前工作区其余会话或补建空会话。 */
    suspend fun ensureCurrentSelection() {
        val focus = _workspaceFocus.value
        val ref = focus.ref ?: return
        if (focus.path.isBlank()) return
        val curId = _currentSessionId.value
        if (curId != null) {
            val cur = sessionUseCase.getSessionById(curId)
            val scope = currentQueryScope()
            if (cur != null && scope != null && scope.belongsTo(cur, ref, focus.path)) return
        }
        val nextId = workspaceSessionsSnapshot(focus).firstOrNull { it.parentId == null }?.id
            ?: createAndUpsertSession(ref, focus.path)
        select(nextId)
    }

    internal data class WorkspaceFocus(val ref: WorkspaceRef?, val path: String)

    private val _workspaceFocus = MutableStateFlow(WorkspaceFocus(null, ""))

    private fun applyCurrentWorkspace(workspace: Workspace, host: Host) {
        val focus = WorkspaceFocus(workspace.ref, workspace.path)
        if (_workspaceFocus.value == focus && _currentWorkspaceModel.value?.ref == workspace.ref) return
        val jitter = freshFocusLossSnapshot(workspace.ref, workspace.path)
        if (jitter != null && _currentSessionId.value == jitter.sessionId) {
            // 焦点抖动后回到同一工作区且选中未变：不清空，落点逻辑恢复抖动前会话。
            FileLogger.i(TAG, "工作区焦点恢复，保留抖动前会话 ${jitter.sessionId}")
        } else {
            recordFocusLoss()
            select(null)
        }
        _isLoadingSessions.value = true
        _currentWorkspaceModel.value = workspace
        _workspaceFocus.value = focus
        _currentWorkspace.value = workspace.path
        // 搜索限定当前后端可见工作区；切区后旧结果无意义。
        host.onFocusReplaced()
    }

    /**
     * 切后端/断连期间 current 会短暂为 null：清空焦点避免把旧路径套到新后端上读
     * 文件，但不无条件清空选中会话——记下抖动快照并保留当前会话可见，焦点恢复
     * 到同一工作区时回到它；真切到别的工作区时 applyCurrentWorkspace 再换落点。
     */
    private fun clearCurrentWorkspace(host: Host) {
        if (_workspaceFocus.value.path.isBlank() && _currentWorkspaceModel.value == null) return
        recordFocusLoss()
        _isLoadingSessions.value = true
        _currentWorkspaceModel.value = null
        _workspaceFocus.value = WorkspaceFocus(null, "")
        _currentWorkspace.value = ""
        host.onFocusReplaced()
    }

    data class WorkspaceQueryScope(
        val instanceId: String,
        val workspaceIds: List<String>,
        /** 仅包含在当前后端内 path 唯一的工作区，legacy 记录可无歧义归属。 */
        val legacyPaths: List<String>
    )

    private fun buildQueryScope(workspaces: List<Workspace>, focus: WorkspaceFocus): WorkspaceQueryScope? {
        val instanceId = focus.ref?.backendInstanceId
            ?: workspaces.firstOrNull()?.ref?.backendInstanceId
            ?: return null
        val visible = workspaces.filter { it.ref.backendInstanceId == instanceId }
        if (visible.isEmpty()) return null
        return WorkspaceQueryScope(
            instanceId = instanceId,
            workspaceIds = visible.map { it.id }.distinct(),
            legacyPaths = visible.groupBy { it.path }.filterValues { it.size == 1 }.keys.toList()
        )
    }

    fun currentQueryScope(): WorkspaceQueryScope? =
        buildQueryScope(workspaceRepository.workspaces.value, _workspaceFocus.value)

    /** 当前后端可见工作区范围的变化流（已去重），供会话列表订阅。 */
    fun queryScope(): Flow<WorkspaceQueryScope?> =
        combine(workspaceRepository.workspaces, _workspaceFocus) { workspaces, focus ->
            buildQueryScope(workspaces, focus)
        }.distinctUntilChanged()

    /** 可见工作区范围的每次变化（不去重），供聊天记录搜索重新查询。 */
    fun queryScopeChanges(): Flow<WorkspaceQueryScope?> =
        combine(workspaceRepository.workspaces, _workspaceFocus) { workspaces, focus ->
            buildQueryScope(workspaces, focus)
        }

    /** 属于指定工作区（含其 legacy 唯一路径）的会话 id，供删除工作区前的占用检查。 */
    fun sessionIdsInWorkspace(workspaceRef: WorkspaceRef, workspacePath: String, sessions: List<ChatSession>): List<String> {
        val scope = currentQueryScope()
            ?: buildQueryScope(workspaceRepository.workspaces.value, WorkspaceFocus(workspaceRef, workspacePath))
            ?: return emptyList()
        return sessions.filter { scope.belongsTo(it, workspaceRef, workspacePath) }.map { it.id }
    }

    suspend fun hasSession(sessionId: String): Boolean = sessionUseCase.getSessionById(sessionId) != null

    /** 冷启动收尾：上次进程被杀时残留的「执行中」工具回填为「已中断」；在后台执行，不阻塞首屏。 */
    suspend fun cleanupColdStart() {
        sessionUseCase.initColdStartCleanup()
    }

    /**
     * 当前选中会话的完整信息（根会话与子会话通用；null 表示尚未解析出会话）：
     * 外部会话经 [externalSession] 映射，本地会话走 Room 流。
     */
    fun currentSession(
        externalActive: StateFlow<ExternalSessionSummary?>,
        externalSession: (ExternalSessionSummary) -> ChatSession
    ): Flow<ChatSession?> = combine(_currentSessionId, externalActive) { id, ext -> id to ext }
        .flatMapLatest { (id, ext) ->
            when {
                ext != null -> flowOf(externalSession(ext))
                id == null -> flowOf(null)
                else -> chatSessionRepository.getByIdFlow(id)
            }
        }

    private fun WorkspaceQueryScope.belongsTo(
        session: ChatSession,
        ref: WorkspaceRef?,
        path: String
    ): Boolean = (ref != null && session.workspaceRef == ref) ||
        (session.workspaceRef == null && session.workspacePath == path && path in legacyPaths)

    private fun WorkspaceQueryScope.legacyIn(): List<String> = legacyPaths.ifEmpty { listOf(LEGACY_NONE_PATH) }

    /** 当前后端可见工作区的根会话快照，供启动/切区选择最近、空会话。 */
    private suspend fun workspaceSessionsSnapshot(focus: WorkspaceFocus): List<ChatSession> {
        val scope = buildQueryScope(workspaceRepository.workspaces.value, focus) ?: return emptyList()
        return chatSessionRepository.getAllSessionsByBackendWorkspacesOnce(
            scope.instanceId,
            scope.workspaceIds,
            scope.legacyIn()
        ).filter { it.parentId == null && scope.belongsTo(it, focus.ref, focus.path) }
    }

    /** 指定会话是否属于目标工作区（根/子代理均可）；legacy 仅在路径无歧义时通过。 */
    private suspend fun sessionInWorkspace(focus: WorkspaceFocus, sessionId: String): ChatSession? {
        val scope = buildQueryScope(workspaceRepository.workspaces.value, focus) ?: return null
        val session = chatSessionRepository.getById(sessionId) ?: return null
        return session.takeIf { scope.belongsTo(it, focus.ref, focus.path) }
    }

    /** 每个工作区首次进入时回收多余空会话；避免重复扫描覆盖运行中的新会话。 */
    // 后台回收协程与主线程都会读写：ConcurrentHashMap 版集合，避免 HashSet 非原子的 add 竞态。
    private val recycledWorkspaceKeys = ConcurrentHashMap.newKeySet<String>()

    /** 当前后端所有可见工作区的会话（root + 子代理）。 */
    fun allSessions(): Flow<List<ChatSession>> = queryScope()
        .flatMapLatest { scope ->
            if (scope == null) flowOf(emptyList())
            else chatSessionRepository.getAllSessionsByBackendWorkspaces(
                scope.instanceId,
                scope.workspaceIds,
                scope.legacyIn()
            )
        }
        .onEach { _isLoadingSessions.value = false }

    /** 侧边栏按当前执行后端的工作区分组，组内为根会话。 */
    fun groups(sessions: Flow<List<ChatSession>>): Flow<List<WorkspaceSessionGroup>> =
        combine(workspaceRepository.workspaces, _workspaceFocus, sessions) { workspaces, focus, sessionList ->
            val scope = buildQueryScope(workspaces, focus)
            val roots = sessionList.filter { it.parentId == null }
            val focusInstance = focus.ref?.backendInstanceId
            val visibleWorkspaces = if (focusInstance == null) workspaces
            else workspaces.filter { it.ref.backendInstanceId == focusInstance }
            visibleWorkspaces.sortedWith(
                compareBy<Workspace> { it.name.lowercase() }.thenBy { it.id }
            ).map { ws ->
                WorkspaceSessionGroup(
                    ref = ws.ref,
                    name = ws.name,
                    path = ws.path,
                    type = ws.type,
                    available = ws.available,
                    sessions = if (scope == null) emptyList() else roots
                        .filter { scope.belongsTo(it, ws.ref, ws.path) }
                )
            }
        }

    /** 当前焦点工作区的根会话。 */
    fun sessions(groups: Flow<List<WorkspaceSessionGroup>>): Flow<List<ChatSession>> =
        combine(groups, _workspaceFocus) { sessionGroups, focus ->
            sessionGroups.firstOrNull { it.ref == focus.ref }?.sessions.orEmpty()
        }

    /** 所有根会话的子代理，按父会话 id 分组，供侧边栏会话行就地展开。 */
    fun subSessions(sessions: Flow<List<ChatSession>>): Flow<Map<String, List<ChatSession>>> =
        sessions.map { list ->
            list.filter { it.parentId != null }
                .groupBy { it.parentId!! }
        }

    /** 已迁移过的「实例+工作区」组合，避免每次焦点变化都扫一遍更新。 */
    private val migratedScopeKeys = ConcurrentHashMap.newKeySet<String>()

    /**
     * 实例身份变化（旧版 SSH 身份拼 host/port/路径、改配置、profile 变化）后，
     * 旧会话的 backendInstanceId 与当前实例不一致会被列表过滤、看似消失。进入
     * 工作区时把同工作区（workspaceId+path 相同）、同内置后端类型的旧身份会话
     * 批量改挂当前实例，列表立即可见；只改实例 id，不动 repo 绑定与消息。
     */
    private suspend fun migrateOrphanSessions(focus: WorkspaceFocus) {
        val scope = buildQueryScope(workspaceRepository.workspaces.value, focus) ?: return
        val prefix = builtinInstancePrefix(scope.instanceId) ?: return
        val visible = workspaceRepository.workspaces.value
            .filter { it.ref.backendInstanceId == scope.instanceId }
        // 同路径多个工作区时按路径救援会串组，只救援路径唯一的工作区。
        val uniquePaths = visible.groupBy { it.path }
            .filterValues { it.size == 1 }.keys
        val isSsh = legacyUnconfiguredInstanceId(scope.instanceId) != null
        // 救援期望旧身份：当前 profile 四段（host/port/账号/远程路径）
        // 构造的旧身份精确匹配才救援；同 profile 改过 host 的旧会话
        // 四段不一致，不救援（数据仍在库里），绝不按 profile 前缀误绑。
        // 当前 SSH 配置未就绪（未连接）时四段未知，本轮不救援且不标记
        // 已迁移，配置就绪后下次进入工作区再试。
        val expectedOldIds = if (isSsh) {
            remoteSshConnection.config?.let { cfg ->
                legacySshInstanceIdCandidates(
                    instanceId = scope.instanceId,
                    host = cfg.host,
                    port = cfg.port,
                    username = cfg.username,
                    remoteRoot = cfg.remoteWorkspacePath
                )
            }.orEmpty()
        } else {
            emptyList()
        }
        for (workspace in visible) {
            val key = scope.instanceId + "\u0000" + workspace.id
            if (!migratedScopeKeys.add(key)) continue
            runCatchingCancellable {
                var moved = chatSessionRepository.migrateBackendInstanceId(
                    workspaceId = workspace.id,
                    workspacePath = workspace.path,
                    instancePrefix = prefix,
                    newInstanceId = scope.instanceId
                )
                // SSH 身份收敛为 profile id 后，工作区 UUID 按实例 id 分开存，
                // 同一工作区换了新 workspaceId，上面按 workspaceId 匹配迁不动
                // 旧会话（更新后列表只剩新会话）。再按四段校验通过的旧身份 +
                // 同路径救援，改挂当前实例与当前 workspaceId；救援前先把
                // 候选原身份备份落盘（可回滚记录），备份失败不救援。
                if (isSsh && workspace.path in uniquePaths) {
                    if (expectedOldIds.isEmpty()) {
                        migratedScopeKeys.remove(key)
                    } else {
                        val candidates = chatSessionRepository.legacyProfileRescueCandidates(
                            workspacePath = workspace.path,
                            expectedOldInstanceIds = expectedOldIds
                        )
                        if (candidates.isNotEmpty()) {
                            check(writeSessionRescueBackup(candidates, workspace, scope.instanceId)) {
                                "救援备份落盘失败，不改挂旧会话"
                            }
                            moved += chatSessionRepository.rescueLegacyProfileSessions(
                                workspacePath = workspace.path,
                                newWorkspaceId = workspace.id,
                                newInstanceId = scope.instanceId,
                                expectedOldInstanceIds = expectedOldIds
                            )
                        }
                    }
                }
                moved
            }.onSuccess { moved ->
                if (moved > 0) FileLogger.i(TAG, "迁移 $moved 个旧实例会话到当前后端实例，工作区 ${workspace.path}")
            }.onFailure {
                migratedScopeKeys.remove(key)
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "迁移旧实例会话失败，下次进入重试: ${it.message}")
            }
        }
    }

    /**
     * 救援前备份：把将被改挂会话的原 backendInstanceId/workspaceId
     * 追加写入 filesDir/session-rescue-backup.jsonl 并 fsync，误绑时
     * 可按记录回滚。写失败返回 false，调用方不得救援（fail-closed）。
     */
    private fun writeSessionRescueBackup(
        candidates: List<ChatSession>,
        workspace: Workspace,
        newInstanceId: String
    ): Boolean = runCatching {
        val file = java.io.File(context.filesDir, "session-rescue-backup.jsonl")
        java.io.FileOutputStream(file, true).use { out ->
            candidates.forEach { session ->
                val line = org.json.JSONObject()
                    .put("sessionId", session.id)
                    .put("workspacePath", workspace.path)
                    .put("oldBackendInstanceId", session.workspaceRef?.backendInstanceId ?: org.json.JSONObject.NULL)
                    .put("oldWorkspaceId", session.workspaceRef?.workspaceId ?: org.json.JSONObject.NULL)
                    .put("newBackendInstanceId", newInstanceId)
                    .put("newWorkspaceId", workspace.id)
                    .put("rescuedAtMs", System.currentTimeMillis())
                    .toString()
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
            }
            out.flush()
            out.fd.sync()
        }
        true
    }.onFailure {
        FileLogger.w(TAG, "救援备份落盘失败，不改挂旧会话: ${it.message}")
    }.getOrDefault(false)

    /** 订阅当前工作区：首屏按配置决定是立即落地还是等调用方配置后再落地。 */
    suspend fun observeCurrentWorkspace(host: Host) {
        workspaceRepository.current.collect { workspace ->
            if (workspace == null) {
                if (restoreSavedSessionConfigured) clearCurrentWorkspace(host) else pendingInitialWorkspace = null
                return@collect
            }
            if (!restoreSavedSessionConfigured) {
                pendingInitialWorkspace = workspace
            } else {
                applyCurrentWorkspace(workspace, host)
            }
        }
    }

    /**
     * 工作区焦点变化时的会话落点：待跟进/待新建会话、上次选中、启动模式与空会话回收。
     * [scope] 用于启动不随焦点变化取消的后台回收任务。
     */
    suspend fun observeWorkspaceFocus(host: Host, scope: CoroutineScope) {
        _workspaceFocus.collectLatest { focus ->
            val path = focus.path
            val ref = focus.ref ?: return@collectLatest
            if (path.isBlank()) return@collectLatest
            host.resetExternalForWorkspaceSwitch()
            migrateOrphanSessions(focus)
            val roots = workspaceSessionsSnapshot(focus)
            val pending = pendingFollowSession?.takeIf {
                it.workspacePath == path && it.ref == ref
            }
            val pendingNew = pendingNewSessionWorkspace?.takeIf { it.first == ref && it.second == path }
            val pendingSession = pending?.sessionId?.let { sessionInWorkspace(focus, it) }
            if (pending != null) pendingFollowSession = null
            if (pendingNew != null) pendingNewSessionWorkspace = null
            val recent = roots.maxByOrNull { it.updatedAt }
            // Activity 被回收重建时，若原会话仍在运行，优先回到它，而不是跳去新会话。
            val saved = sessionSelectionStore.load()
            val savedId = saved.first?.takeIf { saved.second == path }?.takeIf { id ->
                sessionInWorkspace(focus, id) != null
            }
            val pendingSessionId = pendingSession?.id
            // 焦点抖动恢复优先于启动模式：断连重连回到同一工作区时回到抖动前会话，
            // 不新建空会话。待跟进/待新建是用户明确动作，仍排在抖动恢复之前。
            // 抖动期间用户已主动切到本工作区另一会话时，以当前选中为准，
            // 焦点恢复不得把他切回抖动前会话（UI 层跨会话串话）。
            val currentValidId = _currentSessionId.value
                ?.takeIf { sessionInWorkspace(focus, it) != null }
            val jitterRestoreId = if (pendingSessionId == null && pendingNew == null &&
                (currentValidId == null ||
                    currentValidId == freshFocusLossSnapshot(ref, path)?.sessionId)
            ) {
                freshFocusLossSnapshot(ref, path)?.sessionId
                    ?.takeIf { sessionInWorkspace(focus, it) != null }
            } else {
                null
            }
            val restoreSavedSession = restoreSavedSessionOnInitialWorkspace
            restoreSavedSessionOnInitialWorkspace = false
            val savedSessionRunning = savedId?.let(agentRunManager::isSessionRunning) == true
            val startupSessionMode = if (
                pendingSessionId == null && pendingNew == null && jitterRestoreId == null &&
                currentValidId == null &&
                !(restoreSavedSession && savedId != null) && !savedSessionRunning
            ) {
                generalSettingsRepository.startupSessionMode()
            } else {
                null
            }
            val emptyRecentSessionId = recent?.id?.takeIf {
                startupSessionMode == StartupSessionMode.NEW_SESSION && sessionUseCase.isSessionEmpty(it)
            }
            val targetId = if (pendingNew != null) {
                mcpManager.reconnectUnconnectedAsync()
                val newId = createAndUpsertSession(ref, path)
                observationEvents.sessionCreated(newId, source = "user", workspaceRef = ref)
                newId
            } else {
                resolveStartupSessionId(
                    pendingSessionId = pendingSessionId,
                    currentSessionId = currentValidId,
                    jitterRestoreSessionId = jitterRestoreId,
                    savedSessionId = savedId,
                    restoreSavedSession = restoreSavedSession,
                    savedSessionRunning = savedSessionRunning,
                    recentSessionId = recent?.id,
                    emptyRecentSessionId = emptyRecentSessionId,
                    startupSessionMode = startupSessionMode
                ) ?: createAndUpsertSession(ref, path)
            }
            select(targetId)
            if (targetId == jitterRestoreId) focusLossSnapshots.remove(focusLossKey(ref, path))
            if (targetId == pendingSessionId) pending?.messageId?.let { host.revealMessage(targetId, it) }
            // 显式固定了初始模式时，复用的空会话也要跟上，否则改完设置回到聊天页看到的仍是旧模式；
            // 「记住上次选择」不动它：空会话自己的模式就是用户上次的选择。
            if (targetId == emptyRecentSessionId) {
                val explicit = generalSettingsRepository.explicitSessionMode()
                val current = roots.firstOrNull { it.id == targetId }?.mode
                if (explicit != null && current != null && current != explicit) {
                    sessionUseCase.updateMode(targetId, explicit.name)
                }
            }

            // 空会话回收每个工作区首次进入时执行一次；删除前重查 busy 家族与消息，避免刮掉刚开始执行的会话。
            val staleEmptyIds = if (recycledWorkspaceKeys.add(ref.stableKey)) {
                val bridgeBound = bridgeBoundSessionIds()
                val withMessages = messageRepository.sessionsWithMessages(roots.map { it.id }.filter { it != targetId })
                roots.filter { it.id != targetId && it.id !in withMessages && it.id !in bridgeBound }.map { it.id }
            } else {
                emptyList()
            }
            if (staleEmptyIds.isNotEmpty()) {
                scope.launch(Dispatchers.IO) {
                    staleEmptyIds.forEach { id ->
                        val family = sessionUseCase.collectFamilyIds(id)
                        val busy = family.any { sessionId ->
                            agentRunManager.isSessionRunning(sessionId) ||
                                sessionId in agentRunManager.runningCommandSessions.value ||
                                agentRunManager.queuedRequests.value[sessionId].orEmpty().isNotEmpty()
                        }
                        if (!busy && !messageRepository.hasMessages(id)) {
                            sessionUseCase.deleteSession(id)
                        }
                    }
                }
            }
        }
    }

    /**
     * 机器人桥接绑定中的会话 id（peer 绑定 + 账号固定会话）。
     * 这类会话即使暂时为空也不能被空会话回收删除、也不能被 App「新建会话」
     * 复用串话：绑定还指着它，删掉后机器人下一条消息只能报「原来的会话
     * 已被删除」再新建，用户看到的就是旧会话被清空。
     */
    private suspend fun bridgeBoundSessionIds(): Set<String> = runCatchingCancellable {
        val ids = mutableSetOf<String>()
        imBridgeStore.loadBindings().values.forEach { ids += it.sessionId }
        imBridgeStore.loadConfig().accounts.forEach {
            if (it.sessionId.isNotBlank()) ids += it.sessionId
        }
        ids
    }.getOrDefault(emptySet())

    /** 记住当前会话：Activity 被回收重建后按它恢复。 */
    suspend fun observeSelectionPersistence() {
        combine(_currentSessionId, _currentWorkspace) { id, ws -> id to ws }
            .collect { (id, ws) ->
                if (id != null && ws.isNotBlank()) {
                    sessionSelectionStore.save(id, ws)
                }
            }
    }

    /**
     * 新建会话；工作区里已有空会话时直接切过去复用（当前会话为空则优先），
     * 避免堆积空会话。连点串行：每次点击都 launch 一个协程，并发两次都会
     * 在对方落库前查到「无可复用空会话」而各建一个；故经 [newSessionMutex]
     * 排队执行，后到者进来时先到者的空会话已落库并被复用选中，不再
     * 全局丢弃（切区后点击新建不会被上一工作区的进行中新建误丢）。
     */
    suspend fun newSession(host: Host) {
        // 点击时快照焦点：排队期间用户切区，后到点击按其点击时的工作区
        // 建会话，不被执行时的最新焦点串话。
        val focus = _workspaceFocus.value
        newSessionMutex.withLock { newSessionLocked(host, focus) }
    }

    private suspend fun newSessionLocked(host: Host, focus: WorkspaceFocus) {
        host.leaveExternalSession()
        val ref = focus.ref
        val ws = focus.path
        if (ws.isBlank() || ref == null) return
        val curId = _currentSessionId.value
        val scope = buildQueryScope(workspaceRepository.workspaces.value, focus)
        val currentBelongs = curId?.let { id ->
            sessionUseCase.getSessionById(id)?.let { scope?.belongsTo(it, ref, ws) == true }
        } == true
        val bridgeBound = bridgeBoundSessionIds()
        val reusableId = if (
            curId != null && curId !in bridgeBound && currentBelongs && sessionUseCase.isSessionEmpty(curId)
        ) {
            curId
        } else {
            val candidates = workspaceSessionsSnapshot(focus)
            val withMessages = messageRepository.sessionsWithMessages(candidates.map { it.id })
            candidates.filter { it.id !in withMessages && it.id !in bridgeBound }
                .maxByOrNull { it.updatedAt }?.id
        }
        if (reusableId != null) {
            select(reusableId)
            return
        }
        // 新会话时异步重连未连接的 MCP server，让 manageMcp 新增的配置真正生效；
        // 不阻塞会话创建——MCP 环境未就绪/超时时不能卡住「新建会话」。
        mcpManager.reconnectUnconnectedAsync()
        val sid = createAndUpsertSession(ref, ws)
        observationEvents.sessionCreated(sid, source = "user", workspaceRef = ref)
        select(sid)
    }

    /** 内置工作流 id 归一：空串与内置工作流都视为「未选中」。 */
    fun normalizedWorkflowId(workflowId: String?): String? =
        workflowId?.trim()?.takeIf {
            it.isNotEmpty() && it != AgentWorkflowRegistry.BUILTIN_WORKFLOW_ID
        }

    suspend fun deleteSessions(ids: Set<String>, host: Host, deleteRepo: Boolean = false) {
        if (ids.isEmpty()) return
        val allDeletedIds = mutableSetOf<String>()
        ids.forEach { id ->
            val deletedSession = sessionUseCase.getSessionById(id)
            if (deletedSession?.parentId != null) {
                subAgentEventBus.release(id)
            }
            // 先停运行并等待退出，防删后落盘复活；检查点必须在 deleteSession
            // 收集产物路径之后再清，否则产物列表为空。
            val family = sessionUseCase.collectFamilyIds(id)
            family.forEach { agentRunManager.cancelSessionAndJoin(it) }
            val deleted = sessionUseCase.deleteSession(id, deleteRepo)
            deleted.forEach { checkpointManager.clearSessionCheckpoints(it) }
            allDeletedIds.addAll(deleted)
        }

        allDeletedIds.forEach { sid ->
            agentRunManager.clearSessionRuntimeState(sid)
        }
        host.onSessionsDeleted(allDeletedIds)

        if (_currentSessionId.value in allDeletedIds) {
            select(nextSessionIdInCurrentWorkspace())
        }
    }

    suspend fun deleteSession(id: String, host: Host, deleteRepo: Boolean = false) {
        // 删掉运行中的子代理时先取它的父会话与标题（删库后就取不到了），稍后告知父代理。
        // 删的是父会话时无需通知（父会话本身也没了），但级联删掉的子会话仍要交回并发槽位。
        val deletedSession = sessionUseCase.getSessionById(id)
        val stoppedSubAgent = deletedSession?.takeIf { it.parentId != null && subAgentEventBus.release(id) }

        val family = sessionUseCase.collectFamilyIds(id)
        family.forEach { agentRunManager.cancelSessionAndJoin(it) }
        val deletedIds = sessionUseCase.deleteSession(id, deleteRepo)
        deletedIds.forEach { checkpointManager.clearSessionCheckpoints(it) }

        deletedIds.forEach { sid ->
            agentRunManager.clearSessionRuntimeState(sid)
        }
        host.onSessionsDeleted(deletedIds.toSet())

        if (_currentSessionId.value in deletedIds) {
            select(nextSessionIdInCurrentWorkspace())
        }

        stoppedSubAgent?.let { sub ->
            agentRunManager.notifyParentSubAgentStopped(
                parentSessionId = sub.parentId!!,
                subSessionId = sub.id,
                title = sub.title,
                detail = context.getString(R.string.chat_subagent_deleted_detail)
            )
        }
    }

    /** 重命名会话标题。仅更新 title，不改 updatedAt，列表顺序保持不变。 */
    suspend fun renameSession(id: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        sessionUseCase.updateTitle(id, trimmed)
    }

    /** 置顶/取消置顶会话。置顶后排在列表最前（置顶分组），不改 updatedAt。 */
    suspend fun togglePinSession(id: String, sessions: List<ChatSession>) {
        val pinned = sessions.find { it.id == id }?.isPinned ?: return
        sessionUseCase.updatePinned(id, !pinned)
    }

    /**
     * 从指定消息处分叉新会话：复制该消息（含）之前的全部消息，标题「Fork of 原标题」，
     * 复制 provider/model/mode/思考档位/目标等配置，token 计数按复制消息重算，不复制
     * checkpoint/todo/LLM 调用记录（分叉是干净副本），完成后切换到新会话。
     *
     * 截断点按 timestamp 取前缀，与 rewind 同口径；被上下文压缩吞掉的旧消息 UI 不展示、
     * 选不中，分叉点必在压缩摘要之后，摘要行按时间戳自然随副本带走，回放上下文完整。
     */
    suspend fun forkFromMessage(messageId: String, host: Host) {
        val sourceId = _currentSessionId.value ?: return
        try {
            val target = messageRepository.getMessageById(messageId) ?: return
            if (target.sessionId != sourceId) return
            if (target.isCompactionMarker || target.isContextSummary) return
            val source = chatSessionRepository.getById(sourceId) ?: return

            val copied = trimIncompleteTurnTail(
                messageRepository.getMessagesBySessionOnce(sourceId).filter { it.timestamp <= target.timestamp }
            )
            if (copied.isEmpty()) return

            val now = System.currentTimeMillis()
            val forkId = UUID.randomUUID().toString()
            val sourceWorkspace = source.workspaceRef?.let { workspaceRepository.resolveWorkspace(it) }
            val forkRepoPath = if (source.repoPath != null) {
                sessionRepoStore.copyFrom(sourceWorkspace, source.repoPath, forkId)
            } else {
                null
            }
            val fork = source.copy(
                id = forkId,
                title = context.getString(R.string.chat_fork_title, source.title),
                createdAt = now,
                updatedAt = now,
                goalTurnCount = 0,
                goalStartInputTokens = 0,
                goalStartOutputTokens = 0,
                totalInputTokens = copied.sumOf { it.inputTokens },
                totalOutputTokens = copied.sumOf { it.outputTokens },
                lastInputTokens = 0,
                isPinned = false,
                parentId = null,
                subagentType = null,
                repoPath = forkRepoPath ?: source.repoPath,
                repoOwnerSessionId = forkRepoPath?.let { forkId }
            )
            chatSessionRepository.upsert(fork)
            // 副本行换新 id 后，压缩归属必须同步重映射：此前 compactedBySummaryId
            // 仍指原会话摘要 id，分叉里查无此行，归属失效（回滚恢复逻辑会把
            // 已压缩原文误恢复、或摘要被删时对不上）。归属摘要不在复制范围内
            // （分叉点在摘要之前）时原文恢复为未压缩，避免无摘要顶替却消失。
            val idMap = copied.associate { it.id to UUID.randomUUID().toString() }
            messageRepository.insertAll(
                copied.map { record ->
                    val mappedSummaryId = record.compactedBySummaryId?.let { idMap[it] }
                    record.copy(
                        id = idMap.getValue(record.id),
                        sessionId = fork.id,
                        compactedBySummaryId = mappedSummaryId,
                        isCompacted = record.isCompacted &&
                            (record.compactedBySummaryId == null || mappedSummaryId != null)
                    )
                }
            )
            host.leaveExternalSession()
            selectIfChanged(fork.id)
        } catch (e: Exception) {
            FileLogger.e(TAG, "分叉会话失败", e)
        }
    }

    /** 导出单个会话为无密码备份格式（tar.gz），流式写入 [output]（调用方打开，本方法负责关闭）。 */
    suspend fun exportSession(sessionId: String, output: OutputStream): Boolean {
        return try {
            backupManager.exportSession(sessionId, output)
            true
        } catch (e: Exception) {
            FileLogger.e(TAG, "exportSession failed", e)
            false
        } finally {
            runCatching { output.close() }
        }
    }

    suspend fun setMode(sessionId: String, mode: AgentMode) {
        val workspaceRef = observationEvents.captureWorkspaceRef()
        val previous = sessionUseCase.updateMode(sessionId, mode.name) ?: return
        // 只有用户在工具栏的主动切换才计入「上次选择」；AI 经 planMode 进出 PLAN 与 goal 强切 BUILD 都不算。
        sessionModeMemory.rememberUserMode(mode)
        observationEvents.modeChanged(sessionId, previous.name, mode.name, source = "user", workspaceRef = workspaceRef)
        // 工作期间切换：把新模式作为系统事件投递给运行中的 agent，本轮即时生效（见 StatefulAgentWorkflow）。
        // 连续切换时队列只保留最新一次，AI 只看到最终模式而非中间状态。
        // 空闲时无需投递——下一轮开轮会按新模式注入一次提醒。
        if (agentRunManager.isSessionRunning(sessionId)) {
            agentNotificationCenter.enqueue(
                sessionId,
                PendingNotification(
                    kind = AgentNotificationKind.MODE_CHANGE,
                    sourceId = "user",
                    title = mode.name,
                    outcome = NotificationOutcome.COMPLETED,
                    newMode = mode
                )
            )
        }
    }

    suspend fun setReasoningEffort(sessionId: String, effort: ReasoningEffort) {
        sessionUseCase.updateReasoningEffort(sessionId, effort.name)
        // 同步记忆到模型级默认档位，供后续新建会话沿用
        val s = sessionUseCase.getSessionById(sessionId)
        val pid = s?.providerId
        val model = s?.model
        if (!pid.isNullOrBlank() && !model.isNullOrBlank()) {
            modelReasoningEffortRepository.set(pid, model, effort.name)
        }
    }

    suspend fun setFastMode(sessionId: String, enabled: Boolean) {
        sessionUseCase.updateFastMode(sessionId, enabled)
    }

    suspend fun setWorkflow(sessionId: String, normalizedWorkflowId: String?) {
        val existing = sessionUseCase.getSessionById(sessionId)
        if (existing?.workflowId == normalizedWorkflowId) return
        sessionUseCase.updateWorkflow(sessionId, normalizedWorkflowId, workflowState = null)
    }

    suspend fun setProviderModel(sessionId: String, providerId: String, model: String) {
        agentRunManager.clearContextUsage(sessionId)
        val workspaceRef = observationEvents.captureWorkspaceRef()
        val previous = sessionUseCase.changeProviderModel(sessionId, providerId, model) ?: return
        observationEvents.modelChanged(sessionId, previous.providerId, previous.model, providerId, model, workspaceRef)
        agentRunManager.clearContextUsage(sessionId)
        // 空会话中的选择视为「新会话默认模型」，供下次新建会话沿用
        if (sessionUseCase.isSessionEmpty(sessionId)) {
            defaultModelSettingsRepository.setDefaultModel(providerId, model)
        }
    }

    /** 「思考自动展开」偏好：没有手动展开/收起记录的思考卡片默认是否展开正文。 */
    fun autoExpandReasoning(): Flow<Boolean> = generalSettingsRepository.autoExpandReasoningFlow

    /** 「思考完成自动收回」偏好：流式思考从 live 变为已结束后，把卡片收起。 */
    fun autoCollapseReasoningDone(): Flow<Boolean> = generalSettingsRepository.autoCollapseReasoningDoneFlow

    /** 当前会话的 todo 列表。 */
    fun todoItems(currentSessionId: StateFlow<String?>): Flow<List<TodoItem>> = currentSessionId
        .flatMapLatest { id ->
            if (id.isNullOrBlank()) flowOf(emptyList())
            else todoRepository.observeBySession(id)
        }

    private suspend fun nextSessionIdInCurrentWorkspace(): String? {
        val focus = _workspaceFocus.value
        val ref = focus.ref ?: return null
        if (focus.path.isBlank()) return null
        return workspaceSessionsSnapshot(focus).firstOrNull()?.id
            ?: createAndUpsertSession(ref, focus.path)
    }

    /** 当前没有选中会话时补选或补建一个，返回会话 id。 */
    suspend fun ensureSession(): String {
        _currentSessionId.value?.let { return it }
        val focus = _workspaceFocus.value
        val ref = focus.ref
        if (focus.path.isBlank() || ref == null) return ""
        val id = workspaceSessionsSnapshot(focus).firstOrNull()?.id
            ?: createAndUpsertSession(ref, focus.path)
        select(id)
        return id
    }

    /** 新建会话并落库，返回 id。 */
    private suspend fun createAndUpsertSession(workspaceRef: WorkspaceRef, workspacePath: String): String {
        val base = createSession(workspaceRef, workspacePath)
        val workspace = workspaceRepository.resolveWorkspace(workspaceRef)
        val repoPath = sessionRepoStore.create(workspace, base.id)
        val s = if (repoPath != null) {
            base.copy(repoPath = repoPath, repoOwnerSessionId = base.id)
        } else {
            base
        }
        sessionUseCase.upsertSession(s)
        return s.id
    }

    /**
     * 创建新会话并按「新会话默认模型」绑定 provider/model、按「新会话默认模式」设定初始模式；未设置默认模型时回退全局 active provider。
     * 所有新建会话的入口（冷启动、新建、删除兜底、ensureSession）都走这里。
     */
    private suspend fun createSession(workspaceRef: WorkspaceRef, workspacePath: String): ChatSession {
        val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = if (providerId != null && model != null) {
            modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.MEDIUM.name
        } else {
            ReasoningEffort.MEDIUM.name
        }
        return sessionUseCase.newSession(
            workspaceRef = workspaceRef,
            workspacePath = workspacePath,
            providerId = providerId,
            model = model,
            reasoningEffort = effort,
            mode = generalSettingsRepository.newSessionMode()
        )
    }

    /**
     * 截齐尾部不完整的轮次：末尾是 TOOL 行（配对的 assistant 工具调用被截走）或带
     * toolCalls 的 ASSISTANT 行（工具结果在截断点之后）时从末尾逐行丢弃，保证副本
     * 以完整轮次收尾——否则回放时出现悬挂 tool_use，Anthropic 等端点会直接 400。
     */
    private fun trimIncompleteTurnTail(messages: List<AgentMessageRecord>): List<AgentMessageRecord> {
        var result = messages
        while (result.isNotEmpty()) {
            val last = result.last()
            val incomplete = last.role == MessageRole.TOOL ||
                (last.role == MessageRole.ASSISTANT && !last.toolCallsJson.isNullOrBlank())
            if (!incomplete) break
            result = result.dropLast(1)
        }
        return result
    }

    private companion object {
        const val TAG = "AIAgentViewModel"

        /** 空 legacy 列表的占位路径，避免 Room 生成空 IN 列表。 */
        const val LEGACY_NONE_PATH = "\u0000"

        /** 焦点抖动恢复窗口：断连重连/容器重启通常在此时间内回到同一工作区。 */
        const val FOCUS_JITTER_WINDOW_MS = 10 * 60_000L
    }
}

/**
 * 内置后端实例 id 的类型前缀（实例 id 形如 `builtin:remote-ssh:<持久配置 id>`）。
 * 旧身份会话迁移只在同类型内进行，插件后端实例不参与，避免跨后端串会话。
 */
internal fun builtinInstancePrefix(instanceId: String): String? = when {
    instanceId.startsWith("builtin:remote-ssh:") -> "builtin:remote-ssh:"
    instanceId.startsWith("builtin:local-proot:") -> "builtin:local-proot:"
    else -> null
}

/**
 * SSH 身份收敛前「未配置」旧身份（`builtin:remote-ssh:unconfigured:<profileId>`），
 * 供旧会话救援匹配；非 SSH 实例或 profileId 为空返回 null，不救援。
 */
internal fun legacyUnconfiguredInstanceId(instanceId: String): String? {
    val prefix = "builtin:remote-ssh:"
    if (!instanceId.startsWith(prefix)) return null
    val profileId = instanceId.removePrefix(prefix)
    if (profileId.isBlank() || profileId.contains('\u0000')) return null
    return prefix + "unconfigured:" + profileId
}

/**
 * 按当前 SSH profile 四段构造期望旧身份列表，供救援精确匹配：
 * `builtin:remote-ssh:<profileId>\0<host>\0<port>\0<账号>\0<远程路径>`。
 * host 大小写、远程路径尾斜杠做归一变体；账号大小写敏感原样。
 * 任一段缺失/非法（空、含 NUL、端口越界）返回空表——四段校验不了
 * 就不救援，绝不退化为按 profile 前缀匹配。
 */
internal fun legacySshInstanceIdCandidates(
    instanceId: String,
    host: String,
    port: Int,
    username: String,
    remoteRoot: String
): List<String> {
    val prefix = "builtin:remote-ssh:"
    if (!instanceId.startsWith(prefix)) return emptyList()
    val profileId = instanceId.removePrefix(prefix)
    if (profileId.isBlank() || profileId.contains('\u0000')) return emptyList()
    val cleanHost = host.trim()
    val cleanUser = username.trim()
    val cleanRoot = remoteRoot.trim()
    if (cleanHost.isEmpty() || cleanUser.isEmpty() || cleanRoot.isEmpty()) return emptyList()
    if (port !in 1..65535) return emptyList()
    if (listOf(cleanHost, cleanUser, cleanRoot).any { it.contains('\u0000') }) return emptyList()
    val hosts = listOf(cleanHost, cleanHost.lowercase()).distinct()
    val rootTrimmed = cleanRoot.trimEnd('/').ifBlank { "/" }
    val roots = listOf(cleanRoot, rootTrimmed, "$rootTrimmed/").distinct()
    return hosts.flatMap { h ->
        roots.map { r ->
            listOf(instanceId, h, port.toString(), cleanUser, r).joinToString("\u0000")
        }
    }.distinct()
}

/** 启动时落到哪个会话：待跟进 > 焦点抖动恢复 > 恢复上次选中 > 运行中的上次会话 > 按启动模式选最近/空会话，都没有则新建。 */
internal fun resolveStartupSessionId(
    pendingSessionId: String?,
    savedSessionId: String?,
    restoreSavedSession: Boolean,
    savedSessionRunning: Boolean,
    recentSessionId: String?,
    emptyRecentSessionId: String?,
    startupSessionMode: StartupSessionMode?,
    jitterRestoreSessionId: String? = null,
    currentSessionId: String? = null
): String? = when {
    pendingSessionId != null -> pendingSessionId
    // 当前选中仍属本工作区（抖动期间用户主动切换）：不被抖动恢复/启动模式覆盖。
    currentSessionId != null -> currentSessionId
    jitterRestoreSessionId != null -> jitterRestoreSessionId
    restoreSavedSession && savedSessionId != null -> savedSessionId
    savedSessionRunning && savedSessionId != null -> savedSessionId
    recentSessionId == null -> null
    startupSessionMode == StartupSessionMode.RECENT_SESSION -> savedSessionId ?: recentSessionId
    emptyRecentSessionId != null -> emptyRecentSessionId
    else -> null
}
