package com.hulicode.feature.agent.domain.tool

import android.content.Context
import com.hulicode.feature.agent.domain.permission.PermissionChoice
import com.hulicode.feature.agent.domain.session.ChatObservationEvents
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Singleton
class ToolPermissionManager private constructor(
    private val observationEvents: ChatObservationEvents,
    private val appContext: Context?,
    // 仅用于区分 JVM 签名：Context? 与 Context 擦除后相同，
    // 无此参数主构造与 @Inject 次构造签名冲突（Platform declaration clash）。
    @Suppress("UNUSED_PARAMETER") signatureMarker: Boolean
) {
    @Inject
    constructor(
        observationEvents: ChatObservationEvents,
        @ApplicationContext appContext: Context
    ) : this(observationEvents, appContext, true)

    /** 单测用：无 Context 时不解析 titleRes 等本地化资源。 */
    constructor(observationEvents: ChatObservationEvents) : this(observationEvents, null, true)
    /**
     * 所有待决授权请求，按插入顺序保存（key = 请求 id）。多会话并行时每个会话可各自挂起一个请求，
     * 互不阻塞——这样侧边栏才能同时点亮所有等待授权的会话。同一会话内的权限请求由 workflow 串行处理，
     * 故一个会话在此表中至多出现一次。
     */
    private val pending = LinkedHashMap<String, Entry>()
    private val lock = Any()

    /** 弹窗展示用：当前应展示的单个请求（取最早进入的），解决后自动切到下一个。 */
    private val _pendingRequest = MutableStateFlow<PendingToolPermission?>(null)
    val pendingRequest: StateFlow<PendingToolPermission?> = _pendingRequest.asStateFlow()

    /** 侧边栏用：当前正在等待授权的会话 id 集合。 */
    private val _awaitingSessionIds = MutableStateFlow<Set<String>>(emptySet())
    val awaitingSessionIds: StateFlow<Set<String>> = _awaitingSessionIds.asStateFlow()

    /**
     * 通知用：全部待决聊天授权请求（插入序）。不能只用 awaitingSessionIds
     * 按会话聚合——同会话第二个授权到来/第一个解决后会话集合不变，
     * StateFlow 不再发射，第二个授权永远进不了通知、按钮还指向已解决的第一个。
     */
    private val _pendingRequests = MutableStateFlow<List<PendingToolPermission>>(emptyList())
    val pendingRequests: StateFlow<List<PendingToolPermission>> = _pendingRequests.asStateFlow()

    /**
     * 挂起等待用户在弹窗中的选择（拒绝/本次/始终）。不同会话可并行挂起，互不阻塞。
     *
     * 请求 id 来自模型 toolCall id，多会话/同批完全可能碰撞：此前直接以 id 为键，
     * 后到者覆盖先到者，先到者永远等不到 resolve（挂死）且其 finally 会误删后到者。
     * 入口统一去重（`id#2`、`id#3`…），UI/通知/插件拿到的都是去重后的 id，
     * resolve 按该 id 精确唤醒对应请求。
     */
    suspend fun awaitApproval(request: PendingToolPermission): PermissionChoice {
        val decision = CompletableDeferred<PermissionChoice>()
        val localized = localize(request)
        val workspaceRef = if (localized.origin == PendingToolPermission.ORIGIN_CHAT) observationEvents.captureWorkspaceRef() else null
        val effective = synchronized(lock) {
            var candidate = localized
            if (pending.containsKey(candidate.id)) {
                var suffix = 2
                while (pending.containsKey("${localized.id}#$suffix")) suffix++
                candidate = localized.copy(id = "${localized.id}#$suffix")
            }
            pending[candidate.id] = Entry(candidate, decision)
            publish()
            if (workspaceRef != null) {
                observationEvents.approvalChanged(candidate.sessionId, candidate.id, "tool", "pending", workspaceRef)
            }
            candidate
        }
        var resolved = false
        try {
            return decision.await().also { resolved = true }
        } finally {
            synchronized(lock) {
                // 只移除自己登记的那条，避免误删同 id 后到者的条目。
                if (pending[effective.id]?.decision === decision) {
                    pending.remove(effective.id)
                }
                publish()
                if (workspaceRef != null) {
                    observationEvents.approvalChanged(
                        effective.sessionId, effective.id, "tool", if (resolved) "resolved" else "cancelled", workspaceRef
                    )
                }
            }
        }
    }

    /** 解析 titleRes/summaryRes/detailsRes 本地化资源（工具无 Context 时填 res）。 */
    private fun localize(request: PendingToolPermission): PendingToolPermission {
        val context = appContext ?: return request
        fun resolve(res: Int?, args: List<String>, fallback: String): String =
            res?.let { context.getString(it, *args.toTypedArray()) } ?: fallback
        return request.copy(
            title = resolve(request.titleRes, request.titleArgs, request.title),
            summary = resolve(request.summaryRes, request.summaryArgs, request.summary),
            details = resolve(request.detailsRes, request.detailsArgs, request.details)
        )
    }

    /** UI 回传用户选择，唤醒对应 id 的挂起请求。 */
    fun resolve(id: String, choice: PermissionChoice) {
        val entry = synchronized(lock) { pending[id] } ?: return
        if (entry.request.origin == PendingToolPermission.ORIGIN_PLUGIN_PERMISSION && choice == PermissionChoice.ALWAYS) return
        entry.decision.complete(choice)
    }

    /**
     * 本地审批通知按钮回传：正文短到折叠态看得全的审批，用户在解锁状态下
     * 点「允许/拒绝」直接处理，不必再进 App。强确认（requiresInAppConfirmation）
     * 在此一律不得批准——通知按钮未展开就可点，强确认内容折叠态看不全，
     * 挂允许即盲批，须回 App（与 PLAN 通知、外部通道同口径）；拒绝不受限。
     * 锁屏与折叠预算拦截由接收器负责；只接受单次允许/拒绝，绝不落「始终允许」。
     */
    fun resolveFromNotification(id: String, choice: PermissionChoice): Boolean {
        if (choice != PermissionChoice.ONCE && choice != PermissionChoice.REJECT) return false
        val entry = synchronized(lock) { pending[id] } ?: return false
        if (entry.request.requiresInAppConfirmation && choice != PermissionChoice.REJECT) {
            return false
        }
        resolve(id, choice)
        return true
    }

    /**
     * 远程 App 外通道（消息桥接/插件回传）回传选择：强确认请求
     * （requiresInAppConfirmation）在此一律不得批准；拒绝不受限。
     * 本地通知不走此通道，见 [resolveFromNotification]。返回是否已处理。
     */
    fun resolveFromExternalChannel(id: String, choice: PermissionChoice): Boolean {
        val entry = synchronized(lock) { pending[id] } ?: return false
        if (entry.request.requiresInAppConfirmation && choice != PermissionChoice.REJECT) {
            return false
        }
        resolve(id, choice)
        return true
    }

    /** 取某会话当前的待决请求（stopAgent 停止单个会话时用，避免误取其它会话的弹窗）。 */
    fun pendingForSession(sessionId: String): PendingToolPermission? =
        synchronized(lock) { pending.values.firstOrNull { it.request.sessionId == sessionId }?.request }

    fun pendingChatForSession(sessionId: String): PendingToolPermission? =
        synchronized(lock) {
            pending.values.firstOrNull {
                it.request.sessionId == sessionId && it.request.origin == PendingToolPermission.ORIGIN_CHAT
            }?.request
        }

    /**
     * 在持锁区内调用：把内部表投影到两个对外 StateFlow。
     * 插件发起的授权（[PendingToolPermission.ORIGIN_PLUGIN]）只通过 [pendingForSession] 交给
     * 插件侧处理，不占用聊天页弹窗与侧边栏等待指示。
     */
    private fun publish() {
        val chatRequests = pending.values
            .map { it.request }
            .filter { it.origin != PendingToolPermission.ORIGIN_PLUGIN }
        _pendingRequest.value = chatRequests.firstOrNull()
        _pendingRequests.value = chatRequests
        _awaitingSessionIds.value = chatRequests.mapNotNull { it.sessionId.ifBlank { null } }.toSet()
    }

    private class Entry(
        val request: PendingToolPermission,
        val decision: CompletableDeferred<PermissionChoice>
    )
}
