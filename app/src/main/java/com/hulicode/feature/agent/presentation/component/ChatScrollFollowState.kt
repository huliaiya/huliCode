package com.hulicode.feature.agent.presentation.component

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.ChatMessagesState
import com.hulicode.feature.agent.presentation.StreamingAssistantMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** 内容底部驱动校准的容差（px）：最后内容底部超出安全区超过该值才向下校准，避免亚像素抖动。 */
private const val AUTO_SCROLL_TOLERANCE_PX = 2

/** AI 收工后继续逐帧校准的时长（ms）：md 异步解析仍可能改高度，不能一停就收手。 */
private const val CALIBRATE_TAIL_MS = 1_200L

/** 键盘弹起后暂停贴底校准的时长（ms）：覆盖 IME 动画与悬浮层高度逐帧变化的窗口。 */
private const val IME_CALIBRATE_PAUSE_MS = 400L

/**
 * 聊天列表的贴底跟随状态：跟随开关、手势/嵌套滚动识别、到底判定与锚点校准。
 *
 * 两个持久状态都必须 saveable：窄窗打开编辑器 / 终端 / Git / 设置都是全屏路由，聊天页整棵组合
 * 被 dispose。用普通 remember 的话返回时 positionedSession 归 null（当成换了会话重新贴底）、
 * followBottom 归 true（校准循环把恢复出的位置拉回底部），浏览历史的位置就丢了。
 */
