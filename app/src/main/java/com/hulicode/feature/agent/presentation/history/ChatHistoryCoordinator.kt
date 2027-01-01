package com.hulicode.feature.agent.presentation.history

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.checkpoint.CheckpointManager
import com.hulicode.feature.agent.domain.model.UserMessageAnchor
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.hulicode.feature.agent.domain.session.external.ExternalSessionSummary
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.presentation.ChatMessagesState
import com.hulicode.feature.agent.presentation.ChatSearchHit
import com.hulicode.feature.agent.presentation.ChatSearchState
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.repository.CheckpointRepository
import com.hulicode.feature.agent.presentation.component.RewindOption
import com.hulicode.feature.agent.presentation.hasVisibleContent
import com.hulicode.feature.agent.presentation.run.AgentRunManager
import com.hulicode.feature.agent.presentation.session.SessionCoordinator
import com.hulicode.core.workspace.model.WorkspaceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 聊天历史协调器：当前会话的消息分页、聊天记录搜索、右侧导航条锚点与跳转，以及回滚代码/会话到检查点。
 *
 * 不持有协程作用域：消息与锚点以冷流交出，由聊天页 ViewModel 用 viewModelScope 订阅。
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ChatHistoryCoordinator @Inject constructor(
    private val messageRepository: MessageRepository,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val checkpointRepository: CheckpointRepository,
    private val checkpointManager: CheckpointManager,
    private val agentRunManager: AgentRunManager
) {
    private val _messageLimit = MutableStateFlow<Map<String, Int>>(emptyMap())

    // 默认一页 100 条：长工具任务一轮就几十条，30 条会让刚回答完的上文立刻被
    // 挤出页面、看起来像历史消失。补载上限按会话保留、发新消息不重置。
    private val defaultLimit = DEFAULT_MESSAGE_LIMIT

    /**
     * 每会话最近一次成功读到的消息帧：读库失败时保留它，不拿空列表覆盖。
     * 只保留最近 2 个会话：每帧最高 900 条截断后消息，保留 16 帧在
     * 256MB 机型上是数十 MB 常驻，读失败兜底不值得这个代价。
     */
    private val lastGoodStates = object : LinkedHashMap<String, ChatMessagesState>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChatMessagesState>): Boolean =
            size > 2
    }

    /**
     * 分页上限的天花板：整页消息（含正文 / 思考 / 工具参数）会常驻内存，每次表变更还要整页重查，
     * 上限不封顶时一次跳转到早期消息就能把几千条读进堆里。到达上限后不再补载，待定位消息找不到就放弃。
     */
    // 上限太低时长会话滑到顶就是一堵硬墙、更早的历史永远看不到（导航条跳转同样被截断）。
    // 900 条配合分页查询的列截断与后台渲染项重建，常驻内存仍可控；再高则整页重查与
    // 重转换的卡顿和 OOM 风险一起上来。
    private val maxMessageLimit = 900
    private val loadedMessageLimits = mutableMapOf<String, Int>()

    /** 上一页还没落稳时收到的补载请求：落稳后自动补上，不能直接丢弃让用户卡在顶部。 */
    private val pendingLoadMore = mutableSetOf<String>()

    /** 聊天记录搜索：命中条数上限、输入防抖、片段上下文宽度、定位时预留的分页余量。 */
    private val chatSearchLimit = 50
    private val chatSearchDebounceMs = 300L
    private val snippetContext = 40
    private val messageLimitMargin = 5

    private val _chatSearchQuery = MutableStateFlow("")
    val chatSearchQuery: StateFlow<String> = _chatSearchQuery.asStateFlow()

    /** 待定位的消息（会话 id to 消息 id）；聊天页滚动到位或确认无法定位后消费清除。 */
    private val _pendingScrollMessage = MutableStateFlow<Pair<String, String>?>(null)
    val pendingScrollMessage: StateFlow<Pair<String, String>?> = _pendingScrollMessage.asStateFlow()

    /**
     * 当前会话的消息状态：外部会话直接透传插件给出的消息，本地会话走 Room 分页流。
     */
    fun messages(
        currentSessionId: StateFlow<String?>,
        externalActive: StateFlow<ExternalSessionSummary?>,
        externalMessages: StateFlow<ChatMessagesState>
    ): Flow<ChatMessagesState> = combine(
        currentSessionId,
        _messageLimit,
        externalActive,
        externalMessages
    ) { id, limitMap, ext, extState ->
        Triple(id, limitMap[id] ?: defaultLimit, if (ext != null) extState else null)
    }
        .flatMapLatest { (id, limit, extState) ->
            if (extState != null) {
                flowOf(extState)
            } else if (id == null) {
                flowOf(ChatMessagesState(null, emptyList(), loaded = false))
            } else {
                messageRepository.getMessagesBySessionPaged(id, limit).map { list ->
                    val state = ChatMessagesState(
                        sessionId = id,
                        messages = list.asSequence()
                            .filterNot {
                                it.role == MessageRole.ASSISTANT.name &&
                                    !it.content.hasVisibleContent() &&
                                    it.reasoning.isNullOrEmpty()
                            }
                            .map { entity -> entity.toUIMessage() }
                            .toList(),
                        loaded = true,
                        hasMore = list.size >= limit && limit < maxMessageLimit,
                        isLoadingMore = false,
                        limit = limit
                    )
                    synchronized(lastGoodStates) { lastGoodStates[id] = state }
                    state
                }.catch { e ->
                    // 单行过大（旧数据/备份导入绕过写入上限）等读库异常不能崩进程，
                    // 也不能降级为空列表装作历史没了：保留上一帧消息，hasMore 置真
                    // 让上滑补载/retryLoad 能重新查询重试；首读就失败时同样可重试。
                    FileLogger.e(TAG, "读取会话消息失败，保留上一帧并等待重试", e)
                    val lastGood = synchronized(lastGoodStates) { lastGoodStates[id] }
                    emit(retainedStateOnReadFailure(lastGood, id, limit))
                }.flowOn(Dispatchers.Default)
                    .onEach {
                        loadedMessageLimits[id] = limit
                        // 补载请求在上一页落稳前到达时先排队，落稳后自动抬升一页，
                        // 否则这次手势被守卫吞掉、用户停在顶部再也触发不了下一页。
                        if (pendingLoadMore.remove(id)) {
                            raiseLimitByPage(id)
                        }
                    }
            }
        }

    /**
     * 搜索状态：可见工作区范围与关键词变化时防抖后查询，命中映射为带片段的 UI 模型。
     * 查询走 IO 调度器，避免 LIKE 全表扫描卡住主线程。
     */
    fun search(scopeChanges: Flow<SessionCoordinator.WorkspaceQueryScope?>): Flow<ChatSearchState> =
        combine(scopeChanges, _chatSearchQuery) { scope, query -> scope to query }
            .debounce(chatSearchDebounceMs)
            .flatMapLatest { (scope, query) ->
                val keyword = query.trim()
                if (scope == null || keyword.isEmpty()) {
                    flowOf(ChatSearchState(query = query))
                } else {
                    flow {
                        emit(ChatSearchState(query = query, loading = true))
                        val hits = withContext(Dispatchers.IO) {
                            messageRepository.searchInBackendWorkspaces(
                                scope.instanceId,
                                scope.workspaceIds,
                                scope.legacyPaths.ifEmpty { listOf(LEGACY_NONE_PATH) },
                                escapeLike(keyword),
                                chatSearchLimit
                            ).map { m ->
                                ChatSearchHit(
                                    sessionId = m.sessionId,
                                    sessionTitle = m.sessionTitle,
                                    messageId = m.messageId,
                                    snippet = buildSnippet(m.content, keyword),
                                    timestamp = m.timestamp,
                                    workspaceRef = m.backendInstanceId?.let { backend ->
                                        m.workspaceId?.let { workspaceId -> WorkspaceRef(backend, workspaceId) }
                                    },
                                    workspacePath = m.workspacePath
                                )
                            }
                        }
                        emit(ChatSearchState(query = query, hits = hits))
                    }
                }
            }

    /**
     * 当前会话的全部用户消息（轻量投影，按时间正序），供聊天区右侧导航条使用。
     *
     * 导航条要能跳到会话任意一轮，而 [messages] 只装当前分页内的消息，靠它算会在刚打开会话时只看到最新几条、
     * 要手动上滑补载才补齐。这里只取 id / timestamp / content，不把历史正文一并读进内存；外部会话源不走 Room，返回空。
     */
    fun anchors(
        currentSessionId: StateFlow<String?>,
        externalActive: StateFlow<ExternalSessionSummary?>
    ): Flow<List<UserMessageAnchor>> = combine(currentSessionId, externalActive) { id, ext ->
        if (ext != null) null else id
    }
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else messageRepository.getUserMessageAnchors(id)
        }

    fun updateChatSearchQuery(query: String) {
        _chatSearchQuery.value = query
    }

    /** 切区后搜索限定到新范围，旧关键词作废。 */
    fun clearSearchQuery() {
        _chatSearchQuery.value = ""
    }

    fun clearChatSearch() {
        clearSearchQuery()
        _pendingScrollMessage.value = null
    }

    fun consumePendingScroll() {
        _pendingScrollMessage.value = null
    }

    /** 为当前会话补载更早的消息；已在上限时不处理，上一页未落稳时排队等落稳后自动补。 */
    fun loadMore(sessionId: String, current: ChatMessagesState) {
        if (current.sessionId != sessionId || !current.loaded || !current.hasMore) return
        val currentLimit = _messageLimit.value[sessionId] ?: defaultLimit
        if (currentLimit >= maxMessageLimit) return
        if (loadedMessageLimits[sessionId] != currentLimit) {
            pendingLoadMore += sessionId
            return
        }
        raiseLimitByPage(sessionId)
    }

    private fun raiseLimitByPage(sessionId: String) {
        val currentLimit = _messageLimit.value[sessionId] ?: defaultLimit
        if (currentLimit >= maxMessageLimit) return
        // 按当前上限的一定比例递增：一轮长过程折叠后可见项很少，定步长要连续补载很多次才能翻过它。
        // 单次步长封顶 90：每次补载都要重查、重转换并重建列表，步长随上限无界增长会让单次卡顿越来越长。
        setMessageLimit(
            sessionId,
            (currentLimit + (currentLimit / 2).coerceIn(30, 90)).coerceAtMost(maxMessageLimit)
        )
    }

    /**
     * 读库失败后的重试入口：抬高一页上限触发重新查询（失败帧 hasMore 为真，
     * 上滑补载走同一路径）。已在上限时回落一条再查，避免上限不变查不重跑。
     */
    fun retryLoad(sessionId: String) {
        val currentLimit = _messageLimit.value[sessionId] ?: defaultLimit
        if (currentLimit >= maxMessageLimit) {
            setMessageLimit(sessionId, maxMessageLimit - 1)
        } else {
            raiseLimitByPage(sessionId)
        }
    }

    /** 写入分页上限并修剪旧会话条目；当前会话的补载进度永不因发新消息被重置。 */
    private fun setMessageLimit(sessionId: String, limit: Int) {
        var next = _messageLimit.value + (sessionId to limit)
        if (next.size > MAX_TRACKED_SESSIONS) {
            next = next.entries
                .filter { it.key == sessionId }
                .plus(next.entries.filter { it.key != sessionId }.takeLast(MAX_TRACKED_SESSIONS - 1))
                .associate { it.key to it.value }
        }
        _messageLimit.value = next
    }

    /** 搜索命中跳转：先把分页上限抬到足以包含目标消息，再登记待定位消息。 */
    suspend fun reveal(sessionId: String, messageId: String, currentSessionId: StateFlow<String?>) {
        val needed = withContext(Dispatchers.IO) {
            val message = messageRepository.getMessageById(messageId)?.takeIf { it.sessionId == sessionId }
                ?: return@withContext null
            messageRepository.countMessagesFromTimestamp(sessionId, message.timestamp) + messageLimitMargin
        } ?: return
        if (currentSessionId.value != sessionId) return
        raiseLimitTo(sessionId, needed)
        _pendingScrollMessage.value = sessionId to messageId
    }

    /**
     * 从右侧导航条跳到某条用户消息：先把分页上限抬到足以包含它，再登记待定位消息。
     * 与搜索跳转同一条路径，因此目标消息在尚未加载的历史里也能一次到位。
     */
    suspend fun revealAnchor(sessionId: String, messageId: String, timestamp: Long) {
        val needed = withContext(Dispatchers.IO) {
            messageRepository.countMessagesFromTimestamp(sessionId, timestamp)
        } + messageLimitMargin
        raiseLimitTo(sessionId, needed)
        _pendingScrollMessage.value = sessionId to messageId
    }

    private fun raiseLimitTo(sessionId: String, needed: Int) {
        val current = _messageLimit.value[sessionId] ?: defaultLimit
        if (needed > current) {
            setMessageLimit(sessionId, needed.coerceAtMost(maxMessageLimit))
        }
    }

    /** 转义 LIKE 通配符，配合 SQL 里的 ESCAPE '!'（转义字符本身需最先处理）。 */
    private fun escapeLike(raw: String): String =
        raw.replace("!", "!!").replace("%", "!%").replace("_", "!_")

    /** 以命中词为中心截取片段：折叠换行空白，两端按需加省略号；未命中时退回开头一段。 */
    private fun buildSnippet(content: String, keyword: String): String {
        val flat = content.replace(Regex("\\s+"), " ").trim()
        val index = flat.indexOf(keyword, ignoreCase = true)
        if (index < 0) return flat.take(snippetContext * 2)
        val start = (index - snippetContext).coerceAtLeast(0)
        val end = (index + keyword.length + snippetContext).coerceAtMost(flat.length)
        return buildString {
            if (start > 0) append('…')
            append(flat, start, end)
            if (end < flat.length) append('…')
        }
    }

    suspend fun updateMessageContent(messageId: String, newContent: String) {
        try {
            messagePersistenceUseCase.updateContent(messageId, newContent)
        } catch (e: Exception) {
            FileLogger.e(TAG, "更新消息失败", e)
        }
    }

    /** 删除消息；删的是用户消息时连同其后的整轮一起删除。 */
    suspend fun deleteMessage(messageId: String) {
        try {
            val msg = messageRepository.getMessageById(messageId)
            if (msg != null && msg.role == MessageRole.USER) {
                messageRepository.deleteMessagesAfterTimestamp(msg.sessionId, msg.timestamp)
            }
            messageRepository.deleteMessageById(messageId)
        } catch (e: Exception) {
            FileLogger.e(TAG, "删除消息失败", e)
        }
    }

    // Checkpoint Rewind 选中的目标消息 id
    private val _targetRewindMessageId = MutableStateFlow<String?>(null)
    val targetRewindMessageId: StateFlow<String?> = _targetRewindMessageId.asStateFlow()

    /**
     * 最近一次「回滚代码」因文件已被其他会话/用户改过而跳过的文件清单（逻辑路径）。
     *
     * 用一次性状态而不是事件流：UI 消费后调用 [clearRewindConflicts] 置空，避免重组时重复提示。
     */
    private val _rewindConflicts = MutableStateFlow<List<String>>(emptyList())
    val rewindConflicts: StateFlow<List<String>> = _rewindConflicts.asStateFlow()

    /** UI 已展示过冲突提示，清空以免重复弹。 */
    fun clearRewindConflicts() {
        _rewindConflicts.value = emptyList()
    }

    /**
     * 最近一次回滚整体失败的原因（一次性状态，UI 展示后 [clearRewindFailure] 置空）。
     * 回滚失败只提示、不闪退：异常绝不冒泡到 viewModelScope。
     */
    private val _rewindFailure = MutableStateFlow<String?>(null)
    val rewindFailure: StateFlow<String?> = _rewindFailure.asStateFlow()

    fun clearRewindFailure() {
        _rewindFailure.value = null
    }

    fun openRewindMenu(messageId: String) {
        _targetRewindMessageId.value = messageId
    }

    fun dismissRewindMenu() {
        _targetRewindMessageId.value = null
    }

    /** 按选项回滚代码与/或会话；[isExternalActive] 在回滚提交后再判断是否回填输入框。 */
    suspend fun executeRewindOption(
        sessionId: String,
        messageId: String,
        option: RewindOption,
        currentSessionId: StateFlow<String?>,
        isExternalActive: () -> Boolean,
        onFillPrompt: (String, List<AgentAttachment>) -> Unit
    ) {
        try {
        dismissRewindMenu()
        agentRunManager.withSessionRewind(sessionId) {
            val target = messageRepository.getMessageById(messageId) ?: return@withSessionRewind
            if (target.sessionId != sessionId || target.isCompactionMarker || target.isContextSummary) return@withSessionRewind
            checkpointManager.setActiveCheckpointId(sessionId, null)

            if (option != RewindOption.RESTORE_CONVERSATION) {
                val checkpoint = checkpointRepository.getCheckpointBySessionAndMessage(sessionId, messageId)
                if (checkpoint != null) {
                    val result = checkpointManager.restoreCodeToCheckpoint(sessionId, checkpoint.id)
                    _rewindConflicts.value = result.skipped
                }
            }
            if (option != RewindOption.RESTORE_CODE) {
                messagePersistenceUseCase.rewindConversation(sessionId, target.timestamp)
                agentRunManager.estimateRewoundContext(sessionId)
                if (currentSessionId.value == sessionId && !isExternalActive()) {
                    onFillPrompt(target.content, target.attachments)
                }
            }
        }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 回滚任何一步失败（读库、写文件、后端已切换、OOM 等 Error）都只提示不闪退；
            // 调用方 viewModelScope 无异常处理器，Error 逃逸即闪退，故这里兜底 Throwable
            // （CancellationException 已在上面单独重抛）。
            // 已恢复的文件/已删的消息不回滚，原因展示给用户判断是否重试。
            FileLogger.e(TAG, "回滚失败: session=$sessionId message=$messageId option=$option", e)
            _rewindFailure.value = e.message?.take(200)?.ifBlank { null }
                ?: e.javaClass.simpleName
        }
    }

    companion object {
        const val DEFAULT_MESSAGE_LIMIT = 100
        const val MAX_TRACKED_SESSIONS = 16
        private const val TAG = "AIAgentViewModel"

        /** 空 legacy 列表的占位路径，避免 Room 生成空 IN 列表。 */
        const val LEGACY_NONE_PATH = "\u0000"
    }
}

/**
 * 读库失败时要展示的帧：有上一帧就原样保留消息（只把 hasMore 置真、limit 对齐
 * 本次查询，让补载/重试能重新查询）；首读失败返回空帧但 hasMore 为真可重试，
 * 不再 hasMore=false 把整段历史装成不存在且无法补载。
 */
internal fun retainedStateOnReadFailure(
    lastGood: ChatMessagesState?,
    sessionId: String,
    limit: Int
): ChatMessagesState =
    lastGood?.takeIf { it.sessionId == sessionId }
        ?.copy(loaded = true, hasMore = true, isLoadingMore = false, limit = limit)
        ?: ChatMessagesState(sessionId = sessionId, messages = emptyList(), loaded = true, hasMore = true, limit = limit)
