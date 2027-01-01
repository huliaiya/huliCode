package com.hulicode.feature.imbridge.runtime

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.AppCoroutineExceptionHandler
import com.hulicode.core.util.FileLogger
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.model.AgentMessageRecord
import com.hulicode.feature.agent.domain.model.ChatSession
import com.hulicode.feature.agent.domain.model.GoalStatus
import com.hulicode.feature.agent.domain.model.MessageRole
import com.hulicode.feature.agent.domain.model.ReasoningEffort
import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.agent.domain.repository.ChatSessionRepository
import com.hulicode.feature.agent.domain.repository.MessageRepository
import com.hulicode.feature.agent.domain.session.AgentChatRequest
import com.hulicode.feature.agent.domain.session.AgentChatRequestBus
import com.hulicode.feature.agent.domain.session.AgentRunSnapshot
import com.hulicode.feature.agent.domain.session.AgentRunStateStore
import com.hulicode.feature.agent.domain.session.SessionUseCase
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.ToolPermissionManager
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.hulicode.feature.agent.domain.tool.mode.PlanApprovalRequest
import com.hulicode.feature.agent.domain.tool.mode.requiresInAppConfirmation
import com.hulicode.feature.agent.domain.tool.question.AnswerCommandParser
import com.hulicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.hulicode.feature.agent.domain.tool.question.PendingUserQuestion
import com.hulicode.feature.agent.domain.tool.question.UserQuestionAnswer
import com.hulicode.feature.groupchat.data.GroupChatRepository
import com.hulicode.feature.groupchat.domain.GroupChat
import com.hulicode.feature.groupchat.domain.GroupChatCoordinator
import com.hulicode.feature.groupchat.domain.GroupChatFile
import com.hulicode.feature.groupchat.domain.GroupChatMessage
import dagger.Lazy
import com.hulicode.feature.groupchat.domain.GroupMessageRole
import com.hulicode.feature.imbridge.data.QqBindClient
import com.hulicode.feature.imbridge.data.QqBotChannel
import com.hulicode.feature.imbridge.data.WeixinChannel
import com.hulicode.feature.imbridge.data.WecomChannel
import com.hulicode.feature.imbridge.data.TelegramChannel
import com.hulicode.feature.imbridge.data.DiscordChannel
import com.hulicode.feature.imbridge.data.SlackChannel
import com.hulicode.feature.imbridge.data.DingTalkChannel
import com.hulicode.feature.imbridge.data.WecomBotChannel
import com.hulicode.feature.imbridge.data.MatrixChannel
import com.hulicode.feature.imbridge.data.FeishuChannel
import com.hulicode.feature.imbridge.data.WhatsAppCloudChannel
import com.hulicode.feature.imbridge.domain.WhatsAppCloudConfig
import org.json.JSONObject
import com.hulicode.feature.imbridge.domain.WecomCredential
import com.hulicode.feature.imbridge.data.ImBridgeStore
import com.hulicode.feature.imbridge.data.attachmentKindFor
import com.hulicode.feature.imbridge.data.buildAttachmentPrompt
import com.hulicode.feature.imbridge.data.buildImBridgeClient
import com.hulicode.feature.imbridge.data.imBoundaryLog
import com.hulicode.feature.imbridge.data.cutAtBoundary
import com.hulicode.feature.imbridge.data.await
import com.hulicode.feature.imbridge.data.createFeishuAppWithQrcode
import com.hulicode.feature.imbridge.data.createWecomBotWithQrcode
import com.hulicode.feature.imbridge.data.loginWeixinWithQrcode
import com.hulicode.feature.imbridge.data.safeAttachmentName
import com.hulicode.feature.imbridge.data.splitForIm
import com.hulicode.feature.imbridge.data.toPlainText
import com.hulicode.feature.imbridge.data.uniqueAttachmentName
import com.hulicode.feature.imbridge.domain.AccountRuntime
import com.hulicode.feature.imbridge.domain.AccountStatus
import com.hulicode.feature.imbridge.domain.AccountView
import com.hulicode.feature.imbridge.domain.AllowList
import com.hulicode.feature.imbridge.domain.AttachmentKind
import com.hulicode.feature.imbridge.domain.BRIDGE_AUTO_ALLOW_CAP
import com.hulicode.feature.imbridge.domain.BridgeConfig
import com.hulicode.feature.imbridge.domain.BridgeSenderPolicy
import com.hulicode.feature.imbridge.domain.ChannelAccount
import com.hulicode.feature.imbridge.domain.ChannelKind
import com.hulicode.feature.imbridge.domain.ImBridgeSnapshot
import com.hulicode.feature.imbridge.domain.IncomingMessage
import com.hulicode.feature.imbridge.domain.MAX_ACCOUNTS_PER_KIND
import com.hulicode.feature.imbridge.domain.PeerBinding
import com.hulicode.feature.imbridge.domain.PendingQrConfirmation
import com.hulicode.feature.imbridge.domain.QrFlowState
import com.hulicode.feature.imbridge.domain.ReplyMode
import com.hulicode.feature.imbridge.domain.ReplyModeConfig
import com.hulicode.feature.imbridge.domain.SessionChoice
import com.hulicode.feature.imbridge.domain.WeixinCredential
import com.hulicode.feature.imbridge.domain.withQrGrant
import com.hulicode.feature.imbridge.domain.withoutQrGrantsForAccount
import com.hulicode.feature.imbridge.domain.makePeerId
import com.hulicode.feature.imbridge.domain.normalizeIdList
import com.hulicode.feature.imbridge.domain.parsePeerId
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request

