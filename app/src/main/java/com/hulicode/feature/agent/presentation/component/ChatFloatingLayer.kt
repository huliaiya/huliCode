package com.hulicode.feature.agent.presentation.component

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.formatTokenCount
import com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings
import com.hulicode.feature.agent.domain.provider.model.ModelContextPolicy
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.EnqueueAgentRequestResult
import com.hulicode.feature.agent.presentation.run.RewindContextUsage
import com.hulicode.feature.onboarding.domain.OnboardingStep
import com.hulicode.feature.onboarding.presentation.onboardingTarget
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.presentation.SettingsViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 悬浮在消息列表下方的输入区：插件提示条、状态横幅、上传/提问/计划面板与输入框。
 *
 * 实测悬浮层实际高度作为滚动留白，横幅/面板/输入框任何形态都不遮挡最后一条消息。
 */
@Composable
internal fun ChatFloatingLayer(
    state: ChatPanelState,
    viewModel: AIAgentViewModel,
    settingsViewModel: SettingsViewModel?,
    workspaceButton: @Composable () -> Unit = {},
    attachments: AttachmentUploadState,
    overlayState: ChatOverlayState,
    listState: LazyListState,
    heightPx: MutableState<Int>,
    currentFile: String?,
    selectedCode: String?,
    scrollFollow: ChatScrollFollowState,
    dashboardCollapseActive: Boolean,
    imeVisible: Boolean,
    onDashboardExpandedChange: (Boolean) -> Unit,
    onTodoExpandedChange: (Boolean) -> Unit,
    pluginTipBanner: @Composable (Modifier) -> Unit,
    onboardingStep: OnboardingStep?,
    onSelectModelInOnboarding: (() -> Unit)?,
    onDismissModelSheetInOnboarding: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    val floatingPanelAlpha by animateFloatAsState(
        targetValue = if (listState.isScrollInProgress) 0.4f else 1f,
        animationSpec = tween(200),
        label = "floating-panel-alpha"
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            // 实测悬浮层实际高度作为滚动留白，横幅/面板/输入框任何形态都不遮挡最后一条
            .onGloballyPositioned { if (it.size.height > 0) heightPx.value = it.size.height }
    ) {
        pluginTipBanner(Modifier.graphicsLayer { alpha = floatingPanelAlpha })
        Box(modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = floatingPanelAlpha }) {
            StatusBanner(state = state.run.agentState)
        }

        ChatFloatingPanels(
            state = state,
            viewModel = viewModel,
            uploadingCount = attachments.uploadingCount.value,
            dashboardCollapseActive = dashboardCollapseActive,
            floatingPanelAlpha = floatingPanelAlpha
        )

        val activeProvider = state.provider.activeProvider
        val activeModelMetadata = state.provider.activeModelMetadata
        val sessionId = state.session.sessionId
        // 回滚估算优先：回滚前的上下文估算更能反映「回到那条消息」的占用；工作区/模型不匹配时忽略。
        val rewindUsage = (state.run.rewindContextUsages[sessionId] as? RewindContextUsage.Ready)?.takeIf {
            it.workspaceRef == state.session.session?.workspaceRef &&
                it.workspacePath == state.session.session?.workspacePath &&
                activeProvider != null &&
                it.estimate.providerId == activeProvider.id &&
                it.estimate.model == activeProvider.effectiveModel
        }?.estimate?.usage
        val contextUsage = rewindUsage ?: state.run.contextUsages[sessionId]?.takeIf {
            it.inputTokens > 0 || state.session.lastInputTokens > 0 || state.run.isBusy
        }
        val tokenProgress = run {
            val contextLimit = contextUsage?.inputBudget?.takeIf { it > 0 } ?: activeModelMetadata?.let {
                ModelContextPolicy.effectiveInputBudget(it)
            } ?: 0
            if (contextLimit > 0) {
                (contextUsage?.inputTokens ?: state.session.lastInputTokens).toFloat() / contextLimit
            } else 0f
        }
        // 上下文构成 + 远端负载改贴边小箭头悬浮件：默认收起不占对话区，
        // 点箭头展开不透字面板，可拖到任意位置、松手自动靠边并记住位置；
        // 在应用内绘制，软件放后台自然不显示。
        val remoteStats by hiltViewModel<RemoteSystemStatsViewModel>().stats.collectAsStateWithLifecycle()
        // 小狐狸信息面板逐项开关：关掉的行不发布，全关时 lines 为空，
        // 点小狐狸不展开空面板（回退跳会话）。
        val foxInfoSettings = settingsViewModel?.floatingWindowSettings
            ?.collectAsStateWithLifecycle()?.value ?: FloatingWindowSettings()
        val shownRemoteStats = remoteStats.takeIf {
            foxInfoSettings.showRemoteStatsInfo
        }
        val breakdown = contextUsage?.breakdown?.takeIf {
            it.total > 0 && foxInfoSettings.showContextInfo
        }
        val sshLineRes = if (foxInfoSettings.showSshInfo) {
            when (state.connection.connectionState) {
                com.hulicode.feature.execution.domain.ConnectionState.CONNECTED ->
                    R.string.fox_info_ssh_connected
                com.hulicode.feature.execution.domain.ConnectionState.CONNECTING ->
                    R.string.fox_info_ssh_connecting
                com.hulicode.feature.execution.domain.ConnectionState.FAILED ->
                    R.string.fox_info_ssh_failed
                else -> R.string.fox_info_ssh_disconnected
            }
        } else null
        if (breakdown != null || foxInfoSettings.showRemoteStatsInfo || sshLineRes != null) {
            val lines = buildList {
                sshLineRes?.let { add(stringResource(it)) }
                breakdown?.let { parts ->
                    fun share(count: Int) =
                        "${formatTokenCount(count.toLong())} (${(1000L * count / parts.total) / 10.0}%)"
                    add(
                        stringResource(
                            R.string.chat_context_breakdown,
                            share(parts.system), share(parts.skills), share(parts.conversation)
                        )
                    )
                }
                if (foxInfoSettings.showRemoteStatsInfo) {
                    val stats = shownRemoteStats
                    add(
                        if (stats != null) stringResource(
                            R.string.remote_system_stats_line,
                            stats.load1, stats.memoryUsedPercent, stats.cpuUsedPercent
                        ) else stringResource(R.string.fox_info_remote_sampling)
                    )
                }
            }
            androidx.compose.runtime.SideEffect { com.hulicode.feature.agent.presentation.notification.AgentFloatingWindowManager.sharedInfoLines = lines }
            EdgeInfoWidget(lines = lines)
        } else {
            androidx.compose.runtime.SideEffect {
                com.hulicode.feature.agent.presentation.notification.AgentFloatingWindowManager.sharedInfoLines = emptyList()
            }
        }
        val refreshDashboard: (String) -> Unit = { reason ->
            activeProvider?.let { provider ->
                settingsViewModel?.refreshProviderDashboard(
                    provider,
                    context = state.buildDashboardContext(refreshReason = reason),
                    force = true
                )
            }
        }
        val context = LocalContext.current
        val sendMessage: () -> Unit = {
            val text = state.input.text.trim()
            if (text.isNotEmpty() || state.input.attachments.isNotEmpty()) {
                val pendingAttachments = state.input.attachments
                val modelSupportsVision = state.provider.activeModelMetadata?.supportsVision == true
                val usesPluginAttachmentWorkflow = viewModel.currentSessionUsesPluginAttachmentWorkflow()
                val promptAttachments = if (modelSupportsVision) pendingAttachments.filterNot { it.isImage } else pendingAttachments
                val modelRequest = appendAttachmentsToRequest(context, text, promptAttachments)
                // 插件工作流只从附件列表建立句柄；同一张图不再同时塞进 images，避免重复下发。
                val images = if (modelSupportsVision && !usesPluginAttachmentWorkflow) {
                    pendingAttachments.toAgentImages()
                } else {
                    emptyList()
                }
                // 运行中默认排队；设置为「插入对话」时直接转为用户插话，斜杠命令仍走队列解析。
                val interject = state.run.isBusy &&
                    state.input.runMessageDeliveryMode == RunMessageDeliveryMode.INTERJECT &&
                    !text.startsWith("/")
                val result = if (interject) {
                    viewModel.interjectAgentRequest(
                        request = text,
                        modelRequest = modelRequest,
                        currentFile = currentFile,
                        selectedCode = selectedCode,
                        projectRoot = state.connection.projectRoot,
                        inputImages = images,
                        inputAttachments = pendingAttachments.toAgentAttachments()
                    )
                } else {
                    viewModel.enqueueAgentRequest(
                        request = text,
                        modelRequest = modelRequest,
                        currentFile = currentFile,
                        selectedCode = selectedCode,
                        projectRoot = state.connection.projectRoot,
                        inputImages = images,
                        inputAttachments = pendingAttachments.toAgentAttachments()
                    )
                }
                when (result) {
                    EnqueueAgentRequestResult.Accepted -> {
                        viewModel.clearInputDraft()
                        if (!interject) {
                            Toast.makeText(context, context.getString(R.string.chat_send_success), Toast.LENGTH_SHORT).show()
                        }
                        scrollFollow.followBottom = true
                        scrollFollow.scope.launch {
                            delay(0)
                            scrollFollow.snapToBottom()
                        }
                    }
                    EnqueueAgentRequestResult.ExternalSessionBusy -> Toast.makeText(
                        context,
                        context.getString(R.string.chat_external_session_busy),
                        Toast.LENGTH_LONG
                    ).show()
                    EnqueueAgentRequestResult.AttachmentsUnsupported -> Toast.makeText(
                        context,
                        context.getString(R.string.chat_attachment_workflow_unsupported),
                        Toast.LENGTH_LONG
                    ).show()
                    EnqueueAgentRequestResult.AnswerInvalid -> Toast.makeText(
                        context,
                        context.getString(R.string.chat_answer_invalid),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        ChatInputBar(
            value = state.input.text,
            onValueChange = viewModel::updateInputDraft,
            onSend = sendMessage,
            enterToSend = state.input.enterToSend,
            runMessageDeliveryMode = state.input.runMessageDeliveryMode,
            onStop = { viewModel.stopAgent() },
            isBusy = state.run.isBusy,
            activeProvider = activeProvider,
            providers = state.provider.providers,
            modelMetadata = state.provider.modelMetadata,
            onSelectModel = { p, m -> viewModel.setSessionProviderModel(p, m) },
            currentMode = state.session.mode,
            onToggleMode = { viewModel.setSessionMode(it) },
            currentGoal = state.session.goal,
            onSetGoalPaused = { viewModel.setGoalPaused(it) },
            onClearGoal = { viewModel.clearGoal() },
            reasoningEffort = state.session.reasoningEffort,
            onReasoningEffortChange = { viewModel.setSessionReasoningEffort(it) },
            fastMode = state.session.fastMode,
            onFastModeChange = { viewModel.setSessionFastMode(it) },
            pendingAttachments = state.input.attachments,
            onRemoveAttachment = attachments.removePendingAttachment,
            canUploadFiles = state.provider.canUploadFiles,
            canUploadImages = state.provider.canUploadImages,
            onUploadFile = attachments.pickFiles,
            onUploadImage = attachments.pickImages,
            onUploadVideo = attachments.pickVideos,
            onTakePhoto = attachments.takePhoto,
            workspaceButton = workspaceButton,
            slashCommands = state.input.slashCommands,
            fileMentionState = state.input.fileMentionState,
            onFileMentionOpen = viewModel.fileMention::request,
            onFileMentionDismiss = viewModel.fileMention::dismiss,
            matchFileMentions = viewModel.fileMention::match,
            queuedRequests = state.run.queuedRequests,
            isStoppingPreviousRun = state.run.isCancelling,
            onRemoveQueued = { viewModel.removeQueuedRequest(it) },
            onMoveQueued = { from, to -> viewModel.moveQueuedRequest(from, to) },
            onEditQueued = { overlayState.queuedEditing = it },
            onInterjectQueued = { id ->
                viewModel.interjectQueuedRequest(id)
                Toast.makeText(
                    context,
                    context.getString(R.string.chat_interject_success),
                    Toast.LENGTH_SHORT
                ).show()
            },
            dashboardState = state.provider.currentDashboardState,
            todoItems = state.session.todoItems,
            sessionId = sessionId.orEmpty(),
            onTodoExpandedChange = onTodoExpandedChange,
            forceCollapseDashboard = state.run.pendingPermission != null ||
                state.run.hasPendingUserQuestion || state.run.pendingPlanApproval != null || imeVisible,
            onDashboardExpandedChange = onDashboardExpandedChange,
            onRefreshDashboard = { refreshDashboard("manual") },
            onRefreshDashboardByButton = { refreshDashboard("button") },
            tokenEstimatePending = state.run.rewindContextUsages[sessionId] is RewindContextUsage.Calculating,
            tokenEstimated = contextUsage?.estimated ?: false,
            tokenProgress = tokenProgress,
            isScrolling = listState.isScrollInProgress,
            forceOpenModelSheet = onboardingStep == OnboardingStep.SIMULATE_CHOOSE_MODEL,
            onSelectModelInOnboarding = onSelectModelInOnboarding,
            onModelSheetDismiss = onDismissModelSheetInOnboarding,
            // 主页模型弹层的「测试」按钮：直接复用设置页的连通性测试链路，状态由弹层自己持有。
            onRunModelTest = settingsViewModel?.let { svm -> { p, m -> svm.runModelTest(p, m) } },
            modifier = Modifier
                .fillMaxWidth()
                .onboardingTarget(OnboardingStep.SEND_MESSAGE)
        )
    }
}

/**
 * 贴边小箭头信息悬浮件：默认收起只露箭头，点开看上下文构成/负载，
 * 可拖动、松手自动靠最近边，位置存 SharedPreferences 记住。
 * 高度为 0 不占对话区，向上偏移悬浮在消息列表上方。
 */
@Composable
private fun EdgeInfoWidget(lines: List<String>) {
    val context = LocalContext.current
    val prefs = remember {
        context.getSharedPreferences("edge_info_widget", android.content.Context.MODE_PRIVATE)
    }
    var expanded by remember { mutableStateOf(false) }
    var atRight by remember { mutableStateOf(prefs.getBoolean("right", true)) }
    var yDp by remember { mutableFloatStateOf(prefs.getFloat("y", 120f)) }
    var dragX by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    Box(modifier = Modifier.fillMaxWidth().height(0.dp)) {
        Column(
            modifier = Modifier
                .offset {
                    IntOffset(
                        x = dragX.roundToInt(),
                        y = with(density) { (-yDp).dp.roundToPx() }
                    )
                }
                .align(if (atRight) androidx.compose.ui.Alignment.TopEnd else androidx.compose.ui.Alignment.TopStart)
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragEnd = {
                            // 松手靠边：拖过中线换边，纵向位置记住。
                            val widthPx = size.width.toFloat().coerceAtLeast(1f)
                            if (dragX > widthPx) atRight = true
                            if (dragX < -widthPx) atRight = false
                            dragX = 0f
                            prefs.edit().putBoolean("right", atRight)
                                .putFloat("y", yDp).apply()
                        }
                    ) { change, drag ->
                        change.consume()
                        dragX += drag.x
                        yDp = (yDp - drag.y / density.density).coerceIn(24f, 640f)
                    }
                }
        ) {
            if (expanded) {
                Column(
                    modifier = Modifier
                        .width(260.dp)
                        .background(
                            MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = Spacing.md, vertical = Spacing.sm)
                ) {
                    lines.forEach { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
            Text(
                text = if (expanded) "›" else if (atRight) "‹" else "›",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .align(if (atRight) androidx.compose.ui.Alignment.End else androidx.compose.ui.Alignment.Start)
                    .background(
                        MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                        RoundedCornerShape(8.dp)
                    )
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}