internal class ChatScrollFollowState(
    val listState: LazyListState,
    val scope: CoroutineScope,
    private val followBottomState: MutableState<Boolean>,
    private val positionedSessionState: MutableState<String?>,
    val reservePx: State<Int>,
    val isBusy: State<Boolean>,
    val messagesReady: State<Boolean>,
    val messageCount: State<Int>,
    val renderedItemCount: State<Int>,
) {
    var followBottom: Boolean
        get() = followBottomState.value
        set(value) {
            followBottomState.value = value
        }

    var positionedSession: String?
        get() = positionedSessionState.value
        set(value) {
            positionedSessionState.value = value
        }

    var userScrollGesture by mutableStateOf(false)
    var pointerDown by mutableStateOf(false)
    var nestedFling by mutableStateOf(false)

    val userScrollConnection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (source == NestedScrollSource.UserInput && available.y != 0f) {
                userScrollGesture = true
                followBottom = false
            }
            return Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            nestedFling = true
            return Velocity.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            nestedFling = false
            return Velocity.Zero
        }
    }

    // 列表还没测量（首帧、或消息未就绪期间 LazyColumn 未挂载）时 layoutInfo 为空、
    // canScrollForward 恒 false。此时不能判「在底部」——从别的页面返回的首帧会因此
    // 恢复跟随，把 listState 刚恢复出的滚动位置拉回底部。
    // 到底 = 最后内容底部停在安全区（悬浮层上沿）附近，而非视口底：
    // 判定更严格，避免用户拖走一小段后仍被判「在底部」而恢复跟随、立即被拉回。
    // reserve 经 State 读取：悬浮层高度变化后按新安全区计算，不会停在首帧的兜底留白上。
    val isAtBottom: State<Boolean> = derivedStateOf {
        val layout = listState.layoutInfo
        val lastVisible = layout.visibleItemsInfo.lastOrNull()
            ?: return@derivedStateOf false
        // 不能拿 canScrollForward == false 当到底：布局残留/内容高度变化的帧里它会
        // 在用户翻看历史时短暂为 false，随即误判到底、恢复跟随并把视口拽回底部，
        // 用户怎么上滑都被拉回。只认最后一项真的停在安全区内；内容不满屏时
        // 最后一项底部本就在安全区上方，同样判到底。
        val lastIndex = layout.totalItemsCount - 1
        val safeBottom = layout.viewportEndOffset - reservePx.value
        lastVisible.index >= lastIndex &&
            (lastVisible.offset + lastVisible.size) <= safeBottom + AUTO_SCROLL_TOLERANCE_PX
    }

    // 回底按钮的显示门槛：只用「不在底部」会让流式增长的那一两帧（校准循环还没把视口拉回）
    // 也算离底，按钮跟着闪。要求离底超过半个视口，用户真的翻上去看历史时才出现。
    // messagesReady / 消息为空 与 totalItemsCount 是同一枚硬币的两面：layoutInfo 是
    // 「最后一次布局 pass」的产物，LazyColumn 卸载（空会话 WelcomeState、加载占位）后不会自动
    // 清空——旧会话翻历史后切到空会话，残留布局会让按钮悬在新会话上。totalItemsCount 再拦截
    // 「新列表尚未按当前消息重测」（layout 开始前 layoutInfo 仍是旧会话的）那一帧。
    val isFarFromBottom: State<Boolean> = derivedStateOf {
        if (!messagesReady.value || messageCount.value == 0) return@derivedStateOf false
        if (!listState.canScrollForward) return@derivedStateOf false
        val layout = listState.layoutInfo
        val lastVisible = layout.visibleItemsInfo.lastOrNull()
            ?: return@derivedStateOf false
        if (layout.totalItemsCount != renderedItemCount.value) return@derivedStateOf false
        if (lastVisible.index < layout.totalItemsCount - 1) return@derivedStateOf true
        val safeBottom = layout.viewportEndOffset - reservePx.value
        (lastVisible.offset + lastVisible.size) - safeBottom > layout.viewportEndOffset / 2
    }

    /**
     * 贴底定位（发送消息、切换会话）：直接滚到锚点——scrollToItem 的目标 offset 使
     * 最后一项底部恰好停在悬浮层上方（contentPadding 预留 reserve，滚到该位置即列表
     * 可滚的最底部，无需依赖动画与逐步对齐）。
     */
    suspend fun snapToBottom() {
        val lastIndex = listState.layoutInfo.totalItemsCount - 1
        if (lastIndex >= 0) {
            // 滚到列表可滚最底部：scrollToItem 的 offset 会被 clamp 到 maxScroll，
            // 最后一项底部恰好停在 contentPadding 底部（= 悬浮层上沿预留），无需手算项高度。
            try {
                listState.scrollToItem(lastIndex, Int.MAX_VALUE)
            } catch (e: CancellationException) {
                // 用户手势抢占会取消本次程序滚动：滚动协程被取消但外层跟随循环不应终止。
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /**
     * 锚点式常驻校准：锚点 = 最后内容底部恰好停在悬浮层（输入框）上沿。
     * 每帧检查最后可见项：最后内容被增长推下（底部超安全区）或有内容被推出视口下方
     * （最后可见项不是最后一项，即跟丢）时，滚回锚点；md 异步解析的高度跳变也会在
     * 下一帧被检测到，不存在信号与渲染错位。
     * 只向下校准：内容变矮（流式结束、折叠）时保持当前位置，避免「往回滚」与拉锯。
     */
    suspend fun calibrateToAnchor() {
        // 无向下滚动空间（内容不满屏或已滚到锚点）：最后内容必然在安全区上方，无需校准。
        if (followBottom && !pointerDown && !userScrollGesture && !nestedFling &&
            !listState.isScrollInProgress && listState.canScrollForward) {
            val layout = listState.layoutInfo
            val lastIndex = layout.totalItemsCount - 1
            if (lastIndex >= 0) {
                val lastVisible = layout.visibleItemsInfo.lastOrNull()
                val safeBottom = layout.viewportEndOffset - reservePx.value
                // 最后一项被推出视口下方（跟丢）或最后内容底部越过安全区：滚回锚点。
                // 用户在别处浏览时 followBottom 已为 false，不会走到这里。
                val lost = lastVisible == null || lastVisible.index < lastIndex
                val pushedDown = lastVisible != null &&
                    lastVisible.offset + lastVisible.size > safeBottom + AUTO_SCROLL_TOLERANCE_PX
                // 执行前再核一遍手势状态：入口判定与真正滚动之间用户可能刚落指，
                // 程序滚动会抢占并取消这次拖拽，用户上滑被拽回底部。
                if ((lost || pushedDown) && followBottom && !pointerDown &&
                    !userScrollGesture && !nestedFling && !listState.isScrollInProgress
                ) {
                    try {
                        listState.scrollToItem(lastIndex, Int.MAX_VALUE)
                    } catch (e: CancellationException) {
                        // 手势抢占取消程序滚动：校准循环继续，下一帧再校（与 ReasoningBubble 一致）。
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
        }
    }

    /**
     * 展开/收起一条 item（工具卡片、工具分组头）之后**不做任何主动滚动**：就地展开、就地收起，
     * 视口一动不动；只暂停贴底跟随（用户滚回底部时由 [isAtBottom] 监测自动恢复）。
     */
    fun onToolItemToggled() {
        // 只暂停跟随，不置 userScrollGesture：那会触发手势收尾逻辑在 150ms 后
        // 按 isAtBottom 把跟随恢复回来，展开/收起后又被校准拉回底部。
        followBottom = false
    }
}

@Composable
internal fun rememberChatScrollFollowState(
    listState: LazyListState,
    scope: CoroutineScope,
    inputBarReservePx: Int,
    isBusy: Boolean,
    messagesReady: Boolean,
    messageCount: Int,
    renderedItemCount: Int,
): ChatScrollFollowState {
    val followBottom = rememberSaveable { mutableStateOf(true) }
    val positionedSession = rememberSaveable { mutableStateOf<String?>(null) }
    val reservePx = rememberUpdatedState(inputBarReservePx)
    val busy = rememberUpdatedState(isBusy)
    val ready = rememberUpdatedState(messagesReady)
    val count = rememberUpdatedState(messageCount)
    val rendered = rememberUpdatedState(renderedItemCount)
    return remember(listState, scope) {
        ChatScrollFollowState(
            listState = listState,
            scope = scope,
            followBottomState = followBottom,
            positionedSessionState = positionedSession,
            reservePx = reservePx,
            isBusy = busy,
            messagesReady = ready,
            messageCount = count,
            renderedItemCount = rendered,
        )
    }
}

/**
 * [ChatScrollFollowState] 的副作用入口：手势收尾、拖拽跟随、到底监测、锚点校准与会话切换定位。
 * 与状态一起在聊天页组合体内调用一次。
 */
@Composable
internal fun ChatScrollFollowEffect(
    state: ChatScrollFollowState,
    latestIsAtBottom: State<Boolean>,
    messagesReady: Boolean,
    streamingAssistant: StreamingAssistantMessage?,
    currentSessionId: String?,
    pendingScroll: Pair<String, String>?,
    chatItems: List<ChatRenderItem>,
    messagesState: ChatMessagesState,
    viewModel: AIAgentViewModel,
    imeVisible: Boolean = false,
) {
    val listState = state.listState

    // 手势收尾判定：手指抬起且滚动停稳后，才按是否停在底部决定恢复跟随。
    // 不要求 userScrollGesture：手指落下已暂停跟随（见 chatScrollFollowGestures），
    // 在底部轻点（点链接/复制）没有滚动手势，抬手后也要恢复，否则之后的新消息
    // 不再跟随。只在手势相关状态变化时判定，不常驻监测 isAtBottom，避免完成
    // 总结后高度变化误判在底部、把翻看历史的用户拉回。
    LaunchedEffect(state.pointerDown, state.userScrollGesture, state.nestedFling, listState.isScrollInProgress) {
        if (!state.pointerDown && !state.nestedFling && !listState.isScrollInProgress) {
            delay(150)
            // 等待期间用户可能又落指/开始滚动（状态变化会重启本 effect 取消 delay，
            // 这里再核一遍兜底），此时绝不能按旧位置恢复跟随把视口拽走。
            if (!state.pointerDown && !state.nestedFling && !listState.isScrollInProgress) {
                state.userScrollGesture = false
                state.followBottom = state.isAtBottom.value
            }
        }
    }

    // nestedFling 卡死自愈：fling 被子级消费/取消时 onPostFling 可能不回调，
    // nestedFling 恒 true 会让手势收尾与校准永久停摆。空闲超过 800ms 就复位。
    LaunchedEffect(state.nestedFling, state.pointerDown, listState.isScrollInProgress) {
        if (state.nestedFling && !state.pointerDown && !listState.isScrollInProgress) {
            delay(800)
            if (!state.pointerDown && !listState.isScrollInProgress) {
                state.nestedFling = false
            }
        }
    }

    // 用户开始拖拽：停止跟随。松手时若已到底则恢复跟随。
    // 额外：流式输出时内容持续增长，用户可能松手后又被「顶」离底部——
    // 用 snapshotFlow { isAtBottom } 持续监测，只要滑到底部就恢复跟随，
    // 满足「流式中滚到底部自动继续跟随」。
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> state.followBottom = false
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    // 松手后延迟判定是否恢复跟随：等惯性滚动稳定，
                    // 避免「松手在底部但惯性上滑」被立即拉回。
                    state.scope.launch {
                        delay(150)
                        if (!state.pointerDown && !state.userScrollGesture && !state.nestedFling && !listState.isScrollInProgress) {
                            state.followBottom = latestIsAtBottom.value
                        }
                    }
                }
            }
        }
    }
    // 不再常驻监测「在底部就恢复跟随」：完成总结后内容高度/悬浮层高度变化会让
    // isAtBottom 在用户已翻看历史时短暂为真，常驻监测随即恢复跟随、校准循环把
    // 视口拉回底部，用户怎么上滑都被拽回去。恢复跟随只认用户自己的滚动收尾
    // （上方手势收尾与 DragInteraction.Stop 判定停在底部），以及发送/回底按钮
    // 的显式置位；新消息到达不强制拉回，除非用户本来就停在底部跟随中。

    // 只在「跟随中且内容可能还在动」时逐帧校准。原来是无条件 while(true)，followBottom
    // 为 false 也只 continue、帧回调照旧注册，等于让主线程全程每帧醒一次（空闲也在耗电）。
    val latestImeVisible = rememberUpdatedState(imeVisible)
    LaunchedEffect(listState, messagesReady) {
        if (!messagesReady) return@LaunchedEffect
        // 键盘动画期间悬浮层高度逐帧变化、列表 bottom padding 跟着逐帧变，此时再逐帧
        // scrollToItem 校准只会与 IME 动画抢布局（暂停后立刻点输入框最容易撞上），
        // 先暂停校准，键盘落定后 collectLatest 会按最新状态恢复。
        snapshotFlow {
            Triple(
                state.followBottom && state.isBusy.value,
                latestImeVisible.value,
                state.isBusy.value,
            )
        }
            .collectLatest { (active, ime, _) ->
                // 只避开键盘动画那几百毫秒，落定后照常校准（键盘开着流式输出仍要跟随）。
                if (ime) delay(IME_CALIBRATE_PAUSE_MS)
                if (active) {
                    while (true) {
                        withFrameNanos { }
                        state.calibrateToAnchor()
                    }
                } else {
                    // 收工那一刻内容未必已稳定（md 异步解析往往落在后面），再兜一小段再收手。
                    val deadline = System.nanoTime() + CALIBRATE_TAIL_MS * 1_000_000L
                    while (System.nanoTime() < deadline) {
                        withFrameNanos { }
                        state.calibrateToAnchor()
                    }
                }
            }
    }

    // 内容变化信号旁路：文本/思考/消息条数变化时立即校准一次，不等下一帧——
    // 与常驻校准循环互为补充，覆盖「无动画帧」的间隙，杜绝跟丢窗口。
    // streamingAssistant 必须经 rememberUpdatedState 读取：LaunchedEffect 不会因参数变化重启，
    // 直接捕获的话 snapshotFlow 永远盯着组合启动那一刻的旧对象（长度不再变化，旁路失效）。
    val latestStreamingAssistant = rememberUpdatedState(streamingAssistant)
    LaunchedEffect(listState, messagesReady) {
        if (!messagesReady) return@LaunchedEffect
        snapshotFlow {
            val assistant = latestStreamingAssistant.value
            Triple(assistant?.content?.length, assistant?.reasoning?.length, state.messageCount.value)
        }.collect { state.calibrateToAnchor() }
    }

    // 切换会话 / 打开搜索命中：优先定位到目标消息，否则贴底并恢复跟随。
    LaunchedEffect(currentSessionId, messagesReady, pendingScroll, chatItems) {
        if (!messagesReady) return@LaunchedEffect
        val pending = pendingScroll
        if (pending != null && pending.first == currentSessionId) {
            val index = findChatMessageIndex(chatItems, pending.second)
            if (index >= 0) {
                // 等一帧让 LazyColumn 按新会话完成重组，再瞬移到目标消息。
                withFrameNanos { }
                state.followBottom = false
                listState.scrollToItem(index)
                state.positionedSession = currentSessionId
                viewModel.consumePendingScroll()
            } else if (!messagesState.hasMore) {
                // 全部消息已加载仍找不到（消息可能已被删除）：放弃，避免卡在待定位态。
                viewModel.consumePendingScroll()
            }
            return@LaunchedEffect
        }
        if (state.positionedSession != currentSessionId) {
            // 等一帧让 LazyColumn 按新会话完成重组，再滚到锚点（maxScroll）。
            withFrameNanos { }
            state.snapToBottom()
            state.positionedSession = currentSessionId
            state.followBottom = true
        }
    }
}

/** 把贴底跟随的手势/嵌套滚动识别挂到消息列表上。 */
internal fun Modifier.chatScrollFollowGestures(state: ChatScrollFollowState): Modifier =
    nestedScroll(state.userScrollConnection)
        .pointerInput(state.listState) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                state.pointerDown = true
                // 手指落下即暂停贴底跟随：此前只靠 pointerDown 挡校准、followBottom
                // 仍为 true，抬手/惯性滚动的帧间隙里校准 scrollToItem 会抢在手势
                // 识别（DragInteraction/onPreScroll）之前把视口拽回底部，完成总结后
                // 上滑查看历史被反复拉回。松手停在底部时由手势收尾逻辑恢复跟随。
                state.followBottom = false
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                    } while (event.changes.any { it.pressed })
                } finally {
                    state.pointerDown = false
                }
            }
        }