/** 原生 QQ / 微信桥接管理器：账号连接、扫码登录、消息路由、命令处理、回复与审批推送。 */
@Singleton
class ImBridgeManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: ImBridgeStore,
    private val workspaceRepository: WorkspaceRepository,
    private val sessionUseCase: SessionUseCase,
    private val chatSessionRepository: ChatSessionRepository,
    private val messageRepository: MessageRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val requestBus: AgentChatRequestBus,
    private val runStateStore: AgentRunStateStore,
    private val toolPermissionManager: ToolPermissionManager,
    private val askUserQuestionManager: AskUserQuestionManager,
    private val planApprovalManager: PlanApprovalManager,
    private val fileAccessProvider: FileAccessProvider,
    private val groupChatRepository: GroupChatRepository,
    private val groupChatCoordinator: Lazy<GroupChatCoordinator>
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler("桥接后台任务")
    )
    private val httpClient: OkHttpClient = buildImBridgeClient()
    private val qqBindClient = QqBindClient(httpClient)

    @Volatile private var config: BridgeConfig = BridgeConfig()
    private val runtimes = ConcurrentHashMap<String, AccountRuntime>()
    private val qqChannels = ConcurrentHashMap<String, QqBotChannel>()
    private val weixinChannels = ConcurrentHashMap<String, WeixinChannel>()
    private val wecomChannels = ConcurrentHashMap<String, WecomChannel>()
    private val telegramChannels = ConcurrentHashMap<String, TelegramChannel>()
    private val discordChannels = ConcurrentHashMap<String, DiscordChannel>()
    private val slackChannels = ConcurrentHashMap<String, SlackChannel>()
    private val dingTalkChannels = ConcurrentHashMap<String, DingTalkChannel>()
    private val wecomBotChannels = ConcurrentHashMap<String, WecomBotChannel>()
    private val matrixChannels = ConcurrentHashMap<String, MatrixChannel>()
    private val feishuChannels = ConcurrentHashMap<String, FeishuChannel>()
    private val whatsappChannels = ConcurrentHashMap<String, WhatsAppCloudChannel>()
    private val weixinLogins = ConcurrentHashMap<String, QrFlowState>()
    private val qqBinds = ConcurrentHashMap<String, QrFlowState>()
    private val botQrLogins = ConcurrentHashMap<String, QrFlowState>()
    private val loginJobs = ConcurrentHashMap<String, Job>()

    /**
     * 扫码拿到、等待机主确认的凭据（仅内存，不落盘、不进日志）。
     * 机主在确认弹窗点确认前不保存/不覆盖/不加白名单/不启用；
     * 取消、过期、退出登录、删除、禁用或重新扫码都会丢弃。
     */
    private val pendingQrCredentials = ConcurrentHashMap<String, PendingQrCredential>()

    private data class PendingQrCredential(
        val accountId: String,
        val kind: ChannelKind,
        val botId: String,
        val secret: String,
        val ownerId: String,
        val weixinCredential: WeixinCredential?,
        /** 确认弹窗已向机主明示「将覆盖已有凭据」。 */
        val overwriteShown: Boolean,
        val receivedAtMs: Long
    )
    /** 每账号入站处理并发计数：平台洪泛/重复回调时有界丢弃，不无界堆协程吃内存。 */
    private val inboundInFlight = ConcurrentHashMap<String, AtomicInteger>()
    private val replyLocks = ConcurrentHashMap<String, Mutex>()
    private val groupRunJobs = ConcurrentHashMap<String, Job>()
    private val replyCountByMsg = ConcurrentHashMap<String, Int>()
    private val notified = ConcurrentHashMap.newKeySet<String>()

    /** /list 最近一次展示给该 peer 的目标快照：/use、/bind 按快照序号解析，
     *  避免两次调用之间新建会话导致序号漂移、绑到错误会话。 */
    private val lastListSnapshot = ConcurrentHashMap<String, List<SessionChoice>>()
    private val initMutex = Mutex()

    /** 账号启停串行化：连接/保存凭证重建通道并发触发时避免双通道并存。 */
    private val accountActionMutex = ConcurrentHashMap<String, Mutex>()
    @Volatile private var initialized = false
    @Volatile private var pendingTool: PendingToolPermission? = null
    @Volatile private var pendingQuestion: PendingUserQuestion? = null
    @Volatile private var pendingPlan: PlanApprovalRequest? = null

    private val _snapshot = MutableStateFlow(ImBridgeSnapshot())
    val snapshot: StateFlow<ImBridgeSnapshot> = _snapshot.asStateFlow()

    fun startOnAppStart() {
        scope.launch { initialize() }
    }

    suspend fun initialize() {
        try {
            val first = initMutex.withLock {
                if (initialized) false else {
                    initialized = true
                    true
                }
            }
            if (!first) {
                reload()
                return
            }
            config = store.loadConfig()
            config.accounts.forEach { refreshRuntimeFlags(it.id) }
            publish()
            startObservers()
            startEnabledAccounts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 初始化失败只降级桥接本身，不打死整进程；账号启动已逐个隔离。
            FileLogger.e(TAG, "桥接初始化失败，已降级", e)
        }
    }

    suspend fun reload() {
        try {
            config = store.loadConfig()
            config.accounts.forEach { refreshRuntimeFlags(it.id) }
            publish()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "桥接配置重载失败，保留现有状态", e)
        }
    }

    /** 观察者单项隔离：一次处理抛错只记录并继续收集，不让审批转发永久死亡。 */
    private suspend fun guardedObserver(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "桥接观察者处理失败: $label", e)
        }
    }

    private fun startObservers() {
        scope.launch {
            toolPermissionManager.pendingRequest.collect {
                guardedObserver("工具审批") { handleToolPending(it) }
            }
        }
        scope.launch {
            askUserQuestionManager.pendingQuestion.collect {
                guardedObserver("提问") { handleQuestionPending(it) }
            }
        }
        scope.launch {
            planApprovalManager.pendingApproval.collect {
                guardedObserver("计划审批") { handlePlanPending(it) }
            }
        }
    }

    private suspend fun startEnabledAccounts() {
        config.accounts.filter { it.enabled }.forEach { account ->
            startAccount(account)
        }
    }

    private suspend fun refreshRuntimeFlags(accountId: String) {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return
        val hasSecret = account.kind == ChannelKind.QQ && store.loadQqSecret(accountId).isNotBlank()
        val hasCredential = when (account.kind) {
            ChannelKind.WEIXIN -> store.loadWeixinCredential(accountId) != null
            ChannelKind.WECOM -> store.loadWecomCredential(accountId) != null
            ChannelKind.TELEGRAM -> store.loadTelegramToken(accountId).isNotBlank()
            ChannelKind.DISCORD -> store.loadDiscordToken(accountId).isNotBlank()
            ChannelKind.SLACK -> store.loadSlackTokens(accountId).let { it.first.isNotBlank() && it.second.isNotBlank() }
            ChannelKind.DINGTALK -> store.loadDingTalk(accountId).let { it.first.isNotBlank() && it.second.isNotBlank() }
            ChannelKind.WECOMBOT -> store.loadWecomBot(accountId).let { it.first.isNotBlank() && it.second.isNotBlank() }
            ChannelKind.MATRIX -> store.loadMatrix(accountId).isNotBlank()
            ChannelKind.FEISHU -> store.loadFeishu(accountId).let { it.first.isNotBlank() && it.second.isNotBlank() }
            ChannelKind.WHATSAPP -> store.loadWhatsApp(accountId) != null
            else -> false
        }
        updateRuntime(accountId) { it.copy(hasSecret = hasSecret, hasCredential = hasCredential) }
    }

    private fun runtimeOf(accountId: String): AccountRuntime =
        runtimes[accountId] ?: AccountRuntime()

    private fun updateRuntime(accountId: String, transform: (AccountRuntime) -> AccountRuntime) {
        runtimes.compute(accountId) { _, old -> transform(old ?: AccountRuntime()) }
        publish()
    }

    private fun updateFlow(store: ConcurrentHashMap<String, QrFlowState>, accountId: String, state: QrFlowState) {
        if (state.active || state.phase.isNotEmpty() || state.message.isNotEmpty() || state.qrcode.isNotEmpty()) {
            store[accountId] = state
        } else {
            store.remove(accountId)
        }
        publish()
    }

    private fun overallStatus(): String {
        val active = config.accounts.mapNotNull { account ->
            runtimes[account.id]?.takeIf { it.running }
        }
        if (active.isEmpty()) return "idle"
        if (active.all { it.status == AccountStatus.CONNECTED }) return "connected"
        if (active.any { it.status == AccountStatus.CONNECTED }) return "partial"
        return active.firstOrNull { it.status == AccountStatus.ERROR }?.let { "error" }
            ?: active.firstOrNull()?.status?.name?.lowercase() ?: "idle"
    }

    private fun publish() {
        val views = config.accounts.map { account ->
            AccountView(
                account = account,
                runtime = runtimeOf(account.id),
                weixinLogin = weixinLogins[account.id] ?: QrFlowState(),
                qqBind = qqBinds[account.id] ?: QrFlowState(),
                botQr = botQrLogins[account.id] ?: QrFlowState()
            )
        }
        val errors = views.mapNotNull { view -> view.runtime.error.takeIf { it.isNotBlank() } }.distinct()
        val pending = listOf(pendingTool, pendingQuestion, pendingPlan).count { it != null }
        val next = ImBridgeSnapshot(
            status = overallStatus(),
            error = errors.joinToString("；"),
            accounts = views,
            allowList = config.allowList,
            replyMode = config.replyMode,
            typingHint = config.typingHint,
            pendingApprovals = pending,
            pendingQrConfirmation = pendingQrView()
        )
        // 内容未变不重发：通道状态回调再频繁也不能靠新对象高频触发全 UI 重组。
        if (_snapshot.value != next) _snapshot.value = next
    }

    /** 脱敏 ID：只露首尾各 3 位，确认弹窗与快照都不出现完整 open_id/AppID。 */
    private fun maskId(id: String): String {
        val clean = id.trim()
        if (clean.isEmpty()) return ""
        if (clean.length <= 6) return "***"
        return clean.take(3) + "***" + clean.takeLast(3)
    }

    private fun qrFlowStore(kind: ChannelKind): ConcurrentHashMap<String, QrFlowState> =
        when (kind) {
            ChannelKind.QQ -> qqBinds
            ChannelKind.WECOMBOT, ChannelKind.FEISHU -> botQrLogins
            else -> weixinLogins
        }

    /** 最早一份未过期的待确认扫码凭据的脱敏摘要；过期凭据顺手丢弃。 */
    private fun pendingQrView(): PendingQrConfirmation? {
        val now = System.currentTimeMillis()
        pendingQrCredentials.entries.removeIf { now - it.value.receivedAtMs > PENDING_QR_TTL_MS }
        val pending = pendingQrCredentials.values.minByOrNull { it.receivedAtMs } ?: return null
        val account = config.accounts.firstOrNull { it.id == pending.accountId } ?: return null
        return PendingQrConfirmation(
            accountId = pending.accountId,
            kind = pending.kind,
            accountLabel = account.label,
            botIdMasked = maskId(pending.botId),
            ownerIdMasked = maskId(pending.ownerId),
            willOverwrite = pending.overwriteShown,
            willAllowList = pending.ownerId.isNotBlank() &&
                (pending.kind == ChannelKind.QQ || pending.kind == ChannelKind.FEISHU)
        )
    }

    /** 该账号当前是否已有同平台凭据（确认将覆盖）。 */
    private suspend fun hasExistingCredential(account: ChannelAccount): Boolean =
        when (account.kind) {
            ChannelKind.QQ ->
                account.externalId.isNotBlank() || store.loadQqSecret(account.id).isNotBlank()
            ChannelKind.WEIXIN ->
                account.externalId.isNotBlank() || store.loadWeixinCredential(account.id) != null
            ChannelKind.WECOMBOT ->
                store.loadWecomBot(account.id).let { it.first.isNotBlank() || it.second.isNotBlank() }
            ChannelKind.FEISHU ->
                store.loadFeishu(account.id).let { it.first.isNotBlank() || it.second.isNotBlank() }
            else -> false
        }

    /**
     * 扫码拿到凭据后只暂存内存并等机主确认，绝不直接保存/覆盖/加白/
     * 启用/启动。谁扫的码不重要，机主在弹窗里核对平台、机器人 ID 与
     * 创建者（均脱敏）后点确认才生效；取消则丢弃，旧配置不动。
     */
    private suspend fun stagePendingQrCredential(
        account: ChannelAccount,
        botId: String,
        secret: String,
        ownerId: String,
        weixinCredential: WeixinCredential? = null
    ) {
        // 扫码期间账号被删除/禁用后凭据才回来：直接丢弃，不挂确认弹窗。
        val current = config.accounts.firstOrNull { it.id == account.id }
        if (current == null || current.kind != account.kind) return
        pendingQrCredentials[account.id] = PendingQrCredential(
            accountId = account.id,
            kind = account.kind,
            botId = botId,
            secret = secret,
            ownerId = ownerId,
            weixinCredential = weixinCredential,
            overwriteShown = hasExistingCredential(account),
            receivedAtMs = System.currentTimeMillis()
        )
        updateFlow(
            qrFlowStore(account.kind), account.id,
            QrFlowState(active = false, phase = "awaiting_confirmation", message = "扫码成功，等待机主确认后才保存并启用")
        )
        publish()
    }

    /** 机主确认扫码凭据：此刻才保存/覆盖、加白名单（记来源）、启用并连接。 */
    suspend fun confirmQrLogin(accountId: String): Pair<Boolean, String> {
        val pending = pendingQrCredentials[accountId]
            ?: return false to "没有待确认的扫码凭据，可能已过期或已取消，请重新扫码"
        if (System.currentTimeMillis() - pending.receivedAtMs > PENDING_QR_TTL_MS) {
            pendingQrCredentials.remove(accountId)
            publish()
            restartOldAccountIfEnabled(accountId)
            return false to "扫码确认已过期，新凭据已丢弃，请重新扫码"
        }
        val account = config.accounts.firstOrNull { it.id == accountId }
        if (account == null || account.kind != pending.kind) {
            pendingQrCredentials.remove(accountId)
            publish()
            return false to "账号已变更，新凭据已丢弃，请重新扫码"
        }
        // 暂存期间机主手填了凭据：覆盖提示没向机主明示过，先刷新弹窗再确认一次。
        if (!pending.overwriteShown && hasExistingCredential(account)) {
            pendingQrCredentials[accountId] = pending.copy(overwriteShown = true)
            publish()
            return false to "该账号已有凭据，确认将覆盖现有凭据，请核对后再次确认"
        }
        pendingQrCredentials.remove(accountId)
        when (pending.kind) {
            ChannelKind.QQ -> store.saveQqSecret(accountId, pending.secret)
            ChannelKind.WEIXIN -> pending.weixinCredential?.let {
                store.saveWeixinCredential(accountId, it)
            }
            ChannelKind.WECOMBOT -> store.saveWecomBot(accountId, pending.botId, pending.secret)
            ChannelKind.FEISHU -> store.saveFeishu(accountId, pending.botId, pending.secret)
            else -> Unit
        }
        config = store.updateConfig { current ->
            // 先清掉本账号上一次扫码的白名单来源（换创建者时旧创建者
            // 不再留白名单，手动/共用条目保留），再记本次来源。
            var allowList = current.allowList.withoutQrGrantsForAccount(accountId)
            if (pending.ownerId.isNotBlank() &&
                (pending.kind == ChannelKind.QQ || pending.kind == ChannelKind.FEISHU)
            ) {
                allowList = allowList.withQrGrant(accountId, pending.kind, pending.ownerId)
            }
            current.copy(
                accounts = current.accounts.map {
                    if (it.id == accountId) {
                        it.copy(
                            enabled = true,
                            externalId = pending.botId,
                            ownerId = pending.ownerId.ifBlank { it.ownerId }
                        )
                    } else {
                        it
                    }
                },
                allowList = allowList
            )
        }
        refreshRuntimeFlags(accountId)
        updateFlow(
            qrFlowStore(pending.kind), accountId,
            QrFlowState(active = false, phase = "confirmed", message = "已确认，正在连接")
        )
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId }
        if (fresh != null) startAccount(fresh)
        return true to "扫码凭据已确认，正在连接"
    }

    /** 机主取消扫码确认：丢弃新凭据，旧凭据/白名单/启用状态一律不动。 */
    suspend fun rejectQrLogin(accountId: String): Pair<Boolean, String> {
        val pending = pendingQrCredentials.remove(accountId)
            ?: return false to "没有待确认的扫码凭据"
        updateFlow(
            qrFlowStore(pending.kind), accountId,
            QrFlowState(active = false, phase = "rejected", message = "已取消，新凭据已丢弃，旧配置未改动")
        )
        publish()
        restartOldAccountIfEnabled(accountId)
        return true to "已取消扫码授权，新凭据已丢弃"
    }

    /**
     * 扫码开始时旧通道被停掉等新凭据；机主取消/确认过期后，若旧账号
     * 本来启用着，把旧凭据的连接恢复起来，取消不等于断开旧机器人。
     */
    private suspend fun restartOldAccountIfEnabled(accountId: String) {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return
        if (account.enabled) startAccount(account)
    }

    // ── 账号管理 ──────────────────────────────────────────────────────────

    suspend fun addAccount(kind: ChannelKind): Pair<Boolean, String> {
        val current = store.loadConfig()
        val count = current.accounts.count { it.kind == kind }
        if (count >= MAX_ACCOUNTS_PER_KIND) {
            val kindName = when (kind) {
                ChannelKind.QQ -> " QQ 机器人"
                ChannelKind.WEIXIN -> "微信账号"
                ChannelKind.WECOM -> "企业微信账号"
                ChannelKind.TELEGRAM -> "Telegram 账号"
                ChannelKind.DISCORD -> "Discord 账号"
                ChannelKind.SLACK -> "Slack 账号"
                ChannelKind.DINGTALK -> "钉钉账号"
                ChannelKind.WECOMBOT -> "企业微信机器人账号"
                ChannelKind.MATRIX -> "Matrix 账号"
                ChannelKind.FEISHU -> "飞书账号"
                ChannelKind.WHATSAPP -> "WhatsApp 账号"
            }
            return false to "最多 $MAX_ACCOUNTS_PER_KIND 个$kindName"
        }
        val prefix = when (kind) {
            ChannelKind.QQ -> "qq"
            ChannelKind.WEIXIN -> "wx"
            ChannelKind.WECOM -> "wecom"
            ChannelKind.TELEGRAM -> "tg"
            ChannelKind.DISCORD -> "dc"
            ChannelKind.SLACK -> "slack"
            ChannelKind.DINGTALK -> "dingtalk"
            ChannelKind.WECOMBOT -> "wecombots"
            ChannelKind.MATRIX -> "matrix"
            ChannelKind.FEISHU -> "feishu"
            ChannelKind.WHATSAPP -> "wa"
        }
        val id = "$prefix-${UUID.randomUUID().toString().take(8)}"
        val label = "${when (kind) {
            ChannelKind.QQ -> "QQ 机器人"
            ChannelKind.WEIXIN -> "微信"
            ChannelKind.WECOM -> "企业微信"
            ChannelKind.TELEGRAM -> "Telegram"
            ChannelKind.DISCORD -> "Discord"
            ChannelKind.SLACK -> "Slack"
            ChannelKind.DINGTALK -> "钉钉"
            ChannelKind.WECOMBOT -> "企业微信机器人"
            ChannelKind.MATRIX -> "Matrix"
            ChannelKind.FEISHU -> "飞书"
            ChannelKind.WHATSAPP -> "WhatsApp"
        }} ${count + 1}"
        val account = ChannelAccount(id = id, kind = kind, label = label)
        config = store.saveConfig(current.copy(accounts = current.accounts + account))
        refreshRuntimeFlags(id)
        publish()
        return true to "已添加「$label」"
    }

    suspend fun renameAccount(accountId: String, label: String): Pair<Boolean, String> {
        val clean = label.trim().take(40)
        if (clean.isEmpty()) return false to "名称不能为空"
        config = store.updateConfig { current ->
            current.copy(accounts = current.accounts.map {
                if (it.id == accountId) it.copy(label = clean) else it
            })
        }
        publish()
        return true to "已改名"
    }

    suspend fun removeAccount(accountId: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        // 与启停同一把账号锁串行：删除时若有连接正在排队/进行，必须等它停干净，
        // 不能删完账号通道又被拉起来（此前删企微机器人还要重启才流畅）。
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock {
            stopAccount(accountId)
            cancelLogin(accountId)
        }
        store.clearWeixinCredential(accountId)
        store.clearWecomCredential(accountId)
        store.saveTelegramToken(accountId, "")
        store.saveDiscordToken(accountId, "")
        store.saveSlackTokens(accountId, "", "")
        store.saveDingTalk(accountId, "", "")
        store.saveWecomBot(accountId, "", "")
        store.saveQqSecret(accountId, "")
        // Matrix/飞书/WhatsApp 凭据此前漏清：删账号后令牌成孤儿驻留，
        // 同 id 重建账号会直接继承旧凭据。
        store.clearMatrix(accountId)
        store.saveFeishu(accountId, "", "")
        store.clearWhatsApp(accountId)
        store.removeBindingsByAccount(accountId)
        config = store.updateConfig { current ->
            current.copy(
                accounts = current.accounts.filter { it.id != accountId },
                // 删除机器人同时清掉它扫码加入的白名单条目（手动/共用条目保留）。
                allowList = current.allowList.withoutQrGrantsForAccount(accountId)
            )
        }
        runtimes.remove(accountId)
        publish()
        return true to "已删除「${account.label}」"
    }

    suspend fun setAccountEnabled(accountId: String, enabled: Boolean): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (enabled) {
            val started = startAccount(account)
            if (!started.ok) {
                stopAccount(accountId)
                updateRuntime(accountId) { it.copy(status = AccountStatus.IDLE, error = started.message) }
                return false to started.message
            }
            config = store.updateConfig { current ->
                current.copy(accounts = current.accounts.map {
                    if (it.id == accountId) it.copy(enabled = true) else it
                })
            }
            publish()
            return true to started.message
        }
        config = store.updateConfig { current ->
            current.copy(accounts = current.accounts.map {
                if (it.id == accountId) it.copy(enabled = false) else it
            })
        }
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock {
            stopAccount(accountId)
            // 禁用也要停扫码登录：否则扫码完成会把已禁用账号重新启用并连接。
            cancelLogin(accountId)
        }
        updateRuntime(accountId) { it.copy(status = AccountStatus.IDLE, error = "", running = false, connected = false) }
        return true to "已断开"
    }

    suspend fun connectAccount(accountId: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        val started = startAccount(account)
        return started.ok to started.message
    }

    suspend fun disconnectAccount(accountId: String) {
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock {
            stopAccount(accountId)
            cancelLogin(accountId)
        }
        updateRuntime(accountId) { it.copy(status = AccountStatus.STOPPED, connected = false, running = false) }
    }

    suspend fun saveQqCredential(accountId: String, appId: String, appSecret: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.QQ) return false to "仅 QQ 账号使用 AppID/AppSecret 登录"
        val id = appId.trim()
        val secret = appSecret.trim()
        if (id.isNotEmpty()) {
            config = store.updateConfig { current ->
                current.copy(accounts = current.accounts.map {
                    if (it.id == accountId) it.copy(externalId = id) else it
                })
            }
        }
        if (secret.isNotEmpty()) store.saveQqSecret(accountId, secret)
        refreshRuntimeFlags(accountId)
        publish()
        // 通道在构造时捕获 AppID/AppSecret：保存新凭证后必须重建通道，否则旧 secret 继续生效，
        // token 自愈也只会反复换取失败。重建必须取最新 config 里的账号（AppID 可能刚改），
        // 并按账号串行化，避免与并发连接交错出双通道。
        val fresh = config.accounts.firstOrNull { it.id == accountId }
        if (fresh != null && fresh.enabled) {
            accountActionMutex.getOrPut(accountId) { Mutex() }.withLock {
                startQqAccount(fresh)
            }
        }
        return true to "凭证已保存"
    }

    suspend fun logoutAccount(accountId: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock {
            stopAccount(accountId)
            cancelLogin(accountId)
        }
        when (account.kind) {
            ChannelKind.WEIXIN -> store.clearWeixinCredential(accountId)
            ChannelKind.WECOM -> store.clearWecomCredential(accountId)
            ChannelKind.TELEGRAM -> store.saveTelegramToken(accountId, "")
            ChannelKind.DISCORD -> store.saveDiscordToken(accountId, "")
            ChannelKind.SLACK -> store.saveSlackTokens(accountId, "", "")
            ChannelKind.DINGTALK -> store.saveDingTalk(accountId, "", "")
            ChannelKind.WECOMBOT -> store.saveWecomBot(accountId, "", "")
            ChannelKind.MATRIX -> store.saveMatrix(accountId, "", "", "", "")
            ChannelKind.FEISHU -> store.saveFeishu(accountId, "", "")
            ChannelKind.WHATSAPP -> store.clearWhatsApp(accountId)
            ChannelKind.QQ -> store.saveQqSecret(accountId, "")
        }
        config = store.updateConfig { current ->
            current.copy(
                accounts = current.accounts.map {
                    if (it.id == accountId) it.copy(enabled = false, externalId = "", ownerId = "", botName = "") else it
                },
                // 退出登录清掉该机器人扫码加入的白名单条目（手动/共用条目保留），
                // 被撤销的创建者不能永久留白名单。
                allowList = current.allowList.withoutQrGrantsForAccount(accountId)
            )
        }
        refreshRuntimeFlags(accountId)
        updateRuntime(accountId) { it.copy(status = AccountStatus.IDLE, error = "", connected = false, running = false) }
        return true to "已退出「${account.label}」"
    }

    // ── 连接 ──────────────────────────────────────────────────────────────

    private data class StartResult(val ok: Boolean, val message: String)

    private suspend fun startAccount(account: ChannelAccount): StartResult =
        accountActionMutex.getOrPut(account.id) { Mutex() }.withLock {
            startAccountLocked(account)
        }

    private suspend fun startAccountLocked(account: ChannelAccount): StartResult {
        return try {
            startAccountByKind(account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 单账号启动抛 Error/Exception 只降级该账号，其余账号继续启动。
            FileLogger.e(TAG, "启动桥接账号失败: ${account.label}", e)
            runCatching {
                updateRuntime(account.id) {
                    it.copy(
                        status = AccountStatus.ERROR,
                        error = (e.message ?: e.javaClass.simpleName).take(300),
                        connected = false,
                        running = false
                    )
                }
            }.onFailure { FileLogger.w(TAG, "记录桥接账号启动失败状态失败", it) }
            StartResult(false, "启动「${account.label}」失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun startAccountByKind(account: ChannelAccount): StartResult {
        return when (account.kind) {
            ChannelKind.QQ -> startQqAccount(account)
            ChannelKind.WEIXIN -> startWeixinAccount(account)
            ChannelKind.WECOM -> startWecomAccount(account)
            ChannelKind.TELEGRAM -> startTelegramAccount(account)
            ChannelKind.DISCORD -> startDiscordAccount(account)
            ChannelKind.SLACK -> startSlackAccount(account)
            ChannelKind.DINGTALK -> startDingTalkAccount(account)
            ChannelKind.WECOMBOT -> startWecomBotAccount(account)
            ChannelKind.MATRIX -> startMatrixAccount(account)
            ChannelKind.FEISHU -> startFeishuAccount(account)
            ChannelKind.WHATSAPP -> startWhatsAppAccount(account)
        }
    }

    private suspend fun startQqAccount(account: ChannelAccount): StartResult {
        val secret = store.loadQqSecret(account.id)
        if (account.externalId.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写 AppID") }
            return StartResult(false, "「${account.label}」还没有填 AppID")
        }
        if (secret.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写 AppSecret") }
            return StartResult(false, "「${account.label}」还没有填 AppSecret")
        }
        stopAccount(account.id)
        val channel = QqBotChannel(
            appId = account.externalId,
            appSecret = secret,
            client = httpClient,
            onStatus = { state, detail -> onChannelStatus(account.id, state, detail) },
            onMessage = { message -> launchInbound(account.id, message) }
        )
        qqChannels[account.id] = channel
        updateRuntime(account.id) {
            it.copy(status = AccountStatus.CONNECTING, error = "", running = true, connected = false, hasSecret = true)
        }
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    /** 保存企业微信出站凭据（自建应用或群机器人 Webhook）并立即连接。 */
    suspend fun saveWecomCredential(
        accountId: String,
        corpId: String,
        corpSecret: String,
        agentId: String,
        target: String,
        webhookUrl: String
    ): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId }
            ?: return false to "账号不存在"
        if (account.kind != ChannelKind.WECOM) return false to "仅企业微信账号使用此配置"
        val cleanUrl = webhookUrl.trim()
        if (cleanUrl.isNotEmpty() && !cleanUrl.startsWith("https://")) {
            return false to "Webhook 地址需以 https:// 开头"
        }
        val existing = store.loadWecomCredential(accountId)
        val cred = WecomCredential(
            corpId = corpId.trim().ifBlank { existing?.corpId.orEmpty() },
            corpSecret = corpSecret.trim().ifBlank { existing?.corpSecret.orEmpty() },
            agentId = agentId.trim().ifBlank { existing?.agentId.orEmpty() },
            target = target.trim().ifBlank { "@all" },
            webhookUrl = cleanUrl.ifBlank { existing?.webhookUrl.orEmpty() }
        )
        if (!cred.isApp && !cred.isWebhook) return false to "请填写 CorpID/CorpSecret/AgentID 或 Webhook 地址"
        store.saveWecomCredential(accountId, cred)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startWecomAccount(fresh) }
        return true to "企业微信凭据已保存"
    }

    private suspend fun startWecomAccount(account: ChannelAccount): StartResult {
        val credential = store.loadWecomCredential(account.id)
        if (credential == null) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未配置企业微信凭据") }
            return StartResult(false, "「${account.label}」还没有配置企业微信凭据")
        }
        stopAccount(account.id)
        val channel = WecomChannel(credential, httpClient) { state, detail -> onChannelStatus(account.id, state, detail) }
        wecomChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在验证「${account.label}」凭据（仅出站，验证通过后显示已连接）")
    }

    private fun kindDisplayName(kind: ChannelKind): String = when (kind) {
        ChannelKind.QQ -> "QQ"
        ChannelKind.WEIXIN -> "微信"
        ChannelKind.WECOM -> "企业微信"
        ChannelKind.TELEGRAM -> "Telegram"
        ChannelKind.DISCORD -> "Discord"
        ChannelKind.SLACK -> "Slack"
        ChannelKind.DINGTALK -> "钉钉"
        ChannelKind.WECOMBOT -> "企业微信机器人"
        ChannelKind.MATRIX -> "Matrix"
        ChannelKind.FEISHU -> "飞书"
        ChannelKind.WHATSAPP -> "WhatsApp"
    }

    suspend fun saveTelegramToken(accountId: String, token: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId }
            ?: return false to "账号不存在"
        if (account.kind != ChannelKind.TELEGRAM) return false to "仅 Telegram 账号使用 Bot Token"
        val clean = token.trim()
        if (clean.isBlank()) return false to "请填写 Bot Token"
        store.saveTelegramToken(accountId, clean)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startTelegramAccount(fresh) }
        return true to "Bot Token 已保存"
    }

    private suspend fun startTelegramAccount(account: ChannelAccount): StartResult {
        val token = store.loadTelegramToken(account.id)
        if (token.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写 Bot Token") }
            return StartResult(false, "「${account.label}」还没有填写 Bot Token")
        }
        stopAccount(account.id)
        val channel = TelegramChannel(token, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        telegramChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    suspend fun saveDiscordToken(accountId: String, token: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId }
            ?: return false to "账号不存在"
        if (account.kind != ChannelKind.DISCORD) return false to "仅 Discord 账号使用 Bot Token"
        val clean = token.trim()
        if (clean.isBlank()) return false to "请填写 Bot Token"
        store.saveDiscordToken(accountId, clean)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startDiscordAccount(fresh) }
        return true to "Bot Token 已保存"
    }

    private suspend fun startDiscordAccount(account: ChannelAccount): StartResult {
        val token = store.loadDiscordToken(account.id)
        if (token.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写 Bot Token") }
            return StartResult(false, "「${account.label}」还没有填写 Bot Token")
        }
        stopAccount(account.id)
        val channel = DiscordChannel(token, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        discordChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    suspend fun saveSlackTokens(accountId: String, appToken: String, botToken: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.SLACK) return false to "仅 Slack 账号使用 App Token / Bot Token"
        if (appToken.isBlank() || botToken.isBlank()) return false to "请填写 App Token 与 Bot Token"
        store.saveSlackTokens(accountId, appToken, botToken)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startSlackAccount(fresh) }
        return true to "Slack 凭据已保存"
    }

    suspend fun saveDingTalk(accountId: String, clientId: String, clientSecret: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.DINGTALK) return false to "仅钉钉账号使用 ClientID / ClientSecret"
        if (clientId.isBlank() || clientSecret.isBlank()) return false to "请填写 ClientID 与 ClientSecret"
        store.saveDingTalk(accountId, clientId, clientSecret)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startDingTalkAccount(fresh) }
        return true to "钉钉凭据已保存"
    }

    suspend fun saveWecomBot(accountId: String, botId: String, secret: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.WECOMBOT) return false to "仅企业微信机器人账号使用 BotID / Secret"
        if (botId.isBlank() || secret.isBlank()) return false to "请填写 BotID 与 Secret"
        store.saveWecomBot(accountId, botId, secret)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startWecomBotAccount(fresh) }
        return true to "企业微信机器人凭据已保存"
    }

    suspend fun saveMatrix(accountId: String, homeserver: String, user: String, password: String, token: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.MATRIX) return false to "仅 Matrix 账号使用 homeserver / 账号 / 密码"
        if (homeserver.isBlank() || user.isBlank() || (password.isBlank() && token.isBlank())) return false to "请填写 homeserver、用户名与密码或 Token"
        val hs = homeserver.trim().trimEnd('/')
        val uri = runCatching { java.net.URI(if ("://" in hs) hs else "https://$hs") }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val privateHost = host == "localhost" || host.startsWith("127.") || host.startsWith("192.168.") ||
            host.startsWith("10.") || host.endsWith(".local")
        if (uri == null || host.isBlank() || uri.userInfo != null ||
            (uri.scheme != "https" && !(uri.scheme == "http" && privateHost))) {
            return false to "Matrix homeserver 必须使用 https（本机/局域网地址除外）"
        }
        store.saveMatrix(accountId, hs, user, if (token.isNotBlank()) "" else password, token)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startMatrixAccount(fresh) }
        return true to "Matrix 凭据已保存"
    }

    private suspend fun startSlackAccount(account: ChannelAccount): StartResult {
        val (appToken, botToken) = store.loadSlackTokens(account.id)
        if (appToken.isBlank() || botToken.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写 Slack App/Bot Token") }
            return StartResult(false, "「${account.label}」还没有填写 Slack 凭据")
        }
        stopAccount(account.id)
        val channel = SlackChannel(appToken, botToken, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        slackChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    private suspend fun startDingTalkAccount(account: ChannelAccount): StartResult {
        val (clientId, clientSecret) = store.loadDingTalk(account.id)
        if (clientId.isBlank() || clientSecret.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写钉钉 ClientID / ClientSecret") }
            return StartResult(false, "「${account.label}」还没有填写钉钉凭据")
        }
        stopAccount(account.id)
        val channel = DingTalkChannel(clientId, clientSecret, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        dingTalkChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    private suspend fun startWecomBotAccount(account: ChannelAccount): StartResult {
        val (botId, secret) = store.loadWecomBot(account.id)
        if (botId.isBlank() || secret.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写企业微信机器人 BotID / Secret") }
            return StartResult(false, "「${account.label}」还没有填写企业微信机器人凭据")
        }
        stopAccount(account.id)
        val channel = WecomBotChannel(botId, secret, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        wecomBotChannels[account.id] = channel
        updateRuntime(account.id) {
            it.copy(status = AccountStatus.CONNECTING, error = "", running = true, connected = false, hasCredential = true)
        }
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    private suspend fun startMatrixAccount(account: ChannelAccount): StartResult {
        val homeserver = runCatching { JSONObject(store.loadMatrix(account.id)).optString("homeserver") }.getOrDefault("")
        val user = runCatching { JSONObject(store.loadMatrix(account.id)).optString("user") }.getOrDefault("")
        val password = runCatching { JSONObject(store.loadMatrix(account.id)).optString("password") }.getOrDefault("")
        val token = runCatching { JSONObject(store.loadMatrix(account.id)).optString("token") }.getOrDefault("")
        if (homeserver.isBlank() || user.isBlank() || (password.isBlank() && token.isBlank())) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写 Matrix homeserver / 用户名 / 密码或 Token") }
            return StartResult(false, "「${account.label}」还没有填写 Matrix 凭据")
        }
        stopAccount(account.id)
        val channel = MatrixChannel(homeserver, user, password, token, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        matrixChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    suspend fun saveFeishu(accountId: String, appId: String, appSecret: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.FEISHU) return false to "仅飞书账号使用 AppID / AppSecret"
        if (appId.isBlank() || appSecret.isBlank()) return false to "请填写 AppID 与 AppSecret"
        store.saveFeishu(accountId, appId, appSecret)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startFeishuAccount(fresh) }
        return true to "飞书凭据已保存"
    }

    private suspend fun startFeishuAccount(account: ChannelAccount): StartResult {
        val (appId, appSecret) = store.loadFeishu(account.id)
        if (appId.isBlank() || appSecret.isBlank()) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未填写飞书 AppID / AppSecret") }
            return StartResult(false, "「${account.label}」还没有填写飞书凭据")
        }
        stopAccount(account.id)
        val channel = FeishuChannel(appId, appSecret, httpClient, { state, detail -> onChannelStatus(account.id, state, detail) }) { message ->
            launchInbound(account.id, message)
        }
        feishuChannels[account.id] = channel
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    suspend fun saveWhatsApp(
        accountId: String,
        apiVersion: String,
        phoneNumberId: String,
        accessToken: String,
        templateName: String,
        templateLanguage: String
    ): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind != ChannelKind.WHATSAPP) return false to "仅 WhatsApp 账号使用 Cloud API 配置"
        if (phoneNumberId.isBlank() || accessToken.isBlank()) return false to "请填写 Phone Number ID 与 Access Token"
        if (!phoneNumberId.trim().all { it.isDigit() }) return false to "Phone Number ID 必须为数字"
        if (apiVersion.isNotBlank() && !apiVersion.trim().matches(Regex("v[0-9]+(\\.[0-9]+)?"))) return false to "API 版本格式不合法"
        val cfg = WhatsAppCloudConfig(apiVersion.trim(), phoneNumberId.trim(), accessToken.trim(), templateName.trim(), templateLanguage.trim().ifBlank { "en_US" })
        store.saveWhatsApp(accountId, cfg)
        refreshRuntimeFlags(accountId)
        publish()
        val fresh = config.accounts.firstOrNull { it.id == accountId } ?: account
        accountActionMutex.getOrPut(accountId) { Mutex() }.withLock { startWhatsAppAccount(fresh) }
        return true to "WhatsApp Cloud API 凭据已保存（仅出站）"
    }

    private suspend fun startWhatsAppAccount(account: ChannelAccount): StartResult {
        val cfg = store.loadWhatsApp(account.id)
        if (cfg == null) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未配置 WhatsApp Cloud API") }
            return StartResult(false, "「${account.label}」还没有配置 WhatsApp Cloud API")
        }
        stopAccount(account.id)
        val channel = WhatsAppCloudChannel(cfg, httpClient) { state, detail -> onChannelStatus(account.id, state, detail) }
        whatsappChannels[account.id] = channel
        channel.start()
        return StartResult(true, "「${account.label}」已就绪（仅出站）")
    }

    private suspend fun startWeixinAccount(account: ChannelAccount): StartResult {
        val credential = store.loadWeixinCredential(account.id)
        if (credential == null) {
            updateRuntime(account.id) { it.copy(status = AccountStatus.IDLE, error = "尚未扫码登录微信") }
            return StartResult(false, "「${account.label}」还没有扫码登录")
        }
        stopAccount(account.id)
        val channel = WeixinChannel(
            credential = credential,
            client = httpClient,
            onStatus = { state, detail -> onChannelStatus(account.id, state, detail) },
            onMessage = { message -> launchInbound(account.id, message) },
            onCredentialExpired = {
                scope.launch { onWeixinCredentialExpired(account.id) }
            },
            // 附件下载前授权：按当前配置实时判定，未授权发送者的附件不下载。
            isSenderAllowed = { userId ->
                val current = config.accounts.firstOrNull { it.id == account.id } ?: account
                BridgeSenderPolicy.isAllowed(current, config.allowList, userId)
            }
        )
        weixinChannels[account.id] = channel
        updateRuntime(account.id) {
            it.copy(status = AccountStatus.CONNECTING, error = "", running = true, connected = false, hasCredential = true)
        }
        channel.start()
        return StartResult(true, "正在连接「${account.label}」")
    }

    /** 状态回调总隔离：通道线程调用，抛错只记录，不能反杀通道循环或整进程。 */
    private fun onChannelStatus(accountId: String, state: String, detail: String?) {
        runCatching { onChannelStatusInternal(accountId, state, detail) }
            .onFailure { FileLogger.w(TAG, "处理桥接通道状态回调失败: $accountId/$state", it) }
    }

    private fun onChannelStatusInternal(accountId: String, state: String, detail: String?) {
        val channel = qqChannels[accountId] ?: weixinChannels[accountId] ?: wecomChannels[accountId] ?: telegramChannels[accountId] ?: discordChannels[accountId] ?: slackChannels[accountId] ?: dingTalkChannels[accountId] ?: wecomBotChannels[accountId] ?: matrixChannels[accountId] ?: feishuChannels[accountId] ?: whatsappChannels[accountId]
        val qq = qqChannels[accountId]
        val status = when (state) {
            "connected" -> AccountStatus.CONNECTED
            "connecting" -> AccountStatus.CONNECTING
            "error" -> AccountStatus.ERROR
            "disconnected" -> AccountStatus.DISCONNECTED
            "stopped" -> AccountStatus.STOPPED
            else -> AccountStatus.IDLE
        }
        val error = if (status == AccountStatus.ERROR || state == "disconnected" || state == "idle") detail.orEmpty() else ""
        val connected = state == "connected"
        val running = channel != null && state != "stopped" && state != "idle"
        val old = runtimeOf(accountId)
        // 相同状态不重复落 runtime/publish：重连抖动时状态回调不能高频刷 UI。
        val unchanged = old.status == status && old.error == error &&
            old.connected == connected && old.running == running &&
            (qq == null || (old.botId == qq.selfId && old.botName == qq.botName)) &&
            !(connected && old.connectedAt == 0L)
        if (!unchanged) {
            updateRuntime(accountId) { current ->
                current.copy(
                    status = status,
                    error = error,
                    connected = connected,
                    running = running,
                    connectedAt = if (connected && current.connectedAt == 0L) System.currentTimeMillis() else current.connectedAt,
                    botId = if (qq != null) qq.selfId else current.botId,
                    botName = if (qq != null) qq.botName else current.botName
                )
            }
        }
        if (state == "connected" && qq != null && qq.botName.isNotBlank()) {
            val name = qq.botName
            scope.launch {
                try {
                    config = store.updateConfig { current ->
                        current.copy(accounts = current.accounts.map {
                            if (it.id == accountId) it.copy(botName = name) else it
                        })
                    }
                    publish()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    FileLogger.w(TAG, "保存 QQ 机器人名称失败", e)
                }
            }
        }
    }

    private suspend fun onWeixinCredentialExpired(accountId: String) {
        try {
            onWeixinCredentialExpiredInternal(accountId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "处理微信登录失效失败: $accountId", e)
        }
    }

    private suspend fun onWeixinCredentialExpiredInternal(accountId: String) {
        store.clearWeixinCredential(accountId)
        pendingQrCredentials.remove(accountId)
        config = store.updateConfig { current ->
            current.copy(
                accounts = current.accounts.map {
                    if (it.id == accountId) it.copy(enabled = false, externalId = "", ownerId = "") else it
                },
                allowList = current.allowList.withoutQrGrantsForAccount(accountId)
            )
        }
        stopAccount(accountId)
        refreshRuntimeFlags(accountId)
        updateRuntime(accountId) { it.copy(status = AccountStatus.IDLE, error = "登录已失效，请重新扫码", connected = false, running = false) }
    }

    private fun stopAccount(accountId: String) {
        // 逐通道隔离：一个通道 stop 抛错不能阻止其余通道停止。
        val stops: List<Pair<String, () -> Unit>> = listOfNotNull(
            qqChannels.remove(accountId)?.let { "QQ" to { it.stop() } },
            weixinChannels.remove(accountId)?.let { "微信" to { it.stop() } },
            wecomChannels.remove(accountId)?.let { "企业微信" to { it.stop() } },
            telegramChannels.remove(accountId)?.let { "Telegram" to { it.stop() } },
            discordChannels.remove(accountId)?.let { "Discord" to { it.stop() } },
            slackChannels.remove(accountId)?.let { "Slack" to { it.stop() } },
            dingTalkChannels.remove(accountId)?.let { "钉钉" to { it.stop() } },
            wecomBotChannels.remove(accountId)?.let { "企业微信机器人" to { it.stop() } },
            matrixChannels.remove(accountId)?.let { "Matrix" to { it.stop() } },
            feishuChannels.remove(accountId)?.let { "飞书" to { it.stop() } },
            whatsappChannels.remove(accountId)?.let { "WhatsApp" to { it.stop() } }
        )
        stops.forEach { (label, stop) ->
            runCatching(stop)
                .onFailure { FileLogger.w(TAG, "停止桥接通道失败: $label/$accountId", it) }
        }
    }

    // ── 扫码登录 ──────────────────────────────────────────────────────────

    suspend fun startLogin(accountId: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (account.kind == ChannelKind.WECOM || account.kind == ChannelKind.WHATSAPP) {
            return false to "该通道仅支持出站推送（入站需公网回调，本端不支持）；入站消息需配置公网回调地址，本端不支持"
        }
        if (account.kind != ChannelKind.QQ && account.kind != ChannelKind.WEIXIN &&
            account.kind != ChannelKind.WECOMBOT && account.kind != ChannelKind.FEISHU
        ) {
            return false to "该通道不支持扫码，请填写凭据"
        }
        val flowStore = when (account.kind) {
            ChannelKind.QQ -> qqBinds
            ChannelKind.WECOMBOT, ChannelKind.FEISHU -> botQrLogins
            else -> weixinLogins
        }
        val existing = flowStore[accountId]
        if (existing?.active == true) return true to "二维码已就绪，请扫码"
        // 重新扫码作废上一份未确认凭据，避免旧凭据还挂在确认弹窗里。
        pendingQrCredentials.remove(accountId)
        loginJobs.remove(accountId)?.cancel()
        stopAccount(accountId)
        updateFlow(flowStore, accountId, QrFlowState(active = true, phase = "starting", message = "正在申请二维码"))
        val job = scope.launch {
            try {
                if (account.kind == ChannelKind.QQ) {
                    val task = qqBindClient.createBindTask()
                    updateFlow(qqBinds, accountId, QrFlowState(active = true, qrcode = task.url, phase = "waiting", message = "用手机 QQ 扫描二维码"))
                    val credential = qqBindClient.waitForBind(task, { isActive }, { phase, msg ->
                        val qr = qqBinds[accountId]?.qrcode ?: task.url
                        updateFlow(qqBinds, accountId, QrFlowState(active = true, qrcode = qr, phase = phase, message = msg))
                    })
                    if (credential != null) {
                        stagePendingQrCredential(
                            account = account,
                            botId = credential.appId,
                            secret = credential.appSecret,
                            ownerId = credential.userOpenId.orEmpty()
                        )
                    }
                } else if (account.kind == ChannelKind.WECOMBOT || account.kind == ChannelKind.FEISHU) {
                    val isWecomBot = account.kind == ChannelKind.WECOMBOT
                    val credential = if (isWecomBot) {
                        createWecomBotWithQrcode(
                            client = httpClient,
                            isActive = { isActive },
                            onQrcode = { url ->
                                updateFlow(botQrLogins, accountId, QrFlowState(active = true, qrcode = url, phase = "waiting", message = "用手机企业微信扫描二维码"))
                            },
                            onStatus = { phase, msg ->
                                val qr = botQrLogins[accountId]?.qrcode.orEmpty()
                                updateFlow(botQrLogins, accountId, QrFlowState(active = true, qrcode = qr, phase = phase, message = msg))
                            }
                        )
                    } else {
                        createFeishuAppWithQrcode(
                            client = httpClient,
                            isActive = { isActive },
                            onQrcode = { url ->
                                updateFlow(botQrLogins, accountId, QrFlowState(active = true, qrcode = url, phase = "waiting", message = "用手机飞书扫描二维码"))
                            },
                            onStatus = { phase, msg ->
                                val qr = botQrLogins[accountId]?.qrcode.orEmpty()
                                updateFlow(botQrLogins, accountId, QrFlowState(active = true, qrcode = qr, phase = phase, message = msg))
                            }
                        )
                    }
                    if (credential != null) {
                        stagePendingQrCredential(
                            account = account,
                            botId = credential.id,
                            secret = credential.secret,
                            ownerId = credential.ownerId
                        )
                    }
                } else {
                    val credential = loginWeixinWithQrcode(
                        client = httpClient,
                        isActive = { isActive },
                        onQrcode = { url ->
                            val old = weixinLogins[accountId]
                            updateFlow(weixinLogins, accountId, QrFlowState(active = true, qrcode = url, phase = old?.phase ?: "waiting", message = old?.message ?: "用手机微信扫描二维码"))
                        },
                        onStatus = { phase, msg ->
                            val qr = weixinLogins[accountId]?.qrcode.orEmpty()
                            updateFlow(weixinLogins, accountId, QrFlowState(active = phase != "confirmed" && phase != "error" && phase != "expired", qrcode = qr, phase = phase, message = msg))
                        }
                    )
                    if (credential != null) {
                        stagePendingQrCredential(
                            account = account,
                            botId = credential.botId,
                            secret = credential.botToken,
                            ownerId = credential.userId,
                            weixinCredential = credential
                        )
                    }
                }
            } catch (e: CancellationException) {
                updateFlow(flowStore, accountId, QrFlowState())
                throw e
            } catch (e: Throwable) {
                FileLogger.e(TAG, "桥接扫码登录失败: $accountId", e)
                updateFlow(flowStore, accountId, QrFlowState(active = false, phase = "error", message = (e.message ?: "登录失败").take(200)))
                updateRuntime(accountId) { it.copy(error = (e.message ?: "登录失败").take(300)) }
            } finally {
                loginJobs.remove(accountId)
            }
        }
        loginJobs[accountId] = job
        return true to "正在获取二维码"
    }

    fun cancelLogin(accountId: String) {
        // 取消扫码/禁用/退出/删除都作废未确认凭据，不能事后再生效。
        pendingQrCredentials.remove(accountId)
        loginJobs.remove(accountId)?.cancel()
        weixinLogins.remove(accountId)
        qqBinds.remove(accountId)
        botQrLogins.remove(accountId)
        publish()
    }

    // ── 会话与绑定 ────────────────────────────────────────────────────────

    suspend fun listSessionsForBinding(): List<SessionChoice> = loadBindTargets(50)

    private suspend fun loadBindTargets(limit: Int): List<SessionChoice> {
        groupChatRepository.ensureLoaded()
        val occupied = loadOccupancy()
        val groups = groupChatRepository.snapshot.value.groups
            .sortedByDescending { it.updatedAt }
            .take(limit)
            .map { group ->
                val targetId = groupTargetId(group.id)
                SessionChoice(
                    id = targetId,
                    title = context.getString(R.string.im_bridge_group_target_title, group.name),
                    occupiedBy = occupied[targetId].orEmpty()
                )
            }
        val sessions = loadRootSessions(limit).map { session ->
            SessionChoice(session.id, session.title, occupied[session.id].orEmpty())
        }
        // 会话与群聊分开计数、会话在前：此前群聊先占满名额，/new 之前的旧会话
        // 在 /list 里根本出现不了，用户无从 /use 切回，看起来像被清空。
        return sessions + groups
    }

    private fun isGroupTarget(targetId: String): Boolean = targetId.startsWith(GROUP_TARGET_PREFIX)

    private fun groupTargetId(groupId: String): String = "$GROUP_TARGET_PREFIX$groupId"

    private fun groupIdFromTarget(targetId: String): String = targetId.removePrefix(GROUP_TARGET_PREFIX)

    private suspend fun targetExists(targetId: String): Boolean {
        if (isGroupTarget(targetId)) {
            groupChatRepository.ensureLoaded()
            val groupId = groupIdFromTarget(targetId)
            return groupChatRepository.snapshot.value.groups.any { it.id == groupId }
        }
        return chatSessionRepository.getById(targetId) != null
    }

    private suspend fun loadRootSessions(limit: Int): List<ChatSession> {
        val workspace = workspaceRepository.activeWorkspace() ?: return emptyList()
        val bound = chatSessionRepository.getRootSessionsByWorkspaceRefOnce(workspace.instanceId, workspace.id)
        val legacy = chatSessionRepository.getRootSessionsByWorkspaceOnce(workspace.path)
        return (bound + legacy).distinctBy { it.id }
            .sortedWith(compareByDescending<ChatSession> { it.isPinned }.thenByDescending { it.updatedAt })
            .take(limit)
    }

    private suspend fun loadOccupancy(): Map<String, String> {
        val occupied = mutableMapOf<String, String>()
        for (account in config.accounts) {
            if (account.sessionId.isNotBlank()) occupied[account.sessionId] = "${account.label} 的固定会话"
        }
        for (binding in store.loadBindings().values) {
            if (binding.fixed || occupied.containsKey(binding.sessionId)) continue
            val parsed = parsePeerId(binding.peerId)
            occupied[binding.sessionId] = if (parsed != null) {
                "${kindDisplayName(parsed.kind)} ${binding.title ?: parsed.userId.takeLast(6)}"
            } else "另一个对端"
        }
        return occupied
    }

    private suspend fun findSessionOwner(
        sessionId: String,
        exceptPeerId: String? = null,
        exceptAccountId: String? = null
    ): String? {
        for (account in config.accounts) {
            if (account.sessionId != sessionId) continue
            if (exceptAccountId != null && account.id == exceptAccountId) continue
            return "${account.label} 的固定会话"
        }
        for (binding in store.loadBindings().values) {
            if (binding.sessionId != sessionId || binding.fixed) continue
            if (exceptPeerId != null && binding.peerId == exceptPeerId) continue
            val parsed = parsePeerId(binding.peerId)
            return if (parsed != null) {
                "${kindDisplayName(parsed.kind)} 用户 ${parsed.userId.takeLast(6)}"
            } else "另一个对端"
        }
        return null
    }

    suspend fun bindAccountSession(accountId: String, sessionId: String, sessionTitle: String): Pair<Boolean, String> {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return false to "账号不存在"
        if (sessionId.isBlank()) {
            config = store.updateConfig { current ->
                current.copy(accounts = current.accounts.map {
                    if (it.id == accountId) it.copy(sessionId = "", sessionTitle = "") else it
                })
            }
            publish()
            return true to "已取消固定会话"
        }
        val owner = findSessionOwner(sessionId, exceptAccountId = accountId)
        if (owner != null) return false to "这个会话已被「$owner」占用"
        config = store.updateConfig { current ->
            current.copy(accounts = current.accounts.map {
                if (it.id == accountId) it.copy(sessionId = sessionId, sessionTitle = sessionTitle.take(100)) else it
            })
        }
        store.removeBindingsByAccount(account.id)
        publish()
        return true to "已固定到该会话"
    }

    private suspend fun createSession(title: String, mode: AgentMode = AgentMode.BUILD): String {
        val workspace = workspaceRepository.activeWorkspace() ?: throw IllegalStateException("当前没有可用工作区")
        val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = if (providerId != null && model != null) {
            modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.MEDIUM.name
        } else ReasoningEffort.MEDIUM.name
        val session = sessionUseCase.newSession(
            workspaceRef = workspace.ref,
            workspacePath = workspace.path,
            providerId = providerId,
            model = model,
            reasoningEffort = effort,
            mode = mode
        ).copy(title = title.take(100))
        sessionUseCase.upsertSession(session)
        return session.id
    }

    private suspend fun latestTimestamp(sessionId: String): Long =
        listMessagesAfter(sessionId, 0L).maxOfOrNull { it.timestamp } ?: 0L

    private suspend fun listMessagesAfter(sessionId: String, after: Long): List<AgentMessageRecord> =
        messageRepository.getMessagesPageDescending(sessionId, before = null, after = after, limit = 200)
            .asReversed()
            .filter { it.timestamp > after }

    private suspend fun sendUserMessage(sessionId: String, text: String): Pair<Boolean, String> {
        val session = chatSessionRepository.getById(sessionId)
            ?: return false to "会话不存在，可能已被删除"
        val delays = longArrayOf(2_000L, 5_000L, 10_000L)
        var last = "消息未被接受"
        for (attempt in 0..delays.size) {
            if (!requestBus.isAttached) {
                last = "聊天界面未就绪，请打开 App 主界面后重试"
            } else {
                // skipTitleUpdate：机器人会话标题带账号与时间（如「QQ机器人1 会话 12-31 01:18」），
                // 首聊被首条消息/AI 标题覆盖后，用户在列表里再也认不出旧会话，以为被清空。
                val accepted = requestBus.submit(
                    AgentChatRequest.Send(sessionId, text, session.workspacePath, skipTitleUpdate = true)
                )
                if (accepted) return true to ""
                last = "会话队列已满，请稍后再试"
                if (!requestBus.isAttached) {
                    last = "聊天界面未就绪，请打开 App 主界面后重试"
                } else {
                    return false to last
                }
            }
            if (attempt < delays.size) delay(delays[attempt])
        }
        return false to last
    }

    private suspend fun resolveBinding(account: ChannelAccount, peerId: String): PeerBinding? {
        if (account.sessionId.isNotBlank()) {
            return PeerBinding(
                peerId = peerId,
                sessionId = account.sessionId,
                cursor = 0L,
                title = account.sessionTitle.ifBlank { account.label },
                fixed = true
            )
        }
        return store.loadBindings()[peerId]
    }

    private suspend fun ensureBinding(account: ChannelAccount, peerId: String, message: IncomingMessage): PeerBinding {
        if (account.sessionId.isNotBlank()) {
            if (targetExists(account.sessionId)) {
                val fixed = PeerBinding(
                    peerId = peerId,
                    sessionId = account.sessionId,
                    cursor = store.loadBindings()[peerId]?.cursor ?: System.currentTimeMillis(),
                    title = account.sessionTitle.ifBlank { account.label },
                    fixed = true
                )
                store.saveBinding(fixed)
                return fixed
            }
            config = store.updateConfig { current ->
                current.copy(accounts = current.accounts.map {
                    if (it.id == account.id) it.copy(sessionId = "", sessionTitle = "") else it
                })
            }
            sendPlain(account, message, "「${account.label}」固定绑定的会话或群聊已被删除，已改回按联系人各自建会话。")
        }
        val existing = store.loadBindings()[peerId]
        if (existing != null && !existing.fixed) {
            if (targetExists(existing.sessionId)) return existing
            store.removeBinding(peerId)
        }
        val kindName = kindDisplayName(account.kind)
        val title = "${account.label} · $kindName · ${message.userId.takeLast(6)}"
        val sessionId = createSession(title, AgentMode.BUILD)
        val binding = PeerBinding(peerId = peerId, sessionId = sessionId, cursor = System.currentTimeMillis(), title = title)
        store.saveBinding(binding)
        sendPlain(
            account, message,
            if (existing != null) "原来的会话已被删除，已新建「$title」。" else "已新建会话「$title」，后续消息都会交给它执行。"
        )
        return binding
    }

    // ── 入站消息处理 ──────────────────────────────────────────────────────

    private fun launchInbound(accountId: String, message: IncomingMessage) {
        val inFlight = inboundInFlight.getOrPut(accountId) { AtomicInteger(0) }
        if (inFlight.incrementAndGet() > MAX_INBOUND_IN_FLIGHT) {
            // 超限直接丢弃且不写日志：洪泛时日志刷盘本身也会拖卡全应用。
            inFlight.decrementAndGet()
            return
        }
        scope.launch {
            try {
                handleInboundMessage(accountId, message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                FileLogger.w(TAG, "桥接入站消息处理失败", e)
                runCatching {
                    updateRuntime(accountId) {
                        it.copy(error = (e.message ?: "处理消息失败").take(300))
                    }
                }
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    private suspend fun handleInboundMessage(accountId: String, message: IncomingMessage) {
        val account = config.accounts.firstOrNull { it.id == accountId } ?: return
        // bot 回声直接丢弃，防机器人回复被自己当新消息处理形成循环。
        if (message.isBot) return
        // 全通道默认拒绝：只有所有者（ownerId/白名单）或用户显式 allowAll 才处理。
        // 此前仅 QQ 有白名单，其他通道任何人都能驱动 Agent、自批工具、取文件、切 AUTO。
        if (!BridgeSenderPolicy.isAllowed(account, config.allowList, message.userId)) {
            // 未授权发送者绝不写入 lastSenderId：固定会话的审批摘要曾按 lastSender
            // 外发，陌生人发一条消息即可污染接收者、截获审批内容。
            updateRuntime(accountId) { it.copy(lastMessageAt = System.currentTimeMillis()) }
            return
        }
        // lastSenderId 只记所有者：allowAll 下的非所有者同样不得成为审批接收者。
        if (BridgeSenderPolicy.isOwner(account, config.allowList, message.userId)) {
            updateRuntime(accountId) {
                it.copy(lastSenderId = message.userId, lastMessageAt = System.currentTimeMillis())
            }
        } else {
            updateRuntime(accountId) { it.copy(lastMessageAt = System.currentTimeMillis()) }
        }
        val peerId = makePeerId(account.kind, account.id, message.userId)
        var promptText = message.text
        if (message.attachments.isNotEmpty()) {
            val senderLabel = "${account.label} · ${message.userId.takeLast(6)}"
            val preBinding = resolveBinding(account, peerId)
            val uploadTargetGroup = preBinding?.sessionId
                ?.takeIf { target -> isGroupTarget(target) }
                ?.let { target -> loadGroup(groupIdFromTarget(target)) }
            val saved = mutableListOf<Triple<String, AttachmentKind, String>>()
            val uploadedGroupFiles = mutableListOf<GroupChatFile>()
            // 单条消息附件总量配额：此前 10 个 × 50MB 可一次落盘 500MB，反复发送填满存储。
            var remainingQuota = MAX_BRIDGE_ATTACHMENT_TOTAL_BYTES
            for (attachment in message.attachments.take(MAX_BRIDGE_ATTACHMENTS)) {
                if (remainingQuota <= 0) break
                if (attachment.size > remainingQuota) continue
                val savedItem = if (uploadTargetGroup != null) {
                    saveGroupAttachment(account, uploadTargetGroup.id, attachment, senderLabel, remainingQuota)?.let { file ->
                        uploadedGroupFiles += file
                        remainingQuota -= file.size
                        Triple(file.containerPath, attachment.kind, attachment.name.ifBlank { file.name })
                    }
                } else {
                    saveAttachment(account, attachment, remainingQuota)?.also { (_, size) ->
                        remainingQuota -= size
                    }?.first
                }
                if (savedItem != null) saved += savedItem
            }
            if (uploadTargetGroup != null && uploadedGroupFiles.isNotEmpty()) {
                groupChatRepository.addFiles(uploadTargetGroup.id, uploadedGroupFiles)
            }
            if (saved.isEmpty()) {
                sendPlain(account, message, "附件没能下载下来，可能是链接已过期，重新发一次试试。")
                return
            }
            if (saved.size < message.attachments.size) {
                sendPlain(account, message, "有 ${message.attachments.size - saved.size} 个附件没下载成功，其余已收到。")
            }
            promptText = buildAttachmentPrompt(message.text, saved)
        }
        if (config.typingHint) {
            runCatching { sendPlain(account, message, "正在处理…") }
                .onFailure {
                    if (it is CancellationException) throw it
                    FileLogger.w(TAG, "发送桥接处理中提示失败", it)
                }
        }
        val text = promptText.trim()
        if (text.isBlank()) return
        if (text.startsWith("/") && handleCommand(account, message, peerId, text)) return
        val binding = runCatching { ensureBinding(account, peerId, message) }.getOrElse { e ->
            if (e is CancellationException) throw e
            FileLogger.e(TAG, "桥接创建会话绑定失败", e)
            sendPlain(account, message, "创建会话失败：${(e.message ?: "未知原因").take(300)}")
            return
        }
        // allowAll 非所有者不得借用所有者会话的 AUTO 权限：固定会话若处于 AUTO、
        // PLAN 退出后将恢复 AUTO、或目标自主运行中（权限等同 AUTO），非所有者
        // 消息一律拒绝执行，只放行普通 BUILD/PLAN 会话。
        if (!isGroupTarget(binding.sessionId)) {
            val session = chatSessionRepository.getById(binding.sessionId)
            val canDrive = session == null || BridgeSenderPolicy.canDriveSession(
                account = account,
                allowList = config.allowList,
                userId = message.userId,
                sessionAuto = session.mode == AgentMode.AUTO,
                modeBeforePlanAuto = session.modeBeforePlan == AgentMode.AUTO,
                goalActive = session.goalStatus == GoalStatus.ACTIVE
            )
            if (!canDrive) {
                sendPlain(
                    account, message,
                    "该会话处于自动执行模式，仅所有者可通过桥接驱动。请联系所有者切换模式或改绑会话。"
                )
                return
            }
        }
        if (isGroupTarget(binding.sessionId)) {
            runGroupPrompt(account, message, binding, text)
        } else {
            runPrompt(account, message, binding, text)
        }
    }

    /** 入站附件字节：tgfile:/slackfile: 是通道私有引用，必须经对应通道带鉴权下载，
     *  不能走通用 URL 下载（此前恒失败，Telegram/Slack 附件全被误杀）。 */
    private suspend fun inboundAttachmentBytes(
        account: ChannelAccount,
        attachment: com.hulicode.feature.imbridge.domain.InboundAttachment
    ): ByteArray? {
        attachment.bytes?.let { return it }
        val url = attachment.url ?: return null
        return when {
            url.startsWith("tgfile:") ->
                telegramChannels[account.id]?.downloadAttachment(url.removePrefix("tgfile:"))
            url.startsWith("slackfile:") ->
                slackChannels[account.id]?.downloadAttachment(url.removePrefix("slackfile:"))
            else -> downloadBytes(url)
        }
    }

    private suspend fun saveAttachment(
        account: ChannelAccount,
        attachment: com.hulicode.feature.imbridge.domain.InboundAttachment,
        remainingQuota: Long = MAX_INBOUND_ATTACHMENT_BYTES
    ): Pair<Triple<String, AttachmentKind, String>, Long>? {
        return try {
            val limit = minOf(MAX_INBOUND_ATTACHMENT_BYTES, remainingQuota)
            if (attachment.size > limit) return null
            val bytes = inboundAttachmentBytes(account, attachment) ?: return null
            if (bytes.isEmpty() || bytes.size > limit) return null
            // 累计配额：单条消息有总量上限，但反复发送仍可填满存储；
            // inbox 现有总量 + 本附件超过上限即拒绝落盘。
            val inboxBytes = runCatching {
                fileAccessProvider.listFiles("~/workspace/.hulicode/inbox")
                    .filter { !it.isDirectory }.sumOf { it.size }
            }.getOrDefault(0L)
            if (inboxBytes + bytes.size > MAX_BRIDGE_INBOX_TOTAL_BYTES) return null
            val name = uniqueAttachmentName(safeAttachmentName(attachment.name))
            val relPath = ".hulicode/inbox/$name"
            fileAccessProvider.writeBytes("~/workspace/$relPath", bytes, overwrite = false)
            Triple(relPath, attachment.kind, attachment.name) to bytes.size.toLong()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "保存桥接入站附件失败: ${attachment.name}", e)
            null
        }
    }

    private suspend fun saveGroupAttachment(
        account: ChannelAccount,
        groupId: String,
        attachment: com.hulicode.feature.imbridge.domain.InboundAttachment,
        uploader: String,
        remainingQuota: Long = MAX_GROUP_FILE_BYTES
    ): GroupChatFile? {
        return try {
            val limit = minOf(MAX_GROUP_FILE_BYTES, remainingQuota)
            if (attachment.size > limit) return null
            val bytes = inboundAttachmentBytes(account, attachment) ?: return null
            if (bytes.isEmpty() || bytes.size > limit) return null
            val safeName = safeAttachmentName(attachment.name)
            val dir = groupChatRepository.groupFilesDir(groupId).apply { mkdirs() }
            val target = File(dir, "${UUID.randomUUID().toString().take(8)}_$safeName")
            target.outputStream().use { it.write(bytes) }
            GroupChatFile(
                id = UUID.randomUUID().toString(),
                name = attachment.name.ifBlank { safeName }.take(120),
                path = target.absolutePath,
                containerPath = "~/.hulicode/group_chat_files/${dir.name}/${target.name}",
                size = bytes.size.toLong(),
                mimeType = when (attachment.kind) {
                    AttachmentKind.IMAGE -> "image/*"
                    AttachmentKind.VIDEO -> "video/*"
                    AttachmentKind.FILE -> ""
                },
                uploadedBy = uploader,
                uploadedAt = System.currentTimeMillis()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "保存桥接群聊附件失败: ${attachment.name}", e)
            null
        }
    }

    private suspend fun loadGroup(groupId: String): GroupChat? {
        groupChatRepository.ensureLoaded()
        return groupChatRepository.snapshot.value.groups.firstOrNull { it.id == groupId }
    }

    private suspend fun boundGroup(
        account: ChannelAccount,
        peerId: String,
        message: IncomingMessage
    ): GroupChat? {
        val binding = resolveBinding(account, peerId)
        if (binding == null) {
            sendPlain(account, message, "当前没有绑定会话，先发条消息或 /bind 绑定群聊。")
            return null
        }
        if (!isGroupTarget(binding.sessionId)) {
            sendPlain(account, message, "此指令仅支持群聊绑定，当前绑定的是普通会话。")
            return null
        }
        val group = loadGroup(groupIdFromTarget(binding.sessionId))
        if (group == null) {
            sendPlain(account, message, "绑定的群聊不存在，可能已被删除。")
        }
        return group
    }

    private fun groupMessageOutgoing(groupMessage: GroupChatMessage): String = when (groupMessage.role) {
        GroupMessageRole.AGENT -> "${groupMessage.senderName}：${groupMessage.content}"
        GroupMessageRole.SYSTEM -> groupMessage.content
        GroupMessageRole.USER -> ""
    }

    private suspend fun sendGroupMessage(
        account: ChannelAccount,
        message: IncomingMessage,
        groupMessage: GroupChatMessage
    ) {
        val outgoing = groupMessageOutgoing(groupMessage)
        if (outgoing.isNotBlank()) {
            runCatching { sendGroupReply(account, message, outgoing) }
                .onFailure {
                    if (it is CancellationException) throw it
                    FileLogger.w(TAG, "桥接群聊回复发送失败", it)
                }
        }
    }

    private fun formatGroupFileSize(size: Long): String = when {
        size >= 1024L * 1024 * 1024 -> String.format(
            java.util.Locale.US, "%.1f GB", size / (1024.0 * 1024 * 1024)
        )
        size >= 1024L * 1024 -> String.format(
            java.util.Locale.US, "%.1f MB", size / (1024.0 * 1024)
        )
        size >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", size / 1024.0)
        else -> "$size B"
    }

    private fun formatGroupTime(timestamp: Long): String =
        if (timestamp <= 0L) "" else java.text.SimpleDateFormat(
            "MM-dd HH:mm", java.util.Locale.getDefault()
        ).format(java.util.Date(timestamp))

    /**
     * 下载入站附件：附件 URL 来自外部消息，必须做 SSRF 校验（拒绝内网/本机目标，
     * 重定向逐跳复检）并流式限长，避免超大响应整段载入内存。
     */
    private suspend fun downloadBytes(url: String): ByteArray {
        val client = httpClient.newBuilder().followRedirects(false).build()
        var current = url
        repeat(6) { hop ->
            val pinned = com.hulicode.core.util.UrlSafety.pinnedClient(client, current)
            val response = pinned.newCall(Request.Builder().url(current).get().build()).await()
            response.use {
                if (it.code in 300..399) {
                    val location = it.header("Location") ?: throw IOException("重定向缺少 Location")
                    current = try {
                        java.net.URI(current).resolve(location).toString()
                    } catch (e: Throwable) {
                        imBoundaryLog(TAG, "入站附件重定向地址非法", e)
                        throw IOException("重定向地址非法", e)
                    }
                    return@use
                }
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                val body = it.body ?: throw IOException("空响应")
                if (body.contentLength() > MAX_INBOUND_ATTACHMENT_BYTES) {
                    throw IOException("附件超过 ${MAX_INBOUND_ATTACHMENT_BYTES / 1024 / 1024} MB")
                }
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (out.size() + read > MAX_INBOUND_ATTACHMENT_BYTES) {
                            throw IOException("附件超过 ${MAX_INBOUND_ATTACHMENT_BYTES / 1024 / 1024} MB")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                return out.toByteArray()
            }
            if (hop == 5) throw IOException("重定向次数过多")
        }
        throw IOException("重定向次数过多")
    }

    private suspend fun runPrompt(account: ChannelAccount, message: IncomingMessage, binding: PeerBinding, text: String) {
        val startCursor = latestTimestamp(binding.sessionId)
        val sent = sendUserMessage(binding.sessionId, text)
        if (!sent.first) {
            sendPlain(account, message, "发送失败：${sent.second.ifBlank { "未知原因" }}")
            return
        }
        val lock = replyLocks.getOrPut(binding.sessionId) { Mutex() }
        try {
            lock.withLock {
                val result = dispatchReply(account, message, binding.sessionId, startCursor)
                if (result.lastTimestamp > 0) {
                    val latest = store.loadBindings()[binding.peerId] ?: binding
                    store.saveBinding(latest.copy(cursor = result.lastTimestamp))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "桥接回传失败", e)
            sendPlain(account, message, "回传失败：${(e.message ?: e.javaClass.simpleName).take(300)}")
        } finally {
            runStateStore.clearLive(binding.sessionId)
        }
    }

    private suspend fun runGroupPrompt(
        account: ChannelAccount,
        message: IncomingMessage,
        binding: PeerBinding,
        text: String
    ) {
        groupChatRepository.ensureLoaded()
        val groupId = groupIdFromTarget(binding.sessionId)
        val group = groupChatRepository.snapshot.value.groups.firstOrNull { it.id == groupId }
        if (group == null) {
            sendPlain(account, message, "绑定的群聊不存在，可能已被删除。")
            return
        }
        val lock = replyLocks.getOrPut(binding.sessionId) { Mutex() }
        val senderName = "${account.label} · ${message.userId.takeLast(6)}"
        try {
            lock.withLock {
                val job = currentCoroutineContext()[Job]
                if (job != null) groupRunJobs[groupId] = job
                try {
                    groupChatCoordinator.get().processUserMessage(
                        groupId = groupId,
                        text = text,
                        senderName = senderName,
                        forceCommander = BridgeSenderPolicy.isOwner(account, config.allowList, message.userId),
                        onMessage = { groupMessage ->
                            sendGroupMessage(account, message, groupMessage)
                        }
                    )
                    val latest = store.loadBindings()[binding.peerId] ?: binding
                    store.saveBinding(latest.copy(cursor = System.currentTimeMillis()))
                } finally {
                    if (job != null && groupRunJobs[groupId] === job) groupRunJobs.remove(groupId)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.e(TAG, "桥接群聊处理失败", e)
            sendPlain(account, message, "群聊处理失败：${(e.message ?: e.javaClass.simpleName).take(300)}")
        }
    }

    private suspend fun sendGroupReply(account: ChannelAccount, message: IncomingMessage, text: String) {
        val plain = toPlainText(text)
        if (plain.isBlank()) return
        val chunks = splitForIm(plain, config.maxChunkChars)
        chunks.forEach { chunk -> sendGroupChunk(account, message, chunk) }
    }

    private suspend fun sendGroupChunk(account: ChannelAccount, message: IncomingMessage, text: String) {
        if (account.kind == ChannelKind.WEIXIN) {
            val channel = weixinChannels[account.id] ?: throw IOException("${account.label} 通道未连接")
            channel.sendText(message.userId, text)
            return
        }
        val channel = qqChannels[account.id] ?: throw IOException("${account.label} 通道未连接")
        val msgId = message.messageId?.takeIf { it.isNotBlank() }
        if (msgId != null) {
            val key = "${account.id}\u0000$msgId"
            if (replyCountByMsg.size > 200) replyCountByMsg.clear()
            val used = replyCountByMsg[key] ?: 0
            if (used < 4) {
                replyCountByMsg[key] = used + 1
                channel.sendText(message.userId, text, msgId)
                return
            }
        }
        channel.sendText(message.userId, text)
    }

    // ── 回复 ──────────────────────────────────────────────────────────────

    private data class ReplyOutcome(val status: String, val error: String?, val timedOut: Boolean)
    private data class ReplyResult(val lastTimestamp: Long)

    private suspend fun waitForRunPolling(sessionId: String, timeoutMs: Long = 600_000L): ReplyOutcome {
        val deadline = System.currentTimeMillis() + timeoutMs
        var state = runStateStore.snapshot(sessionId)
        if (state?.running != true) {
            // sendMessage 入队后 run 可能尚未启动：改等状态流推送启动（最多 4 秒），不再固定轮询。
            val started = withTimeoutOrNull(4_000L) {
                runStateStore.states.map { it[sessionId] }.first { it?.running == true }
            }
            if (started == null) {
                state = runStateStore.snapshot(sessionId)
                return ReplyOutcome(state?.status ?: "idle", state?.error, timedOut = false)
            }
            state = started
        }
        val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
        val idle = runStateStore.awaitIdle(sessionId, remaining)
        return if (idle?.running == true) {
            ReplyOutcome("timeout", null, timedOut = true)
        } else {
            ReplyOutcome(idle?.status ?: state?.status ?: "idle", idle?.error, timedOut = false)
        }
    }

    /** 等本轮真正开始（最多 4 秒）；若已在上一步快速结束则返回最后状态。 */
    private suspend fun awaitRunStart(sessionId: String, timeoutMs: Long = 4_000L): AgentRunSnapshot? {
        val current = runStateStore.snapshot(sessionId)
        if (current?.running == true) return current
        return withTimeoutOrNull(timeoutMs) {
            runStateStore.states.map { it[sessionId] }.first { it?.running == true }
        } ?: runStateStore.snapshot(sessionId)
    }

    private fun currentOutcome(sessionId: String): ReplyOutcome {
        val state = runStateStore.snapshot(sessionId)
        return ReplyOutcome(state?.status ?: "idle", state?.error, timedOut = false)
    }

    private fun streamFailureText(outcome: ReplyOutcome): String {
        val detail = outcome.error?.trim()?.take(500).orEmpty()
        return if (detail.isNotEmpty()) "本轮执行失败：$detail" else "本轮执行失败"
    }

    private fun errorReplyText(
        messages: List<AgentMessageRecord>,
        outcome: ReplyOutcome,
        includeReasoning: Boolean = true
    ): String {
        val trace = collectTrace(messages, includeReasoning)
        return buildString {
            append(streamFailureText(outcome))
            if (trace.isNotBlank()) append("\n\n").append(trace)
        }
    }

    private fun collectAssistantText(messages: List<AgentMessageRecord>): String =
        messages.filter { it.role == MessageRole.ASSISTANT && !it.isCompactionMarker && !it.isContextSummary }
            .mapNotNull { it.content.trim().takeIf(String::isNotEmpty) }
            .joinToString("\n\n")
            .trim()

    private fun lastAssistantText(messages: List<AgentMessageRecord>): String {
        for (i in messages.indices.reversed()) {
            val message = messages[i]
            if (message.role != MessageRole.ASSISTANT) continue
            if (message.isCompactionMarker || message.isContextSummary) continue
            val text = message.content.trim()
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    private suspend fun collectWithRetry(sessionId: String, startCursor: Long): Pair<List<AgentMessageRecord>, String> {
        var messages = listMessagesAfter(sessionId, startCursor)
        var text = collectAssistantText(messages)
        repeat(6) {
            if (text.isNotEmpty()) return messages to text
            delay(700L)
            messages = listMessagesAfter(sessionId, startCursor)
            text = collectAssistantText(messages)
        }
        return messages to text
    }

    private suspend fun emitText(
        account: ChannelAccount,
        message: IncomingMessage,
        text: String,
        maxChars: Int,
        isFinal: Boolean = false,
        reserveMessages: Int = 0
    ): Int {
        var chunks = splitForIm(text, maxChars)
        // QQ 单条消息最多被动回复 4 条；给本轮自动回传的附件预留条数，避免文件只能靠主动消息发送。
        val maxChunks = if (account.kind == ChannelKind.QQ && !message.messageId.isNullOrBlank()) {
            (4 - reserveMessages.coerceIn(0, 3)).coerceAtLeast(1)
        } else 4
        if (chunks.size > maxChunks) {
            val head = chunks.take(maxChunks - 1)
            val tail = chunks.drop(maxChunks - 1).joinToString("\n\n")
            chunks = head + tail
        }
        chunks.forEachIndexed { index, chunk ->
            sendPlain(account, message, chunk, isFinal && index == chunks.lastIndex)
        }
        return chunks.size
    }

    private suspend fun dispatchReply(
        account: ChannelAccount,
        message: IncomingMessage,
        sessionId: String,
        startCursor: Long
    ): ReplyResult {
        val mode = when (account.kind) {
            ChannelKind.QQ -> config.replyMode.qq
            ChannelKind.WEIXIN -> config.replyMode.weixin
            ChannelKind.WECOM -> config.replyMode.wecom
            ChannelKind.TELEGRAM -> config.replyMode.telegram
            ChannelKind.DISCORD -> config.replyMode.discord
            ChannelKind.SLACK -> config.replyMode.slack
            ChannelKind.DINGTALK -> config.replyMode.dingtalk
            ChannelKind.WECOMBOT -> config.replyMode.wecombots
            ChannelKind.MATRIX -> config.replyMode.matrix
            ChannelKind.FEISHU -> config.replyMode.feishu
            ChannelKind.WHATSAPP -> config.replyMode.whatsapp
        }
        return when (mode) {
            ReplyMode.SUMMARY -> replySummary(account, message, sessionId, startCursor)
            ReplyMode.STREAM -> replyStream(account, message, sessionId, startCursor)
            ReplyMode.COMPLETE -> replyComplete(account, message, sessionId, startCursor)
        }
    }

    private suspend fun replyComplete(account: ChannelAccount, message: IncomingMessage, sessionId: String, startCursor: Long): ReplyResult {
        val outcome = waitForRunPolling(sessionId)
        val messages = listMessagesAfter(sessionId, startCursor)
        var lastTimestamp = messages.maxOfOrNull { it.timestamp } ?: 0L
        if (outcome.status == "error" || !outcome.error.isNullOrBlank()) {
            val failure = errorReplyText(messages, outcome, BridgeSenderPolicy.isOwner(account, config.allowList, message.userId))
            emitText(account, message, failure, config.maxChunkChars, isFinal = true)
            return ReplyResult(lastTimestamp)
        }
        if (outcome.status == "cancelled") {
            sendPlain(account, message, "本轮已停止")
            return ReplyResult(lastTimestamp)
        }
        if (outcome.timedOut) {
            val partial = collectAssistantText(messages)
            if (partial.isNotEmpty()) emitText(account, message, "$partial\n\n（等待超时，任务可能仍在执行，可发 /status 查看）", config.maxChunkChars)
            else sendPlain(account, message, "等待超时，任务可能仍在执行，可发 /status 查看")
            return ReplyResult(lastTimestamp)
        }
        val collected = collectWithRetry(sessionId, startCursor)
        val messagesForReply = collected.first.ifEmpty { messages }
        lastTimestamp = messagesForReply.maxOfOrNull { it.timestamp } ?: lastTimestamp
        val text = collected.second.ifEmpty { collectAssistantText(messages) }
        val trace = collectTrace(messagesForReply, BridgeSenderPolicy.isOwner(account, config.allowList, message.userId))
        val attachments = collectRunAttachments(messagesForReply)
        val combined = listOf(trace, text).filter { it.isNotBlank() }.joinToString("\n\n")
        if (combined.isEmpty()) {
            if (attachments.isNotEmpty()) sendPlain(account, message, "已发送 ${attachments.size} 个文件", isFinal = true)
            else sendPlain(account, message, "本轮没有文本输出")
        } else {
            emitText(account, message, combined, config.maxChunkChars, isFinal = true, reserveMessages = attachments.size)
        }
        if (attachments.isNotEmpty()) sendRunAttachments(account, message, attachments)
        return ReplyResult(lastTimestamp)
    }

    private suspend fun replySummary(account: ChannelAccount, message: IncomingMessage, sessionId: String, startCursor: Long): ReplyResult {
        val outcome = waitForRunPolling(sessionId)
        val messages = listMessagesAfter(sessionId, startCursor)
        var lastTimestamp = messages.maxOfOrNull { it.timestamp } ?: 0L
        if (outcome.status == "error" || !outcome.error.isNullOrBlank()) {
            val failure = errorReplyText(messages, outcome, BridgeSenderPolicy.isOwner(account, config.allowList, message.userId))
            emitText(account, message, failure, config.maxChunkChars, isFinal = true)
            return ReplyResult(lastTimestamp)
        }
        if (outcome.status == "cancelled") {
            sendPlain(account, message, "本轮已停止")
            return ReplyResult(lastTimestamp)
        }
        val collected = collectWithRetry(sessionId, startCursor)
        val messagesForReply = collected.first.ifEmpty { messages }
        lastTimestamp = messagesForReply.maxOfOrNull { it.timestamp } ?: lastTimestamp
        val text = lastAssistantText(messagesForReply)
        val trace = collectTrace(messagesForReply, BridgeSenderPolicy.isOwner(account, config.allowList, message.userId))
        val attachments = collectRunAttachments(messagesForReply)
        val combined = listOf(trace, text).filter { it.isNotBlank() }.joinToString("\n\n")
        if (combined.isEmpty()) {
            if (attachments.isNotEmpty()) sendPlain(account, message, "已发送 ${attachments.size} 个文件", isFinal = true)
            else sendPlain(account, message, "本轮没有文本输出")
        } else {
            emitText(account, message, combined, config.maxChunkChars, isFinal = true, reserveMessages = attachments.size)
        }
        if (attachments.isNotEmpty()) sendRunAttachments(account, message, attachments)
        return ReplyResult(lastTimestamp)
    }

    private suspend fun replyStream(account: ChannelAccount, message: IncomingMessage, sessionId: String, startCursor: Long): ReplyResult {
        val isOwner = BridgeSenderPolicy.isOwner(account, config.allowList, message.userId)
        val tracker = BridgeStreamTracker(includeReasoning = isOwner, includeToolArgs = isOwner)
        val initial = awaitRunStart(sessionId)
        if (initial?.running == true) {
            // 尊重用户配置：默认 2500、合法范围 1000-10000，见 BridgeConfig.sanitized。
            // 此前钳到 800-1500 使配置恒被压到 1500，进度刷新比用户设定更频、更耗电。
            val interval = config.streamIntervalMs.coerceIn(1000, 10000).toLong()
            while (true) {
                delay(interval)
                flushStreamProgress(account, message, sessionId, startCursor, tracker)
                if (runStateStore.snapshot(sessionId)?.running != true) break
            }
        }
        flushStreamProgress(account, message, sessionId, startCursor, tracker)
        val finalMessages = listMessagesAfter(sessionId, startCursor)
        val outcome = currentOutcome(sessionId)
        val attachments = collectRunAttachments(finalMessages)
        when {
            outcome.status == "error" || !outcome.error.isNullOrBlank() -> {
                val failure = if (tracker.sentAnything) {
                    streamFailureText(outcome)
                } else {
                    errorReplyText(finalMessages, outcome, BridgeSenderPolicy.isOwner(account, config.allowList, message.userId))
                }
                sendStreamingText(account, message, failure, isFinal = attachments.isEmpty())
            }
            outcome.status == "cancelled" -> {
                sendStreamingText(account, message, "本轮已停止", isFinal = attachments.isEmpty())
            }
            !tracker.sentAnything -> {
                val collected = collectWithRetry(sessionId, startCursor)
                val messagesForReply = collected.first.ifEmpty { finalMessages }
                val update = tracker.collect(messagesForReply, runStateStore.liveSnapshot(sessionId))
                if (update != null) {
                    sendStreamingText(account, message, update, isFinal = attachments.isEmpty())
                } else {
                    val text = collectAssistantText(messagesForReply)
                    val trace = collectTrace(messagesForReply, BridgeSenderPolicy.isOwner(account, config.allowList, message.userId))
                    val combined = listOf(trace, text).filter { it.isNotBlank() }.joinToString("\n\n")
                    if (combined.isNotEmpty()) {
                        sendStreamingText(account, message, combined, isFinal = attachments.isEmpty())
                    } else if (attachments.isNotEmpty()) {
                        sendStreamingText(account, message, "已发送 ${attachments.size} 个文件", isFinal = true)
                    } else {
                        sendStreamingText(account, message, "本轮没有文本输出", isFinal = true)
                    }
                }
            }
            !tracker.sentAssistantText -> {
                // 最后一条助手消息可能晚于 running=false 落库，补一次读取避免只有思考/工具没有最终结论。
                val collected = collectWithRetry(sessionId, startCursor)
                val messagesForReply = collected.first.ifEmpty { finalMessages }
                val update = tracker.collect(messagesForReply, null)
                if (update != null) {
                    sendStreamingText(account, message, update, isFinal = attachments.isEmpty())
                }
            }
        }
        if (attachments.isNotEmpty()) sendRunAttachments(account, message, attachments)
        val lastTimestamp = finalMessages.maxOfOrNull { it.timestamp } ?: 0L
        return ReplyResult(lastTimestamp)
    }

    private suspend fun flushStreamProgress(
        account: ChannelAccount,
        message: IncomingMessage,
        sessionId: String,
        startCursor: Long,
        tracker: BridgeStreamTracker
    ) {
        val messages = listMessagesAfter(sessionId, startCursor)
        val live = runStateStore.liveSnapshot(sessionId)
        val update = tracker.collect(messages, live) ?: return
        sendStreamingText(account, message, update, isFinal = false)
    }

    private suspend fun sendStreamingText(
        account: ChannelAccount,
        message: IncomingMessage,
        text: String,
        isFinal: Boolean
    ) {
        val plain = toPlainText(text)
        if (plain.isBlank()) return
        val chunks = splitForIm(plain, config.maxChunkChars)
        chunks.forEachIndexed { index, chunk ->
            sendStreamPlain(account, message, chunk, isFinal && index == chunks.lastIndex)
        }
    }

    /** STREAM 模式发送：QQ 被动回复额度保留最后一条用于最终结论，其余额度耗尽后尝试主动发送。 */
    private suspend fun sendStreamPlain(
        account: ChannelAccount,
        message: IncomingMessage,
        text: String,
        isFinal: Boolean
    ): Boolean {
        if (account.kind == ChannelKind.WEIXIN || account.kind == ChannelKind.WECOM || account.kind == ChannelKind.TELEGRAM || account.kind == ChannelKind.DISCORD || account.kind == ChannelKind.SLACK || account.kind == ChannelKind.DINGTALK || account.kind == ChannelKind.WECOMBOT || account.kind == ChannelKind.MATRIX || account.kind == ChannelKind.FEISHU || account.kind == ChannelKind.WHATSAPP) {
            val channel = weixinChannels[account.id] ?: wecomChannels[account.id] ?: telegramChannels[account.id] ?: discordChannels[account.id] ?: slackChannels[account.id] ?: dingTalkChannels[account.id] ?: wecomBotChannels[account.id] ?: matrixChannels[account.id] ?: feishuChannels[account.id] ?: whatsappChannels[account.id]
                ?: throw IOException("${account.label} 通道未连接")
            when (channel) {
                is WecomChannel -> channel.sendText(message.userId, text)
                is WeixinChannel -> channel.sendText(message.userId, text)
                is TelegramChannel -> channel.sendText(message.userId, text)
                is DiscordChannel -> channel.sendText(message.userId, text)
                is SlackChannel -> channel.sendText(message.userId, text)
                is DingTalkChannel -> channel.sendText(message.userId, text)
                is WecomBotChannel -> channel.sendText(message.userId, text)
                is MatrixChannel -> channel.sendText(message.userId, text)
                is FeishuChannel -> channel.sendText(message.userId, text)
                is WhatsAppCloudChannel -> channel.sendText(message.userId, text)
                else -> throw IOException("${account.label} 通道类型不支持")
            }
            return true
        }
        val channel = qqChannels[account.id] ?: throw IOException("${account.label} 通道未连接")
        val msgId = message.messageId?.takeIf { it.isNotBlank() }
        if (msgId != null) {
            val key = "${account.id}\u0000$msgId"
            if (replyCountByMsg.size > 200) replyCountByMsg.clear()
            val used = replyCountByMsg[key] ?: 0
            val passiveLimit = if (isFinal) 4 else 3
            if (used < passiveLimit) {
                val body = if (isFinal && used == 3) {
                    "$text\n\n（已达单条消息的回复上限，如需继续请再发一条消息）"
                } else {
                    text
                }
                replyCountByMsg[key] = used + 1
                channel.sendText(message.userId, body, msgId)
                return true
            }
        }
        return runCatching { channel.sendText(message.userId, text) }
            .onFailure {
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "桥接流式主动发送失败", it)
            }
            .isSuccess
    }

    private suspend fun sendPlain(
        account: ChannelAccount,
        message: IncomingMessage,
        text: String,
        isFinal: Boolean = false
    ) {
        val plain = toPlainText(text)
        if (plain.isBlank()) return
        if (account.kind == ChannelKind.WEIXIN || account.kind == ChannelKind.WECOM || account.kind == ChannelKind.TELEGRAM || account.kind == ChannelKind.DISCORD || account.kind == ChannelKind.SLACK || account.kind == ChannelKind.DINGTALK || account.kind == ChannelKind.WECOMBOT || account.kind == ChannelKind.MATRIX || account.kind == ChannelKind.FEISHU || account.kind == ChannelKind.WHATSAPP) {
            val channel = weixinChannels[account.id] ?: wecomChannels[account.id] ?: telegramChannels[account.id] ?: discordChannels[account.id] ?: slackChannels[account.id] ?: dingTalkChannels[account.id] ?: wecomBotChannels[account.id] ?: matrixChannels[account.id] ?: feishuChannels[account.id] ?: whatsappChannels[account.id]
                ?: throw IOException("${account.label} 通道未连接")
            when (channel) {
                is WecomChannel -> channel.sendText(message.userId, plain)
                is WeixinChannel -> channel.sendText(message.userId, plain)
                is TelegramChannel -> channel.sendText(message.userId, plain)
                is DiscordChannel -> channel.sendText(message.userId, plain)
                is SlackChannel -> channel.sendText(message.userId, plain)
                is DingTalkChannel -> channel.sendText(message.userId, plain)
                is WecomBotChannel -> channel.sendText(message.userId, plain)
                is MatrixChannel -> channel.sendText(message.userId, plain)
                is FeishuChannel -> channel.sendText(message.userId, plain)
                is WhatsAppCloudChannel -> channel.sendText(message.userId, plain)
                else -> throw IOException("${account.label} 通道类型不支持")
            }
            return
        }
        val channel = qqChannels[account.id] ?: throw IOException("${account.label} 通道未连接")
        val msgId = message.messageId
        if (msgId.isNullOrBlank()) {
            channel.sendText(message.userId, plain)
            return
        }
        val key = "${account.id}\u0000$msgId"
        if (replyCountByMsg.size > 200) replyCountByMsg.clear()
        val used = replyCountByMsg[key] ?: 0
        val limit = if (isFinal) 4 else 3
        if (used >= limit) {
            if (!isFinal) return
            throw IOException("本次回复条数已达平台上限，请重新发一条消息继续")
        }
        val isLast = used == 3
        val body = if (isLast) "$plain\n\n（已达单条消息的回复上限，如需继续请再发一条消息）" else plain
        replyCountByMsg[key] = used + 1
        channel.sendText(message.userId, body, msgId)
    }

    // ── 指令处理 ──────────────────────────────────────────────────────────

    private suspend fun handleCommand(
        account: ChannelAccount,
        message: IncomingMessage,
        peerId: String,
        raw: String
    ): Boolean {
        // /answer1:自定义内容 这类序号紧贴指令的写法先归一，否则会被当未知指令进待发送队列。
        val answerArg = AnswerCommandParser.extractArg(raw)
        val parts = raw.trim().split(Regex("\\s+"), limit = 2)
        val command = parts[0]
        val arg = answerArg ?: parts.getOrNull(1)?.trim().orEmpty()
        val name = if (answerArg != null) "/answer" else COMMAND_ALIASES[command.lowercase()] ?: command.lowercase()
        // 管理命令（审批/取文件/绑定/切模式及未知斜杠命令如 /auto）只认所有者；
        // allowAll 只放行普通聊天，不授予管理权限。
        if (BridgeSenderPolicy.isManagementCommand(name) &&
            !BridgeSenderPolicy.isOwner(account, config.allowList, message.userId)
        ) {
            sendPlain(account, message, "该指令仅限所有者使用。")
            return true
        }
        when (name) {
            "/help" -> { sendPlain(account, message, HELP); return true }
            "/new" -> {
                val title = arg.ifBlank {
                    "${account.label} 会话 ${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date())}"
                }.take(60)
                // 覆盖绑定前先记下旧会话：/new 只新建并切换绑定，绝不删除或清空旧会话；
                // 回复里明说旧会话保留与切回方法，避免用户以为原来的被清掉。
                val previous = resolveBinding(account, peerId)
                val previousTitle = previous?.let { prev ->
                    if (isGroupTarget(prev.sessionId)) prev.title
                    else chatSessionRepository.getById(prev.sessionId)?.title ?: prev.title
                }?.takeIf { it.isNotBlank() }
                val sessionId = createSession(title, AgentMode.BUILD)
                val keptNote = if (previous != null && previous.sessionId != sessionId) {
                    "\n旧会话「${previousTitle ?: previous.sessionId}」已保留、没有清空，发 /list 再用 /use <序号> 可切回。"
                } else ""
                if (account.sessionId.isNotBlank()) {
                    config = store.updateConfig { current ->
                        current.copy(accounts = current.accounts.map {
                            if (it.id == account.id) it.copy(sessionId = sessionId, sessionTitle = title) else it
                        })
                    }
                    sendPlain(account, message, "已新建会话「$title」，并把「${account.label}」固定到它。$keptNote")
                } else {
                    store.saveBinding(PeerBinding(peerId, sessionId, System.currentTimeMillis(), title))
                    sendPlain(account, message, "已新建并绑定会话「$title」。$keptNote")
                }
                publish()
                return true
            }
            "/list" -> {
                val targets = loadBindTargets(20)
                lastListSnapshot[peerId] = targets
                if (targets.isEmpty()) {
                    sendPlain(account, message, "当前工作区还没有会话或群聊，直接发消息会自动新建一个会话。")
                    return true
                }
                val currentId = resolveBinding(account, peerId)?.sessionId
                val lines = targets.mapIndexed { index, target ->
                    val owner = target.occupiedBy.takeIf { it.isNotBlank() }?.let { "（已被「$it」占用）" } ?: ""
                    val current = if (target.id == currentId) "（当前绑定）" else ""
                    "${index + 1}. ${target.title}$current$owner"
                }
                sendPlain(account, message, (listOf("当前工作区的会话与群聊：") + lines + listOf("", "用 /use <序号> 绑定；/bind <序号> 把这个账号固定到某个会话或群聊。")).joinToString("\n"))
                return true
            }
            "/use" -> {
                val index = arg.toIntOrNull()
                if (index == null || index < 1) {
                    sendPlain(account, message, "用法：/use <序号>，序号来自 /list")
                    return true
                }
                // 按 /list 快照序号解析（无快照才现查），防序号漂移绑错会话；
                // /list 只展示 20 个，序号范围与展示一致。
                val targets = lastListSnapshot[peerId] ?: loadBindTargets(20)
                val target = targets.getOrNull(index - 1)
                if (target == null) {
                    sendPlain(account, message, "序号超出范围，当前共 ${targets.size} 个目标。先发 /list 查看序号。")
                    return true
                }
                val owner = findSessionOwner(target.id, exceptPeerId = peerId, exceptAccountId = account.id)
                if (owner != null) {
                    sendPlain(account, message, "「${target.title}」已经被「$owner」占用，换一个，或先让对方 /unbind。")
                    return true
                }
                store.saveBinding(PeerBinding(peerId, target.id, System.currentTimeMillis(), target.title))
                sendPlain(account, message, "已绑定到「${target.title}」。")
                return true
            }
            "/bind" -> {
                if (arg.isBlank()) {
                    val lines = mutableListOf("账号：${account.label}（${account.externalId.ifBlank { "未绑定凭证" }}）")
                    if (account.sessionId.isNotBlank()) {
                        val fixedLabel = if (isGroupTarget(account.sessionId)) "固定群聊" else "固定会话"
                        lines += "$fixedLabel：${account.sessionTitle.ifBlank { account.sessionId }}"
                        lines += "这个账号收到的所有消息都进这个${if (isGroupTarget(account.sessionId)) "群聊" else "会话"}。用 /bind off 取消。"
                    } else {
                        lines += "固定会话：未设置（按联系人各自建会话）"
                        lines += "用 /bind <序号> 把账号固定到 /list 里的某个会话或群聊。"
                    }
                    sendPlain(account, message, lines.joinToString("\n"))
                    return true
                }
                if (arg.equals("off", true) || arg == "取消" || arg == "解绑") {
                    config = store.updateConfig { current ->
                        current.copy(accounts = current.accounts.map {
                            if (it.id == account.id) it.copy(sessionId = "", sessionTitle = "") else it
                        })
                    }
                    publish()
                    sendPlain(account, message, "已取消「${account.label}」的固定会话，改回按联系人各自建会话。")
                    return true
                }
                val index = arg.toIntOrNull()
                if (index == null || index < 1) {
                    sendPlain(account, message, "用法：/bind <序号> 固定到某个会话，/bind off 取消，/bind 查看当前状态。")
                    return true
                }
                val targets = lastListSnapshot[peerId] ?: loadBindTargets(20)
                val target = targets.getOrNull(index - 1)
                if (target == null) {
                    sendPlain(account, message, "序号超出范围，当前共 ${targets.size} 个目标。先发 /list 查看序号。")
                    return true
                }
                val owner = findSessionOwner(target.id, exceptAccountId = account.id)
                if (owner != null) {
                    sendPlain(account, message, "「${target.title}」已经被「$owner」占用，换一个。")
                    return true
                }
                config = store.updateConfig { current ->
                    current.copy(accounts = current.accounts.map {
                        if (it.id == account.id) it.copy(sessionId = target.id, sessionTitle = target.title) else it
                    })
                }
                store.removeBindingsByAccount(account.id)
                publish()
                sendPlain(account, message, "已把「${account.label}」固定到「${target.title}」，此后这个号收到的消息都进它。")
                return true
            }
            "/unbind" -> {
                if (account.sessionId.isNotBlank()) {
                    config = store.updateConfig { current ->
                        current.copy(accounts = current.accounts.map {
                            if (it.id == account.id) it.copy(sessionId = "", sessionTitle = "") else it
                        })
                    }
                    store.removeBinding(peerId)
                    publish()
                    sendPlain(account, message, "已解除这个账号的固定会话，下次发消息会新建会话。")
                } else {
                    store.removeBinding(peerId)
                    sendPlain(account, message, "已解除绑定，下次发消息会新建会话。")
                }
                return true
            }
            "/send" -> {
                if (arg.isBlank()) {
                    sendPlain(account, message, "用法：/send <工作区相对路径>，例如 /send dist/app.apk")
                    return true
                }
                val result = sendFileToPeer(account, message, arg.trim())
                if (!result.first) sendPlain(account, message, "发送失败：${result.second}")
                return true
            }
            "/announce" -> {
                val group = boundGroup(account, peerId, message) ?: return true
                if (arg.isBlank()) {
                    val body = group.announcement.trim().ifBlank { "当前群聊没有群公告。" }
                    sendGroupReply(
                        account, message,
                        listOf("群公告：", body, "", "用法：/announce <内容> 发布或修改，/announce clear 清空。").joinToString("\n")
                    )
                    return true
                }
                val clear = arg.equals("clear", true) || arg == "清空" || arg == "删除" || arg == "取消"
                val value = if (clear) "" else arg.take(4000)
                groupChatCoordinator.get().updateAnnouncement(
                    groupId = group.id,
                    announcement = value,
                    onMessage = { groupMessage -> sendGroupMessage(account, message, groupMessage) }
                )
                return true
            }
            "/files" -> {
                val group = boundGroup(account, peerId, message) ?: return true
                val lines = mutableListOf("群文件（${group.files.size}）：")
                if (group.files.isEmpty()) {
                    lines += "暂无群文件，直接发送文件到本聊天即可上传。"
                } else {
                    group.files.take(30).forEachIndexed { index, file ->
                        val uploader = file.uploadedBy.trim().takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                        val time = formatGroupTime(file.uploadedAt).takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                        lines += "${index + 1}. ${file.name}（${formatGroupFileSize(file.size)}$uploader$time）"
                    }
                    if (group.files.size > 30) lines += "… 其余 ${group.files.size - 30} 个文件已省略"
                }
                lines += ""
                lines += "用法：/file <序号> 发送文件，/rmfile <序号> 删除文件。"
                sendGroupReply(account, message, lines.joinToString("\n"))
                return true
            }
            "/file" -> {
                val group = boundGroup(account, peerId, message) ?: return true
                val index = arg.toIntOrNull()
                if (index == null || index < 1) {
                    sendPlain(account, message, "用法：/file <序号>，序号来自 /files")
                    return true
                }
                val file = group.files.getOrNull(index - 1)
                if (file == null) {
                    sendPlain(account, message, "序号超出范围，当前共 ${group.files.size} 个群文件。")
                    return true
                }
                val result = sendAttachmentToPeer(
                    account = account,
                    message = message,
                    rawPath = file.containerPath,
                    displayName = file.name,
                    mimeType = file.mimeType.takeIf { it.isNotBlank() },
                    fallbackLocalPath = file.path
                )
                if (!result.first) sendPlain(account, message, "发送失败：${result.second.take(200)}")
                return true
            }
            "/rmfile" -> {
                val group = boundGroup(account, peerId, message) ?: return true
                val index = arg.toIntOrNull()
                if (index == null || index < 1) {
                    sendPlain(account, message, "用法：/rmfile <序号>，序号来自 /files")
                    return true
                }
                val file = group.files.getOrNull(index - 1)
                if (file == null) {
                    sendPlain(account, message, "序号超出范围，当前共 ${group.files.size} 个群文件。")
                    return true
                }
                groupChatRepository.removeFile(group.id, file.id)
                sendPlain(account, message, "已删除群文件：${file.name}")
                return true
            }
            "/plan", "/build" -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "当前没有绑定会话，直接发消息会自动新建。")
                    return true
                }
                if (isGroupTarget(binding.sessionId)) {
                    sendPlain(account, message, "当前绑定的是群聊，此指令仅支持普通会话。")
                    return true
                }
                val sent = sendUserMessage(binding.sessionId, if (name == "/plan") "/plan" else "/build")
                sendPlain(
                    account, message,
                    if (sent.first) {
                        if (name == "/plan") "已切到 PLAN 模式：只出方案，不动文件。" else "已切到 BUILD 模式：可以改文件和跑命令。"
                    } else "切换失败：${sent.second}"
                )
                return true
            }
            "/compress" -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "当前没有绑定会话，直接发消息会自动新建。")
                    return true
                }
                if (isGroupTarget(binding.sessionId)) {
                    sendPlain(account, message, "当前绑定的是群聊，此指令仅支持普通会话。")
                    return true
                }
                val sent = sendUserMessage(binding.sessionId, "/compress")
                sendPlain(account, message, if (sent.first) "已请求压缩当前会话上下文，稍等片刻。" else "压缩请求失败：${sent.second}")
                return true
            }
            "/stop" -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "当前没有绑定会话。")
                    return true
                }
                if (isGroupTarget(binding.sessionId)) {
                    val groupId = groupIdFromTarget(binding.sessionId)
                    val job = groupRunJobs[groupId]
                    if (job != null && job.isActive) {
                        job.cancel()
                        groupRunJobs.remove(groupId)
                        sendPlain(account, message, "已请求停止群聊当前回复。")
                    } else {
                        sendPlain(account, message, "群聊当前没有正在执行的回复。")
                    }
                    return true
                }
                val accepted = requestBus.isAttached && requestBus.submit(AgentChatRequest.Stop(binding.sessionId))
                sendPlain(account, message, if (accepted) "已请求停止本轮执行。" else "停止请求未被接受，可能本轮已结束。")
                return true
            }
            "/status" -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "当前没有绑定会话，直接发消息会自动新建。")
                    return true
                }
                if (isGroupTarget(binding.sessionId)) {
                    groupChatRepository.ensureLoaded()
                    val group = groupChatRepository.snapshot.value.groups
                        .firstOrNull { it.id == groupIdFromTarget(binding.sessionId) }
                    if (group == null) {
                        sendPlain(account, message, "绑定的群聊不存在，可能已被删除。")
                        return true
                    }
                    val snap = groupChatRepository.snapshot.value
                    val members = group.memberIds.mapNotNull { id -> snap.agents.firstOrNull { it.id == id }?.name }
                    val commander = snap.agents.firstOrNull { it.id == group.commanderId }?.name.orEmpty()
                    val mode = config.replyMode
                    val announcement = group.announcement.trim().let { text ->
                        when {
                            text.isEmpty() -> "无"
                            text.length > 200 -> text.take(200) + "…"
                            else -> text
                        }
                    }
                    val running = groupRunJobs[group.id]?.isActive == true
                    val lines = listOf(
                        "群聊：${group.name}",
                        "状态：${if (running) "执行中" else "空闲"}",
                        "成员：${members.joinToString("、").ifEmpty { "无" }}",
                        "指挥官：${commander.ifBlank { "未指定" }}",
                        "群公告：$announcement",
                        "群文件：${group.files.size} 个",
                        "",
                        "回复模式：QQ=${mode.qq.name.lowercase()}，微信=${mode.weixin.name.lowercase()}"
                    )
                    sendPlain(account, message, lines.joinToString("\n"))
                    return true
                }
                val state = runStateStore.snapshot(binding.sessionId)
                val messages = listMessagesAfter(binding.sessionId, 0L)
                var startIndex = 0
                for (i in messages.indices.reversed()) {
                    if (messages[i].role == MessageRole.USER) {
                        startIndex = i
                        break
                    }
                }
                val round = messages.drop(startIndex)
                val tools = round.filter { it.role == MessageRole.TOOL && !it.toolName.isNullOrBlank() }
                    .map { "${it.toolName}${if (it.isError) "（失败）" else ""}" }
                val latest = round.lastOrNull { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }?.content?.trim().orEmpty()
                val lines = mutableListOf(
                    "会话：${binding.title ?: binding.sessionId}",
                    "状态：${if (state?.running == true) "执行中（${state.status}）" else "空闲"}"
                )
                if (tools.isNotEmpty()) {
                    lines += "已调用工具：${tools.takeLast(6).joinToString(" → ")}"
                    val errors = round.count { it.role == MessageRole.TOOL && it.isError }
                    if (errors > 0) lines += "其中失败 $errors 次"
                }
                if (latest.isNotEmpty()) lines += listOf("", "最近输出：", if (latest.length > 300) latest.take(300) + "…" else latest)
                askUserQuestionManager.pendingQuestion.value?.takeIf { it.sessionId == binding.sessionId }?.let {
                    lines += listOf("", "待处理：AI 正在等你回答问题（用 /answer 回复）")
                }
                planApprovalManager.pendingForSession(binding.sessionId)?.let {
                    lines += listOf("", "待处理：有一个执行计划等待批准（/approve 或 /refine）")
                }
                val mode = config.replyMode
                lines += listOf("", "回复模式：QQ=${mode.qq.name.lowercase()}，微信=${mode.weixin.name.lowercase()}")
                toolPermissionManager.pendingForSession(binding.sessionId)?.let {
                    lines += listOf(
                        "",
                        "待审批工具：${it.toolName} — ${redactBridgeText(it.summary)}" +
                            if (it.requiresInAppConfirmation) {
                                "（敏感变更，须在 App 内查看详情确认；可回复 /deny 拒绝）"
                            } else {
                                "（回复 /allow 或 /deny）"
                            }
                    )
                    if (it.details.isNotBlank()) {
                        lines += redactBridgeText(it.details).take(1200)
                    }
                }
                sendPlain(account, message, lines.joinToString("\n"))
                return true
            }
            "/answer" -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "当前没有绑定会话。")
                    return true
                }
                val pending = askUserQuestionManager.pendingQuestion.value?.takeIf { it.sessionId == binding.sessionId }
                if (pending == null) {
                    sendPlain(account, message, "现在没有待回答的问题。")
                    return true
                }
                val parsed = AnswerCommandParser.parseAnswers(arg, pending.questions)
                if (parsed.second != null) {
                    sendPlain(account, message, parsed.second!!)
                    return true
                }
                askUserQuestionManager.resolve(pending.id, UserQuestionAnswer(parsed.first))
                sendPlain(account, message, "已提交回答，AI 继续执行。")
                return true
            }
            "/approve", "/refine" -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "当前没有绑定会话。")
                    return true
                }
                val pending = planApprovalManager.pendingForSession(binding.sessionId)
                if (pending == null) {
                    sendPlain(account, message, "现在没有待批准的计划。")
                    return true
                }
                // 强确认计划（全文超桥接展示上限/批准后恢复 AUTO）桥接不得批准。
                if (name == "/approve" && pending.requiresInAppConfirmation()) {
                    sendPlain(
                        account, message,
                        "这份计划须在 App 内查看完整内容后确认，桥接不能批准；可回复 /refine 继续调整。"
                    )
                    return true
                }
                val choice = if (name == "/approve") PlanApprovalChoice.APPROVE else PlanApprovalChoice.REFINE
                planApprovalManager.resolve(pending.id, choice)
                sendPlain(account, message, if (choice == PlanApprovalChoice.APPROVE) "已批准计划，开始执行。" else "已要求继续调整计划。")
                return true
            }
            "/allow", "/deny" -> {
                // 本会话至多一个待审批（工作流串行）：序号只认空或 1，
                // /allow 2 之类不得误批到当前这条或跨会话审批。
                if (arg.isNotBlank() && arg != "1") {
                    sendPlain(account, message, "当前会话只有一个待审批请求，直接回复 $name 即可。")
                    return true
                }
                val binding = resolveBinding(account, peerId)
                // 只处理本 peer 绑定会话的审批，禁止回退全局待审批（防陌生人批准本地会话工具）。
                val pending = binding?.let { toolPermissionManager.pendingForSession(it.sessionId) }
                if (pending == null) {
                    sendPlain(account, message, "当前没有待审批的请求")
                    return true
                }
                val allow = name == "/allow"
                // 强确认详情在桥接里看不全：/allow 不得放行，只能回 App 确认（/deny 不受限）。
                if (allow && (pending.requiresInAppConfirmation || pending.details.length > 1500)) {
                    sendPlain(
                        account, message,
                        "这是敏感变更，详情须在 App 内查看后确认，桥接不能批准：${redactBridgeText(pending.summary)}"
                    )
                    return true
                }
                toolPermissionManager.resolveFromExternalChannel(pending.id, if (allow) PermissionChoice.ONCE else PermissionChoice.REJECT)
                sendPlain(account, message, "${if (allow) "已允许" else "已拒绝"}：${redactBridgeText(pending.summary)}")
                return true
            }
            "/mode" -> {
                if (arg.isBlank()) {
                    val current = when (account.kind) {
                        ChannelKind.QQ -> config.replyMode.qq
                        ChannelKind.WEIXIN -> config.replyMode.weixin
                        ChannelKind.WECOM -> config.replyMode.wecom
                        ChannelKind.TELEGRAM -> config.replyMode.telegram
                        ChannelKind.DISCORD -> config.replyMode.discord
                        ChannelKind.SLACK -> config.replyMode.slack
                        ChannelKind.DINGTALK -> config.replyMode.dingtalk
                        ChannelKind.WECOMBOT -> config.replyMode.wecombots
                        ChannelKind.MATRIX -> config.replyMode.matrix
                        ChannelKind.FEISHU -> config.replyMode.feishu
                        ChannelKind.WHATSAPP -> config.replyMode.whatsapp
                    }
                    sendPlain(account, message, "当前回复模式：${current.name.lowercase()}\n用 /mode complete、/mode stream 或 /mode summary 切换。")
                    return true
                }
                val next = when (arg.lowercase()) {
                    "complete" -> ReplyMode.COMPLETE
                    "stream" -> ReplyMode.STREAM
                    "summary" -> ReplyMode.SUMMARY
                    else -> null
                }
                if (next == null) {
                    sendPlain(account, message, "只支持 complete、stream 或 summary。")
                    return true
                }
                config = store.updateConfig { current ->
                    val modes = when (account.kind) {
                        ChannelKind.QQ -> current.replyMode.copy(qq = next)
                        ChannelKind.WEIXIN -> current.replyMode.copy(weixin = next)
                        ChannelKind.WECOM -> current.replyMode.copy(wecom = next)
                        ChannelKind.TELEGRAM -> current.replyMode.copy(telegram = next)
                        ChannelKind.DISCORD -> current.replyMode.copy(discord = next)
                        ChannelKind.SLACK -> current.replyMode.copy(slack = next)
                        ChannelKind.DINGTALK -> current.replyMode.copy(dingtalk = next)
                        ChannelKind.WECOMBOT -> current.replyMode.copy(wecombots = next)
                        ChannelKind.MATRIX -> current.replyMode.copy(matrix = next)
                        ChannelKind.FEISHU -> current.replyMode.copy(feishu = next)
                        ChannelKind.WHATSAPP -> current.replyMode.copy(whatsapp = next)
                    }
                    current.copy(replyMode = modes)
                }
                publish()
                sendPlain(account, message, "当前通道的回复模式已切换为 ${next.name.lowercase()}。")
                return true
            }
            else -> {
                val binding = resolveBinding(account, peerId)
                if (binding == null) {
                    sendPlain(account, message, "未知指令 $command。先发条消息建立会话，或发 /help 查看桥接用法。")
                    return true
                }
                val sent = sendUserMessage(binding.sessionId, raw)
                if (!sent.first) sendPlain(account, message, "指令发送失败：${sent.second}")
                return true
            }
        }
    }

    private suspend fun sendFileToPeer(account: ChannelAccount, message: IncomingMessage, rawPath: String): Pair<Boolean, String> {
        val raw = rawPath.trim()
        if (raw.isBlank()) return false to "路径为空"
        val target = when {
            raw.startsWith("~/") || raw.startsWith("/") -> raw
            else -> "~/workspace/${raw.removePrefix("./").trimStart('/')}"
        }
        val name = target.substringAfterLast('/').ifBlank { raw.substringAfterLast('/') }
        return sendAttachmentToPeer(account, message, target, name, null, null)
    }

    /** 桥接消息触发的本轮产出文件（sendFile / generateImage 等附件）自动回传到原聊天对端。 */
    private suspend fun sendRunAttachments(
        account: ChannelAccount,
        message: IncomingMessage,
        attachments: List<AgentAttachment>
    ): Int {
        var sent = 0
        for (attachment in attachments) {
            val name = attachment.fileName.trim().ifBlank { attachment.containerPath.substringAfterLast('/') }
            val result = sendAttachmentToPeer(
                account = account,
                message = message,
                rawPath = attachment.containerPath.trim(),
                displayName = name,
                mimeType = attachment.mimeType,
                fallbackLocalPath = attachment.localPath.trim().ifBlank { null }
            )
            if (result.first) {
                sent++
            } else {
                runCatching {
                    sendPlain(account, message, "文件「$name」发送失败：${result.second.take(200)}")
                }.onFailure {
                    if (it is CancellationException) throw it
                    FileLogger.w(TAG, "发送桥接文件失败提示失败", it)
                }
            }
        }
        return sent
    }

    /** 桥接回传可发送的容器路径：工作区内或群文件目录，且不含敏感文件名。 */
    private fun isBridgeSendableContainerPath(raw: String): Boolean {
        var path = raw.trim().replace('\\', '/')
        path = when {
            path.startsWith("~/") -> "/root/" + path.removePrefix("~/")
            path == "~" -> "/root"
            else -> path
        }
        val parts = ArrayDeque<String>()
        for (part in path.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast() else return false
                else -> parts.addLast(part)
            }
        }
        val normalized = "/" + parts.joinToString("/")
        val inWorkspace = normalized.startsWith("/root/workspace/")
        val inGroupFiles = normalized.startsWith("/root/.hulicode/group_chat_files/")
        if (!inWorkspace && !inGroupFiles) return false
        val name = parts.lastOrNull()?.lowercase().orEmpty()
        if (name == ".env" || name.startsWith(".env.") || name == "permissions.json" ||
            name.startsWith("id_rsa") || name.startsWith("id_ed25519") ||
            name.endsWith(".pem") || name.endsWith(".key") || name.contains("credential")
        ) {
            return false
        }
        return parts.none { it == ".ssh" || it == ".gnupg" }
    }

    private suspend fun sendAttachmentToPeer(
        account: ChannelAccount,
        message: IncomingMessage,
        rawPath: String,
        displayName: String,
        mimeType: String?,
        fallbackLocalPath: String?
    ): Pair<Boolean, String> {
        return try {
            val path = rawPath.trim()
            if (path.isBlank() && fallbackLocalPath.isNullOrBlank()) return false to "路径为空"
            val maxBytes = if (account.kind == ChannelKind.WEIXIN) 100L * 1024 * 1024 else 200L * 1024 * 1024
            val containerPath = when {
                path.startsWith("~/") || path.startsWith("/") -> path
                path.isBlank() -> ""
                else -> "~/workspace/${path.removePrefix("./").trimStart('/')}"
            }
            // 回传文件只允许工作区内与群文件目录：本轮产出附件是模型可控的，
            // 若放行 ~/、/ 等任意路径，非所有者（allowAll）驱动的会话可借 sendFile
            // 把 ~/.ssh、凭据等任意文件自动外发到聊天对端。fallback 本地路径同理收窄
            // （只认群文件目录与工作区宿主路径，见下方校验）。
            if (containerPath.isNotBlank() && !isBridgeSendableContainerPath(containerPath)) {
                return false to "只能发送工作区内的文件"
            }
            // 符号链接逃逸：词法在工作区内、canonical 落到 ~/.ssh 等外部时拒绝回传
            // （工作区内预置 link→~/.ssh 后 sendFile link/id_rsa 曾可外发）。
            if (containerPath.isNotBlank()) {
                val canonicalInside = runCatching {
                    val backend = fileAccessProvider.backendFor(containerPath)
                    val resolved = backend.resolvePath(containerPath).replace('\\', '/')
                    val workspaceRoot = backend.resolvePath("~/workspace").replace('\\', '/').trimEnd('/')
                    val groupRoot = backend.resolvePath("~/.hulicode/group_chat_files")
                        .replace('\\', '/').trimEnd('/')
                    resolved.startsWith("$workspaceRoot/") || resolved.startsWith("$groupRoot/")
                }.getOrDefault(false)
                if (!canonicalInside) return false to "只能发送工作区内的文件"
            }
            val containerReadable = containerPath.isNotBlank() && runCatching {
                fileAccessProvider.exists(containerPath) && fileAccessProvider.isFile(containerPath)
            }.getOrDefault(false)
            val bytes: ByteArray
            if (containerReadable) {
                val size = fileAccessProvider.fileSize(containerPath)
                if (size > maxBytes) return false to "文件超过 ${maxBytes / 1024 / 1024} MB"
                // 有界读：检查大小与读取之间文件被换大时不整读进内存（TOCTOU/OOM）。
                bytes = fileAccessProvider.readBytes(containerPath, maxBytes)
                if (bytes.size > maxBytes) return false to "文件超过 ${maxBytes / 1024 / 1024} MB"
            } else {
                // 无 fallback 时不再按宿主绝对路径直读（那等于任意文件外发通道）。
                val local = fallbackLocalPath?.let(::File)
                    ?: return false to "读不到这个文件，检查路径是否正确（相对工作区）"
                val canonical = runCatching { local.canonicalPath }.getOrDefault("")
                val groupRoot = runCatching {
                    groupChatRepository.groupFilesRoot().canonicalPath
                }.getOrDefault("")
                val workspaceRoot = workspaceRepository.currentPath()
                val inGroup = groupRoot.isNotBlank() &&
                    (canonical == groupRoot || canonical.startsWith("$groupRoot/"))
                val inWorkspace = workspaceRoot.isNotBlank() &&
                    (canonical == workspaceRoot || canonical.startsWith("${workspaceRoot.trimEnd('/')}/"))
                if (!inGroup && !inWorkspace) return false to "只能发送工作区内的文件"
                val sensitiveName = local.name.lowercase().let { n ->
                    n == ".env" || n.startsWith(".env.") || n == "permissions.json" ||
                    n.startsWith("id_rsa") || n.startsWith("id_ed25519") ||
                    n.endsWith(".pem") || n.endsWith(".key") || n.contains("credential")
                }
                if (sensitiveName || canonical.split('/').any { it == ".ssh" || it == ".gnupg" }) {
                    return false to "只能发送工作区内的文件"
                }
                if (!local.isFile || java.nio.file.Files.isSymbolicLink(local.toPath())) return false to "读不到这个文件，检查路径是否正确（相对工作区）"
                if (local.length() > maxBytes) return false to "文件超过 ${maxBytes / 1024 / 1024} MB"
                bytes = java.nio.file.Files.newInputStream(local.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) return false to "文件超过 ${maxBytes / 1024 / 1024} MB"
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
                if (local.canonicalPath != canonical) return false to "只能发送工作区内的文件"
            }
            val name = displayName.trim().ifBlank {
                (containerPath.ifBlank { path }).substringAfterLast('/').ifBlank { "file" }
            }
            val kind = attachmentKindFor(name, mimeType)
            if (account.kind == ChannelKind.WEIXIN) {
                val channel = weixinChannels[account.id] ?: return false to "通道未连接"
                channel.sendMedia(message.userId, name, bytes, kind)
            } else if (account.kind == ChannelKind.WECOM) {
                val channel = wecomChannels[account.id] ?: return false to "企业微信通道未连接"
                channel.sendMedia(message.userId, name, bytes, kind)
            } else if (account.kind == ChannelKind.TELEGRAM) {
                val channel = telegramChannels[account.id] ?: return false to "Telegram 通道未连接"
                channel.sendMedia(message.userId, name, bytes, kind)
            } else if (account.kind == ChannelKind.DISCORD) {
                val channel = discordChannels[account.id] ?: return false to "Discord 通道未连接"
                channel.sendMedia(message.userId, name, bytes, kind)
            } else {
                val channel = qqChannels[account.id] ?: return false to "通道未连接"
                val msgId = message.messageId?.takeIf { it.isNotBlank() }
                if (msgId != null) {
                    if (replyCountByMsg.size > 200) replyCountByMsg.clear()
                    val key = "${account.id}\u0000$msgId"
                    val used = replyCountByMsg[key] ?: 0
                    if (used < 4) {
                        replyCountByMsg[key] = used + 1
                        channel.sendMedia(message.userId, name, bytes, kind, msgId)
                        return true to ""
                    }
                }
                // 被动回复条数已用尽时尝试主动发送（无 msg_id），避免文件被直接丢弃。
                channel.sendMedia(message.userId, name, bytes, kind, null)
            }
            true to ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "桥接附件发送失败", e)
            false to (e.message ?: "发送失败")
        }
    }

    private fun collectRunAttachments(messages: List<AgentMessageRecord>): List<AgentAttachment> {
        val seen = HashSet<String>()
        val out = mutableListOf<AgentAttachment>()
        for (record in messages) {
            if (record.role != MessageRole.TOOL && record.role != MessageRole.ASSISTANT) continue
            if (record.isCompactionMarker || record.isContextSummary) continue
            for (attachment in record.attachments) {
                if (attachment.externalSourceKey != null) continue
                val key = attachment.containerPath.ifBlank {
                    attachment.localPath.ifBlank { attachment.fileName }
                }
                if (key.isBlank() || !seen.add(key)) continue
                out.add(attachment)
                if (out.size >= MAX_BRIDGE_ATTACHMENTS) return out
            }
        }
        return out
    }

    /** 本轮深度思考与工具调用摘要；桥接回复会一并回传给用户。 */
    private fun collectTrace(
        messages: List<AgentMessageRecord>,
        includeReasoning: Boolean = true
    ): String {
        val reasoning = if (!includeReasoning) "" else messages.asSequence()
            .filter { it.role == MessageRole.ASSISTANT && !it.isCompactionMarker && !it.isContextSummary }
            .mapNotNull { it.reasoning?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .joinToString("\n\n")
        val tools = messages.asSequence()
            .filter { it.role == MessageRole.TOOL && !it.toolName.isNullOrBlank() && !it.isCompactionMarker && !it.isContextSummary }
            .map { record ->
                val name = record.toolName.orEmpty()
                val pending = record.content.startsWith(SessionUseCase.PENDING_TOOL_MARKER) ||
                    record.content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
                val status = when {
                    pending -> "执行中"
                    record.isError -> "失败"
                    else -> "完成"
                }
                val args = if (includeReasoning) record.toolArgs?.let(::bridgePreviewToolArgs) else null
                val error = if (!pending && record.isError) bridgeToolErrorPreview(record.content) else null
                val head = "· $name（$status）${if (args != null) " $args" else ""}"
                if (error != null) "$head\n  错误：$error" else head
            }
            .toList()
        val parts = buildList {
            if (reasoning.isNotBlank()) add("【深度思考】\n${truncateTrace(redactBridgeText(reasoning), 2000)}")
            if (tools.isNotEmpty()) {
                val failed = tools.filter { it.contains("（失败）") }
                val shown = if (tools.size <= 20) tools else (failed + tools.filterNot { it in failed }).take(20)
                val lines = shown.joinToString("\n")
                val more = if (tools.size > shown.size) "\n… 其余 ${tools.size - shown.size} 次调用省略" else ""
                add("【工具调用】\n$lines$more")
            }
        }
        if (parts.isEmpty()) return ""
        return truncateTrace(parts.joinToString("\n\n"), TRACE_MAX_CHARS)
    }

    private fun truncateTrace(text: String, maxChars: Int): String =
        if (text.length > maxChars) text.take(maxChars) + "\n…（内容已截断）" else text

    // ── 审批 / 提问 / 计划推送 ────────────────────────────────────────────

    /** 审批摘要回传 IM 前脱敏：命令/参数里可能含明文令牌。 */
    private fun redactBridgeText(text: String): String =
        com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
            .redactInlineSecrets(text)

    private suspend fun handleToolPending(pending: PendingToolPermission?) {
        pendingTool = pending
        publish()
        if (pending == null) return
        // 自动批准双重收窄：工具必须在只读硬上限内，且会话对端必须是所有者——
        // 非所有者驱动的会话不得借桥接自动批准任何工具。
        val peer = resolvePeerBySession(pending.sessionId)
        // rememberablePatterns 为空 = 强制逐次确认（如读工作区外/敏感路径）：桥接自动批准
        // 绝不能替用户批掉这类 ASK，否则只读工具可被用来读任意文件并回传。
        if (pending.toolName in config.autoAllowTools &&
            pending.toolName in BRIDGE_AUTO_ALLOW_CAP &&
            !pending.requiresInAppConfirmation &&
            pending.rememberablePatterns.isNotEmpty() &&
            peer != null &&
            BridgeSenderPolicy.isOwner(peer.first, config.allowList, peer.second)
        ) {
            toolPermissionManager.resolveFromExternalChannel(pending.id, PermissionChoice.ONCE)
            return
        }
        val key = "tool:${pending.id}"
        if (!notified.add(key)) return
        val text = buildList {
            add("需要你确认一次工具调用：")
            add(redactBridgeText(pending.summary))
            // 详情必须一并外发：此前只发摘要，桥接批准看不到改什么（盲批）。
            if (pending.details.isNotBlank()) {
                add("")
                add(redactBridgeText(pending.details).take(1500))
            }
            add("")
            add("工具：${pending.toolName}")
            if (pending.requiresInAppConfirmation || pending.details.length > 1500) {
                add("⚠ 敏感变更或详情过长：须在 App 内查看完整详情后确认，桥接回复 /allow 不会放行；可回复 /deny 拒绝。")
            } else {
                add("回复 /allow 允许本次，/deny 拒绝。")
            }
            add("超过 4 分钟未处理会自动交回 App 内确认。")
        }.joinToString("\n")
        if (!sendToSessionPeer(pending.sessionId, text)) notified.remove(key)
    }

    private suspend fun handleQuestionPending(question: PendingUserQuestion?) {
        pendingQuestion = question
        publish()
        if (question == null) return
        val key = "question:${question.id}"
        if (!notified.add(key)) return
        val lines = mutableListOf("AI 需要你确认一下：")
        question.questions.forEachIndexed { index, item ->
            val head = if (item.header.isNotBlank()) "【${item.header}】" else ""
            lines += listOf("", "${index + 1}. $head${item.question}")
            item.options.forEachIndexed { optIndex, opt ->
                val desc = if (opt.description.isNotBlank()) " — ${opt.description}" else ""
                lines += "   ${optIndex + 1}) ${opt.label}$desc"
            }
            if (item.multiSelect) lines += "   （可多选，用逗号分隔序号）"
        }
        lines += listOf("", "回复序号即可，例如 /answer 1；自定义回答用 /answer 1:你的内容（/answer1:你的内容 也可以）")
        if (!sendToSessionPeer(question.sessionId, lines.joinToString("\n"))) notified.remove(key)
    }

    private suspend fun handlePlanPending(plan: PlanApprovalRequest?) {
        pendingPlan = plan
        publish()
        if (plan == null) return
        val key = "plan:${plan.id}"
        if (!notified.add(key)) return
        val reason = redactBridgeText(plan.reason.trim()).ifEmpty { "（没有提供说明）" }
        // 计划完整内容一并外发；超上限或恢复 AUTO 时明示须回 App，桥接 /approve 不放行。
        val body = if (reason.length > 1200) reason.take(1200) + "…（完整内容请在 App 内查看）" else reason
        val tail = if (plan.requiresInAppConfirmation()) {
            "⚠ 须在 App 内查看完整计划后确认，桥接回复 /approve 不会放行；可回复 /refine 继续调整。"
        } else {
            "回复 /approve 批准执行，或 /refine 让它继续调整。"
        }
        val text = listOf("AI 提交了一个执行计划，等待你批准：", "", body, "", tail).joinToString("\n")
        if (!sendToSessionPeer(plan.sessionId.orEmpty(), text)) notified.remove(key)
    }

    /**
     * 会话的审批/提问接收者：只认所有者对端。固定会话可被多个通道/发送者共用，
     * 此前按 cursor 取最近绑定（或 lastSenderId），非所有者发一条消息即可让审批
     * 摘要投递到自己手里（多通道误投 + 摘要外发）。无所有者对端时不外发，
     * 交回 App 内确认。
     */
    private suspend fun resolvePeerBySession(sessionId: String): Pair<ChannelAccount, String>? {
        if (sessionId.isBlank()) return null
        val bindings = store.loadBindings().values
            .filter { it.sessionId == sessionId }
            .sortedByDescending { it.cursor }
        for (binding in bindings) {
            val parsed = parsePeerId(binding.peerId) ?: continue
            val account = if (parsed.accountId.isNotBlank()) {
                config.accounts.firstOrNull { it.id == parsed.accountId }
            } else {
                config.accounts.firstOrNull { it.kind == parsed.kind }
            } ?: continue
            if (!BridgeSenderPolicy.isOwner(account, config.allowList, parsed.userId)) continue
            return account to parsed.userId
        }
        val fixed = config.accounts.firstOrNull { it.sessionId == sessionId } ?: return null
        val lastSender = runtimeOf(fixed.id).lastSenderId
        if (lastSender.isNotBlank() &&
            BridgeSenderPolicy.isOwner(fixed, config.allowList, lastSender)
        ) {
            return fixed to lastSender
        }
        return null
    }

    private suspend fun sendToSessionPeer(sessionId: String, text: String): Boolean {
        val peer = resolvePeerBySession(sessionId) ?: return false
        return runCatching {
            sendChannelPlain(peer.first, peer.second, text)
            true
        }.onFailure {
            if (it is CancellationException) throw it
            FileLogger.w(TAG, "桥接会话对端发送失败", it)
        }.getOrDefault(false)
    }

    private suspend fun sendChannelPlain(account: ChannelAccount, userId: String, text: String) {
        val plain = toPlainText(text)
        if (plain.isBlank()) return
        when (account.kind) {
            ChannelKind.QQ -> qqChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.WEIXIN -> weixinChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.WECOM -> wecomChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接，请检查企业微信凭据")
            ChannelKind.TELEGRAM -> telegramChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.DISCORD -> discordChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.SLACK -> slackChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.DINGTALK -> dingTalkChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接，请检查钉钉 ClientID/Secret")
            ChannelKind.WECOMBOT -> wecomBotChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.MATRIX -> matrixChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.FEISHU -> feishuChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接")
            ChannelKind.WHATSAPP -> whatsappChannels[account.id]?.sendText(userId, plain)
                ?: throw IOException("${account.label} 通道未连接，请检查 WhatsApp Cloud API 凭据")
        }
    }

    // ── 对外工具 / UI 辅助 ────────────────────────────────────────────────

    suspend fun statusSummary(): String {
        reload()
        val lines = mutableListOf("桥接状态：${overallStatus()}")
        if (snapshot.value.error.isNotBlank()) lines += "错误：${snapshot.value.error}"
        if (config.accounts.isEmpty()) {
            lines += "尚未配置任何 QQ / 微信 / 企业微信账号。"
        } else {
            config.accounts.forEach { account ->
                val runtime = runtimeOf(account.id)
                val connected = when (account.kind) {
                    ChannelKind.QQ -> qqChannels[account.id]?.isConnected() == true
                    ChannelKind.WEIXIN -> weixinChannels[account.id]?.isConnected() == true
                    ChannelKind.WECOM -> wecomChannels[account.id]?.isVerified() == true
                    ChannelKind.TELEGRAM -> telegramChannels[account.id]?.isConnected() == true
                    ChannelKind.DISCORD -> discordChannels[account.id]?.isConnected() == true
                    ChannelKind.SLACK -> slackChannels[account.id]?.isConnected() == true
                    ChannelKind.DINGTALK -> dingTalkChannels[account.id]?.isConnected() == true
                    ChannelKind.WECOMBOT -> wecomBotChannels[account.id]?.isConnected() == true
                    ChannelKind.MATRIX -> matrixChannels[account.id]?.isConnected() == true
                    ChannelKind.FEISHU -> feishuChannels[account.id]?.isConnected() == true
                    ChannelKind.WHATSAPP -> whatsappChannels[account.id]?.isConnected() == true
                }
                lines += "- ${account.label}（${kindDisplayName(account.kind)}）：" +
                    "${if (connected) "已连接" else runtime.status.name.lowercase()}，" +
                    "启用=${account.enabled}，凭证=${account.externalId.ifBlank { "未填写" }}"
            }
        }
        lines += "发送者白名单：${if (config.allowList.allowAll) "允许所有来源聊天（管理命令仍限所有者）" else "仅所有者（QQ ${config.allowList.qqUsers.size} 个，其他通道 ${config.allowList.channelUsers.values.sumOf { it.size }} 个）"}"
        val pending = listOf(pendingTool, pendingQuestion, pendingPlan).count { it != null }
        lines += "待审批/待处理：$pending"
        return lines.joinToString("\n")
    }

    suspend fun sendToPeer(text: String, peerId: String?): Pair<Boolean, String> {
        val clean = text.trim()
        if (clean.isEmpty()) return false to "text 不能为空"
        val target = if (!peerId.isNullOrBlank()) {
            val parsed = parsePeerId(peerId.trim()) ?: return false to "peerId 格式不对，应形如 qq:<账号id>:c2c:<openid>、wx:<账号id>:<id> 或 wecom:<账号id>:<目标>"
            val account = if (parsed.accountId.isNotBlank()) config.accounts.firstOrNull { it.id == parsed.accountId }
            else config.accounts.firstOrNull { it.kind == parsed.kind }
            if (account == null) return false to "没有可用的账号"
            account to parsed.userId
        } else {
            val bindings = store.loadBindings().values.sortedByDescending { it.cursor }
            var found: Pair<ChannelAccount, String>? = null
            for (binding in bindings) {
                val parsed = parsePeerId(binding.peerId) ?: continue
                if (parsed.accountId.isBlank()) continue
                val account = config.accounts.firstOrNull { it.id == parsed.accountId } ?: continue
                val connected = when (account.kind) {
                    ChannelKind.QQ -> qqChannels[account.id]?.isConnected() == true
                    ChannelKind.WEIXIN -> weixinChannels[account.id]?.isConnected() == true
                    ChannelKind.WECOM -> wecomChannels[account.id]?.isConnected() == true
                    ChannelKind.TELEGRAM -> telegramChannels[account.id]?.isConnected() == true
                    ChannelKind.DISCORD -> discordChannels[account.id]?.isConnected() == true
                    ChannelKind.SLACK -> slackChannels[account.id]?.isConnected() == true
                    ChannelKind.DINGTALK -> dingTalkChannels[account.id]?.isConnected() == true
                    ChannelKind.WECOMBOT -> wecomBotChannels[account.id]?.isConnected() == true
                    ChannelKind.MATRIX -> matrixChannels[account.id]?.isConnected() == true
                    ChannelKind.FEISHU -> feishuChannels[account.id]?.isConnected() == true
                    ChannelKind.WHATSAPP -> whatsappChannels[account.id]?.isConnected() == true
                }
                if (!connected) continue
                // 缺省对端只认所有者：最近活跃绑定可能是 allowAll 下的非所有者，
                // 汇报内容不得误投到陌生人。
                if (!BridgeSenderPolicy.isOwner(account, config.allowList, parsed.userId)) continue
                found = account to parsed.userId
                break
            }
            found ?: return false to "没有可用的对端，请先在 QQ 或微信里给机器人发一条消息"
        }
        return try {
            sendChannelPlain(target.first, target.second, clean)
            true to makePeerId(target.first.kind, target.first.id, target.second)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "桥接对端发送失败", e)
            false to (e.message ?: "发送失败")
        }
    }

    suspend fun saveAllowList(allowAll: Boolean, qqUsersText: String, channelUsersText: String = "") {
        val qqUsers = normalizeIdList(qqUsersText)
        val channelUsers = BridgeSenderPolicy.parseChannelUsers(channelUsersText)
        config = store.updateConfig { current ->
            current.copy(
                allowList = AllowList(
                    allowAll = allowAll,
                    qqUsers = qqUsers,
                    channelUsers = channelUsers,
                    // 手动保存白名单不把扫码来源条目转成手动条目：仍在名单里的
                    // 保留来源记录（撤销机器人时照常清理），被机主手动删掉的
                    // 条目连同来源记录一起去掉。想在撤销后保留某 ID，
                    // 撤销后再手动添加一次即可。
                    qrGrants = current.allowList.qrGrants.filter { grant ->
                        if (grant.kind == ChannelKind.QQ.name) {
                            grant.userId in qqUsers
                        } else {
                            grant.userId in channelUsers[grant.kind].orEmpty()
                        }
                    }
                )
            )
        }
        publish()
    }

    suspend fun setTypingHint(enabled: Boolean) {
        config = store.updateConfig { it.copy(typingHint = enabled) }
        publish()
    }

    suspend fun setReplyMode(kind: ChannelKind, mode: ReplyMode) {
        config = store.updateConfig { current ->
            val next = when (kind) {
                ChannelKind.QQ -> current.replyMode.copy(qq = mode)
                ChannelKind.WEIXIN -> current.replyMode.copy(weixin = mode)
                ChannelKind.WECOM -> current.replyMode.copy(wecom = mode)
                ChannelKind.TELEGRAM -> current.replyMode.copy(telegram = mode)
                ChannelKind.DISCORD -> current.replyMode.copy(discord = mode)
                ChannelKind.SLACK -> current.replyMode.copy(slack = mode)
                ChannelKind.DINGTALK -> current.replyMode.copy(dingtalk = mode)
                ChannelKind.WECOMBOT -> current.replyMode.copy(wecombots = mode)
                ChannelKind.MATRIX -> current.replyMode.copy(matrix = mode)
                ChannelKind.FEISHU -> current.replyMode.copy(feishu = mode)
                ChannelKind.WHATSAPP -> current.replyMode.copy(whatsapp = mode)
            }
            current.copy(replyMode = next)
        }
        publish()
    }

    private companion object {
        const val TAG = "ImBridgeManager"
        /** 扫码凭据等待机主确认的最长时限，过期丢弃不生效。 */
        const val PENDING_QR_TTL_MS = 5 * 60_000L
        /** 单账号同时处理的入站消息上限，超出丢弃防洪泛堆积。 */
        const val MAX_INBOUND_IN_FLIGHT = 64
        const val MAX_BRIDGE_ATTACHMENTS = 10
        const val TRACE_MAX_CHARS = 3500
        const val GROUP_TARGET_PREFIX = "group:"
        const val MAX_GROUP_FILE_BYTES = 50L * 1024 * 1024
        const val MAX_INBOUND_ATTACHMENT_BYTES = 50L * 1024 * 1024
        const val MAX_BRIDGE_ATTACHMENT_TOTAL_BYTES = 100L * 1024 * 1024
        const val MAX_BRIDGE_INBOX_TOTAL_BYTES = 500L * 1024 * 1024
        val COMMAND_ALIASES = mapOf(
            "/新对话" to "/new",
            "/新建" to "/new",
            "/列表" to "/list",
            "/用" to "/use",
            "/中断" to "/stop",
            "/停止" to "/stop",
            "/状态" to "/status",
            "/允许" to "/allow",
            "/拒绝" to "/deny",
            "/回答" to "/answer",
            "/批准" to "/approve",
            "/调整" to "/refine",
            "/模式" to "/mode",
            "/公告" to "/announce",
            "/群公告" to "/announce",
            "/文件" to "/files",
            "/群文件" to "/files",
            "/取文件" to "/file",
            "/获取文件" to "/file",
            "/下载文件" to "/file",
            "/删文件" to "/rmfile",
            "/删除文件" to "/rmfile",
            "/绑定" to "/bind",
            "/解绑" to "/unbind",
            "/帮助" to "/help"
        )
        val HELP = listOf(
            "HuliCode 桥接用法：",
            "直接发文字 → 交给当前绑定的会话执行；绑定群聊时交给群指挥官派发，每个智能体回复都会回传",
            "/new [标题] → 新建会话并绑定（也认 /新对话）",
            "/list → 列出会话、群聊、各自被谁占用，以及各机器人账号的固定目标（也认 /列表）",
            "/use <序号> → 绑定到已有会话或群聊（也认 /用）",
            "/bind [序号] → 把账号固定到这个会话或群聊，或查看绑定状态（也认 /绑定）",
            "/unbind → 解除当前绑定（也认 /解绑）",
            "/stop → 停止当前会话或群聊正在执行的一轮（也认 /中断）",
            "/status → 查看运行状态与待审批（也认 /状态）",
            "/allow [序号] / /deny [序号] → 处理工具审批（也认 /允许 /拒绝）",
            "/answer <序号[:内容]> → 回答 AI 的提问（也认 /回答、/answer1:内容）",
            "/approve / /refine → 批准或让 AI 调整执行计划",
            "/mode → 查看或切换回复模式（complete / stream / summary）",
            "/send <路径> → 把工作区里的文件发回聊天",
            "/announce [内容|clear] → 查看、发布或清空群公告（群聊绑定，也认 /公告）",
            "/files → 查看群文件列表（群聊绑定，也认 /文件）",
            "/file <序号> → 把指定群文件发回聊天（也认 /取文件）",
            "/rmfile <序号> → 删除指定群文件（也认 /删文件）",
            "绑定群聊时直接发送文件 → 自动加入群文件",
            "/plan / /build → 切换执行模式",
            "/compress → 压缩当前会话上下文",
            "/help → 显示本说明（也认 /帮助）"
        ).joinToString("\n")
    }
}
