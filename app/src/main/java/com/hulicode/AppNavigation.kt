package com.hulicode

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.hulicode.R
import com.hulicode.core.plugin.PluginEntryContext
import com.hulicode.core.plugin.PluginPage
import com.hulicode.core.plugin.PluginUiActionResult
import com.hulicode.core.plugin.PluginUiEntry
import com.hulicode.core.plugin.PluginUiEntryKind
import com.hulicode.core.plugin.PluginUiSlots
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.EndModalDrawer
import com.hulicode.core.ui.FloatingTabBarStyle
import com.hulicode.core.ui.ImageViewerHost
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.LocalFloatingTabBarStyle
import com.hulicode.core.ui.LocalImageViewer
import com.hulicode.core.ui.PAGE_MOTION_MS
import com.hulicode.core.ui.drawerWidth
import com.hulicode.core.ui.isExpandedWidth
import com.hulicode.core.ui.pageEnter
import com.hulicode.core.ui.pageExit
import com.hulicode.core.ui.rememberEndDrawerState
import com.hulicode.core.ui.rememberImageViewerState
import com.hulicode.core.ui.rememberViewerDecodeSpec
import com.hulicode.core.ui.opaqueOverlayColor
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.agent.presentation.component.chatImageLoader
import com.hulicode.feature.agent.presentation.notification.VisibleSessionTracker
import com.hulicode.feature.editor.presentation.CodeEditorViewModel
import com.hulicode.feature.editor.presentation.EditorDocumentDialogs
import com.hulicode.feature.editor.presentation.EditorEditSessionRegistry
import com.hulicode.feature.onboarding.data.OnboardingStatus
import com.hulicode.feature.onboarding.domain.OnboardingCoordinator
import com.hulicode.feature.onboarding.domain.OnboardingStateHolder
import com.hulicode.feature.onboarding.presentation.LocalOnboardingTargetRegistry
import com.hulicode.feature.onboarding.presentation.OnboardingTargetRegistry
import com.hulicode.feature.plugin.presentation.PluginPageHost
import com.hulicode.feature.plugin.presentation.PluginsViewModel
import com.hulicode.feature.plugin.presentation.currentLanguageTag
import com.hulicode.feature.plugin.presentation.displayName
import com.hulicode.feature.plugin.presentation.drawer.ProjectToolsViewModel
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.presentation.UpdateCheckUiState
import com.hulicode.feature.starprompt.domain.StarPromptCoordinator
import com.hulicode.feature.workspace.presentation.WorkspaceViewModel
import com.hulicode.feature.workspace.presentation.component.WorkspaceSidebarDialogHost
import com.hulicode.navigation.ChatNavGraphState
import com.hulicode.navigation.chatNavGraph
import com.hulicode.navigation.groupChatNavGraph
import com.hulicode.navigation.pluginNavGraph
import com.hulicode.navigation.settingsNavGraph
import com.hulicode.navigation.toolsNavGraph
import com.hulicode.feature.settings.domain.model.NavBarStyle
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.launch

/**
 * 根导航容器。
 *
 * [ModalNavigationDrawer] 放在 [NavHost] **外面**，使 Drawer 的生命周期独立于页面切换。
 *
 * 页面过渡统一走 [pageEnter] / [pageExit]。
 *
 * **注意**：终端页承载的是原生 TerminalView，历史上启用过渡曾导致「退出终端后立即点侧边栏白屏」——
 * 当时过渡期间新旧页面共存，旧页 dispose 把 softInputMode 切回 adjustResize 触发窗口重布局，
 * 与 Drawer 打开动画叠加后渲染管线中断。该路径已由 onCreate 统一设置 softInputMode 与
 * `rememberImeBottomInset` 的空 onDispose 兜住；若白屏复现，先把终端路由的过渡降级为 None 排除嫌疑。
 *
 * ViewModel 提升到这一层创建，以便 Drawer 内容和 AIChatPanel 共享同一实例。
 */
@Composable
fun AppNavigation(
    onboardingRepository: com.hulicode.feature.onboarding.data.OnboardingRepository,
    starPromptCoordinator: StarPromptCoordinator,
    agreementAccepted: Boolean,
    restoreSavedSession: Boolean,
    editorEditSessions: EditorEditSessionRegistry,
    visibleSessionTracker: VisibleSessionTracker,
    touchLockActive: Boolean = false,
    onEnterTouchLock: () -> Unit = {}
) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val expanded = isExpandedWidth()
    val leftDrawerBlocking = !expanded && drawerState.targetValue == DrawerValue.Open
    val scope = rememberCoroutineScope()

    // 用于判断当前路由：仅在聊天页允许 Drawer 手势。
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStackEntry?.destination?.route

    // 记录当前路由到全局，崩溃报告用它定位崩溃页面。
    LaunchedEffect(currentRoute) {
        AIEditorApp.currentRoute = currentRoute
    }

    // Activity 级别的 ViewModel——Drawer 和 AIChatPanel 共享同一个实例。
    val agentViewModel: AIAgentViewModel = hiltViewModel()
    // 编辑器标签/文档状态也挂在 Activity 层：手机聊天区与宽屏工作台共用，切视图/旋屏都不丢。
    val codeEditorViewModel: CodeEditorViewModel = hiltViewModel()
    val editorTabs by codeEditorViewModel.tabs.collectAsStateWithLifecycle()
    SideEffect { agentViewModel.configureSavedSessionRestore(restoreSavedSession) }
    val currentSessionId by agentViewModel.currentSessionId.collectAsStateWithLifecycle()
    LaunchedEffect(currentSessionId, currentRoute) {
        visibleSessionTracker.update(if (currentRoute == "chat") currentSessionId else null)
    }
    val pendingOpenSessionId by visibleSessionTracker.pendingOpenSessionId.collectAsStateWithLifecycle()
    LaunchedEffect(pendingOpenSessionId) {
        val sid = pendingOpenSessionId ?: return@LaunchedEffect
        agentViewModel.selectSession(sid)
        // launchSingleTop 只防栈顶重复：栈里已有 chat 时先退回它，避免堆叠多份 chat。
        if (currentRoute != "chat" && !navController.popBackStack("chat", inclusive = false)) {
            navController.navigate("chat") {
                popUpTo("home") { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
        visibleSessionTracker.consumePendingOpen()
    }
    val settingsViewModel: SettingsViewModel = hiltViewModel()
    val workspaceViewModel: WorkspaceViewModel = hiltViewModel()
    val projectToolsViewModel: ProjectToolsViewModel = hiltViewModel()
    val pluginsViewModel: PluginsViewModel = hiltViewModel()
    val installedPlugins by pluginsViewModel.plugins.collectAsStateWithLifecycle()
    val pluginLanguageTag = currentLanguageTag()
    // 入口直接从已加载的插件快照算，不在组合期读盘；顺序按插件显示名，重装后仍稳定。
    val pluginSlotEntries = remember(installedPlugins, pluginLanguageTag) {
        installedPlugins.filter { it.isActive }
            .sortedBy { it.displayName(pluginLanguageTag) }
            .flatMap { plugin ->
                plugin.content.uiEntries.map { entry ->
                    entry.copy(page = entry.page?.copy(pluginVersion = plugin.record.version))
                }
            }
    }
    val drawerPluginEntries = remember(pluginSlotEntries) {
        pluginSlotEntries.filter { it.slot == PluginUiSlots.DRAWER_FOOTER }
    }
    val headerPluginEntries = remember(pluginSlotEntries) {
        pluginSlotEntries.filter { it.slot == PluginUiSlots.CHAT_HEADER_MENU }
    }
    val welcomePluginEntries = remember(pluginSlotEntries) {
        pluginSlotEntries.filter { it.slot == PluginUiSlots.CHAT_WELCOME }
    }
    val sessionPluginEntries = remember(pluginSlotEntries) {
        pluginSlotEntries.filter { it.slot == PluginUiSlots.CHAT_SESSION_MENU }
    }
    val fileTreePluginEntries = remember(pluginSlotEntries) {
        pluginSlotEntries.filter { it.slot == PluginUiSlots.FILES_TREE_MENU }
    }
    val editorPluginEntries = remember(pluginSlotEntries) {
        pluginSlotEntries.filter { it.slot == PluginUiSlots.EDITOR_SELECTION_MENU }
    }
    val rightDrawerState = rememberEndDrawerState()

    // ── 首次启动引导 ──
    val onboardingStateHolder = remember { OnboardingStateHolder() }
    val onboardingUiState by onboardingStateHolder.state.collectAsStateWithLifecycle()
    val onboardingRegistry = remember { OnboardingTargetRegistry() }
    val onboardingScope = rememberCoroutineScope()
    val onboardingCoordinator = remember {
        OnboardingCoordinator(
            stateHolder = onboardingStateHolder,
            onPersist = { status ->
                onboardingRepository.markStatus(status)
            },
            onPersistStep = { status, step ->
                onboardingRepository.markProgress(status, step.name)
            },
            scope = onboardingScope
        )
    }
    var onboardingChecked by remember { mutableStateOf(false) }
    // 启动判断：IN_PROGRESS 则激活引导。
    LaunchedEffect(agreementAccepted) {
        if (!agreementAccepted) {
            onboardingChecked = false
            return@LaunchedEffect
        }
        val status = onboardingRepository.status()
        val step = com.hulicode.feature.onboarding.domain.OnboardingStep.entries
            .firstOrNull { it.name == onboardingRepository.step() }
            ?: com.hulicode.feature.onboarding.domain.OnboardingStep.OPEN_SIDEBAR
        onboardingCoordinator.initialize(status ?: OnboardingStatus.IN_PROGRESS, step)
        onboardingChecked = true
    }

    // 自动检查更新：首次进入主页时异步检测（开关开启，失败静默；间隔由状态持有者控制）
    LaunchedEffect(agreementAccepted) {
        if (agreementAccepted) settingsViewModel.checkUpdate(manual = false)
    }
    // App 从后台回到前台时再检查一次：间隔与并发由 UpdateCheckStateHolder 控制，避免只在进程首次启动时检查。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, agreementAccepted) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && agreementAccepted) {
                settingsViewModel.checkUpdate(manual = false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 左抽屉返回键不在此处注册：宿主在 NavHost 之前注册会被页面/NavHost
    // 后注册的返回处理抢先，对话页先退回对话列表、抽屉状态还开着残留盖在
    // 列表上（真机反馈，与右抽屉 15413ee 同因）。改到内容之后注册（见下方
    // ModalNavigationDrawer 之后），优先级高于页面返回、先关抽屉。
    LaunchedEffect(expanded) {
        if (expanded && (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open)) {
            drawerState.snapTo(DrawerValue.Closed)
        }
    }
    // 右抽屉返回键由 EndModalDrawer 在 content() 之后注册、优先于页面返回
    // 先关抽屉；这里再兜底：只要离开对话页（切 tab、进工具详情等），
    // 立即收起右抽屉，状态不跨页面残留盖到别的页面上。从工具详情返回
    // 时 returnFromToolDetail 会按 reopen 标记重新打开，不受影响。
    LaunchedEffect(currentRoute) {
        if (currentRoute != null && currentRoute != "chat" &&
            rightDrawerState.isOpenOrOpening
        ) {
            rightDrawerState.snapClose()
        }
        // 左抽屉同理：离开对话页立即收起，状态不跨页面残留盖到对话列表/
        // 其他页面上（返回键先关抽屉是主防线，这里兜底程序化切页）。
        if (currentRoute != null && currentRoute != "chat" && !expanded &&
            (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open)
        ) {
            drawerState.snapTo(DrawerValue.Closed)
        }
    }

    // 工作区切换与会话跳转需要的数据；侧栏其余数据由 ChatDrawerBody 自行订阅。
    val currentWorkspace by workspaceViewModel.current.collectAsStateWithLifecycle()
    val workspaceGroups by agentViewModel.workspaceSessionGroups.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        agentViewModel.refreshExternalSessions()
    }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) agentViewModel.refreshExternalSessions()
    }

    val latestExpanded = rememberUpdatedState(expanded)
    val sidebarCollapsedState = rememberSaveable { mutableStateOf(false) }
    var sidebarCollapsed by sidebarCollapsedState
    val permanentDrawer = expanded && !sidebarCollapsed
    val modalDrawerOpen = !expanded && drawerState.isOpen

    // 侧栏出现时刷一次文件列表：本地模式兼顾 inotify 漏事件，远程模式无 inotify 则完全靠它。
    // 不能直接盯 drawerState.isOpen：大屏常驻侧栏不走 ModalNavigationDrawer，drawerState 永远是 Closed；
    // 也不能只看「停在聊天页」：大屏侧栏收起后同样要能刷新。
    // 窄窗等抽屉开合动画停下来再刷，免得每次拉开 / 收起各触发一轮目录扫描。
    val drawerSettled = drawerState.currentValue == drawerState.targetValue
    val sidebarVisible = if (expanded) {
        currentRoute == "chat" && permanentDrawer
    } else {
        drawerSettled && drawerState.currentValue == DrawerValue.Open
    }
    LaunchedEffect(sidebarVisible) {
        if (sidebarVisible) agentViewModel.refreshBrowse()
    }

    // 右栏 / 手机内容区共用一个 paneKind：宽屏渲染完整工作台，窄屏只渲染 EDITOR，
    // 其余 kind 仍走各自全屏路由。宽度只改布局，不另存一份编辑器可见性，旋屏不会互相抢状态。
    val editorSurface = rememberEditorSurfaceState(
        latestExpanded = latestExpanded,
        hasEditorTabs = { editorTabs.isNotEmpty() }
    )
    // 聊天区与编辑器之间的切换用 SaveableStateHolder 接住列表/滚动等局部状态，
    // 隐藏的一侧完全离开组合，不抢 IME、点击与返回键。
    val homeStateHolder = rememberSaveableStateHolder()
    // 编辑器左上角「文件」入口：只发一次性请求，ChatDrawer 消费后清空，不在重进时反复强制切 Tab。
    var drawerFilesRequest by remember { mutableStateOf<Int?>(null) }
    val drawerBlocksEditorBack = leftDrawerBlocking || rightDrawerState.isOpenOrOpening
    // 右栏插件页只存 key，页面对象从插件快照重新解析；插件更新或卸载后不会继续用旧页面。
    val panePluginEntry = remember(pluginSlotEntries, editorSurface.panePluginKey) {
        pluginSlotEntries.firstOrNull { it.key == editorSurface.panePluginKey }
    }
    val panePluginPage = panePluginEntry?.page
    var activeSlotPage by remember { mutableStateOf<PluginPage?>(null) }
    var activeSlotContext by remember { mutableStateOf(PluginEntryContext()) }
    // 需要确认的动作入口：确认后再交给插件 runtime。
    var pendingPluginAction by remember { mutableStateOf<Pair<PluginUiEntry, PluginEntryContext>?>(null) }

    LaunchedEffect(editorTabs.isEmpty()) {
        if (editorTabs.isEmpty()) editorSurface.closeEditorSurface()
    }

    // 切工作区前统一确认打开的文件，再选中目标会话。
    val context = LocalContext.current
    val workspaceNavigation = remember {
        WorkspaceNavigationStateHolder(
            agentViewModel = agentViewModel,
            workspaceViewModel = workspaceViewModel,
            codeEditorViewModel = codeEditorViewModel,
            context = context,
            currentWorkspace = { currentWorkspace },
            workspaceGroups = { workspaceGroups },
            revealChatOnPhone = { editorSurface.revealChatOnPhone() }
        )
    }

    WorkspaceSwitchConfirmDialog(workspaceNavigation)

    WorkspaceSidebarDialogHost(
        dialog = workspaceNavigation.workspaceSidebarDialog,
        viewModel = workspaceViewModel,
        isWorkspaceBusy = { ws -> agentViewModel.isWorkspaceBusy(ws.ref, ws.path) },
        onWorkspaceAdded = { ws -> workspaceNavigation.requestWorkspaceNavigation(WorkspaceNavigation(ws.ref, ws.path)) },
        onDialogChange = { workspaceNavigation.workspaceSidebarDialog = it },
        onDismiss = { workspaceNavigation.workspaceSidebarDialog = null }
    )

    // 编辑器的保存/工作区切换确认挂在根节点：即使聊天视图当前没有渲染编辑器，也能完成 guard。
    EditorDocumentDialogs(viewModel = codeEditorViewModel)

    // 右栏打开时返回键先收起它。限定聊天页：其他页面右栏不渲染，不能在那里吞掉返回事件。
    // 抽屉打开/打开中的优先级由各页面 BackHandler 的 enabled 条件保证（见 drawerBlocksEditorBack）。
    BackHandler(
        enabled = expanded && currentRoute == "chat" &&
            editorSurface.paneKind != WorkbenchPaneKind.NONE && !drawerBlocksEditorBack
    ) {
        if (editorSurface.paneKind == WorkbenchPaneKind.EDITOR) editorSurface.closeEditorSurface() else editorSurface.paneKind = WorkbenchPaneKind.NONE
    }

    // 大屏常驻侧栏展开时，返回键先收起侧栏而不是直接退出应用（与窄窗抽屉的返回键行为对齐）。
    // 右抽屉/左抽屉打开时让位给抽屉关闭，不能抢返回事件。
    // 优先级：右抽屉 > 右栏 pane > 常驻侧栏。pane 打开时侧栏不抢返回，
    // 否则一次返回先收侧栏、pane 还留着，与视觉层级相反。
    BackHandler(
        enabled = permanentDrawer && currentRoute == "chat" &&
            editorSurface.paneKind == WorkbenchPaneKind.NONE &&
            !rightDrawerState.isOpenOrOpening && !drawerState.isOpen
    ) {
        sidebarCollapsed = true
    }

    // 打开文件：大屏进右栏，手机/竖屏在 chat 主页内容区切到编辑器。
    // 用 remember 固定回调：NavHost 里独立 Git 页可能在旋转后仍持有旧组合，不能捕获旧 expanded。
    val openFile: (String, Int) -> Unit = remember {
        { filePath: String, line: Int ->
            codeEditorViewModel.openFile(filePath, line)
            // 从独立 Git 等路由打开差异时不堆叠新的 chat：无论当前宽度，都退回现有 chat 再显示编辑器。
            if (navController.currentDestination?.route != "chat") {
                if (!navController.popBackStack("chat", inclusive = false)) {
                    // 必须走底部栏的标准 tab 导航（popUpTo home + save/restore），
                    // 不能把 chat 直接压在 files 等 tab 之上：否则之后点「文件」时
                    // popUpTo home 的 saveState 会把 files+chat 整栈存下，
                    // restoreState 又把整栈恢复回来，点文件永远跳回对话/编辑器，
                    // 文件页再也打不开。
                    navController.navigate("chat") {
                        popUpTo("home") { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            }
            if (codeEditorViewModel.tabs.value.isNotEmpty()) editorSurface.paneKind = WorkbenchPaneKind.EDITOR
            if (!latestExpanded.value && (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open)) {
                scope.launch { drawerState.close() }
            }
        }
    }

    // 编辑器左上角文件入口：打开现有「文件」Tab；常驻侧栏仅展开，不重建内部状态。
    val openFileDrawer: () -> Unit = remember {
        {
            drawerFilesRequest = (drawerFilesRequest ?: 0) + 1
            if (latestExpanded.value) sidebarCollapsed = false else scope.launch { drawerState.open() }
        }
    }

    // 文件树里点开的图片走根节点的查看器；聊天面板自带一个，两层互不影响。
    val drawerImageViewerState = rememberImageViewerState()
    val drawerDecodeSpec = rememberViewerDecodeSpec()
    val drawerImageLoad = remember(agentViewModel.fileAccess, drawerDecodeSpec) {
        chatImageLoader(agentViewModel.fileAccess, drawerDecodeSpec.maxEdge, drawerDecodeSpec.maxPixels)
    }

    // 终端 / Git：大屏在右栏内开合切换，窄窗跳全屏页。
    val openWorkbench: (WorkbenchPaneKind) -> Unit = { target ->
        if (expanded) {
            val next = if (editorSurface.paneKind == target) WorkbenchPaneKind.NONE else target
            // 切换工作台只改可见区域，不再因单文件脏状态弹离开确认，也不关闭编辑器标签。
            editorSurface.paneKind = next
        } else {
            val route = when (target) {
                WorkbenchPaneKind.TERMINAL -> "terminal"
                WorkbenchPaneKind.GIT -> "git"
                WorkbenchPaneKind.CREDENTIALS -> "credentialsOnly"
                WorkbenchPaneKind.BROWSER -> "browser"
                else -> "chat"
            }
            // 连点/退场期重复点击不能把同一工具页叠两层（返回会误弹下层）：
            // 已在该页直接忽略，并 launchSingleTop 兜底。
            if (navController.currentDestination?.route != route) {
                navController.navigate(route) { launchSingleTop = true }
            }
        }
    }

    // 插件槽位入口：页面进右栏或全屏；提示词填草稿；动作交给插件 runtime。
    val openPluginEntryPage: (PluginUiEntry, PluginEntryContext) -> Unit = { entry, context ->
        val page = entry.page
        if (page != null) {
            if (rightDrawerState.isOpen) scope.launch { rightDrawerState.close() }
            if (drawerState.isOpen) scope.launch { drawerState.close() }
            if (expanded && currentRoute == "chat") {
                activeSlotPage = null
                activeSlotContext = PluginEntryContext()
                editorSurface.panePluginKey = entry.key
                editorSurface.panePluginContext = context
                editorSurface.paneKind = WorkbenchPaneKind.PLUGIN
            } else {
                activeSlotPage = page
                activeSlotContext = context
            }
        }
    }
    val showPluginActionResult: (PluginEntryContext, PluginUiActionResult) -> Unit = { entryContext, result ->
        if (!result.message.isNullOrBlank()) {
            Toast.makeText(context, result.message, Toast.LENGTH_SHORT).show()
        }
        if (result.edits.isNotEmpty()) {
            val message = when (editorEditSessions.apply(
                entryContext.editorSessionId, entryContext.documentVersion, result.edits
            )) {
                EditorEditSessionRegistry.ApplyResult.APPLIED -> null
                EditorEditSessionRegistry.ApplyResult.STALE -> R.string.plugin_action_stale_edits
                EditorEditSessionRegistry.ApplyResult.INVALID -> R.string.plugin_action_invalid_edits
                EditorEditSessionRegistry.ApplyResult.NO_SESSION -> R.string.plugin_action_no_editor
            }
            message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
        }
    }
    val runPluginAction: (PluginUiEntry, PluginEntryContext) -> Unit = { entry, entryContext ->
        pluginsViewModel.runUiAction(entry, entryContext) { result ->
            showPluginActionResult(entryContext, result)
        }
    }
    // 文件树/编辑器给的是当前执行环境的真实路径，插件直接交给 fs.* 即可。
    val runPluginEntry: (PluginUiEntry, PluginEntryContext) -> Unit = { entry, context ->
        if (drawerState.isOpen) scope.launch { drawerState.close() }
        val entryContext = context
        when (entry.kind) {
            PluginUiEntryKind.PAGE -> openPluginEntryPage(entry, entryContext)
            PluginUiEntryKind.DATA -> Unit
            PluginUiEntryKind.ACTION -> {
                val actionContext = if (entryContext.sessionId == null) {
                    entryContext.copy(sessionId = agentViewModel.currentSessionId.value)
                } else {
                    entryContext
                }
                if (entry.confirm) {
                    pendingPluginAction = entry to actionContext
                } else {
                    runPluginAction(entry, actionContext)
                }
            }
        }
    }

    // 插件停用 / 卸载或更新后，右栏与全屏页都不能继续抱着旧页面。
    LaunchedEffect(pluginSlotEntries, editorSurface.panePluginKey) {
        val entry = pluginSlotEntries.firstOrNull { it.key == editorSurface.panePluginKey }
        if (editorSurface.paneKind == WorkbenchPaneKind.PLUGIN && entry?.page == null) {
            editorSurface.paneKind = WorkbenchPaneKind.NONE
            editorSurface.panePluginContext = PluginEntryContext()
        }
    }
    LaunchedEffect(pluginSlotEntries, activeSlotPage) {
        val active = activeSlotPage ?: return@LaunchedEffect
        if (pluginSlotEntries.none { it.page?.key == active.key && it.cacheKey == active.cacheKey }) {
            activeSlotPage = null
            activeSlotContext = PluginEntryContext()
        }
    }

    val openGroupChat: () -> Unit = {
        if (navController.currentDestination?.route != "group_chat") {
            navController.navigate("group_chat") { launchSingleTop = true }
        }
    }

    // 侧栏内容：modal 抽屉与大屏常驻栏共用同一份，不在两处重复几十行参数。
    val drawerBody: @Composable (Boolean) -> Unit = { animationsEnabled ->
        ChatDrawerBody(
            animationsEnabled = animationsEnabled,
            agentViewModel = agentViewModel,
            workspaceViewModel = workspaceViewModel,
            settingsViewModel = settingsViewModel,
            navController = navController,
            drawerState = drawerState,
            scope = scope,
            modalDrawerOpen = modalDrawerOpen,
            currentWorkspace = currentWorkspace,
            workspaceGroups = workspaceGroups,
            workspaceNavigation = workspaceNavigation,
            revealChatOnPhone = { editorSurface.revealChatOnPhone() },
            openWorkbench = openWorkbench,
            openGroupChat = openGroupChat,
            openFile = openFile,
            imageViewerState = drawerImageViewerState,
            drawerFilesRequest = drawerFilesRequest,
            onOpenFilesRequestHandled = { drawerFilesRequest = null },
            drawerPluginEntries = drawerPluginEntries,
            sessionPluginEntries = sessionPluginEntries,
            fileTreePluginEntries = fileTreePluginEntries,
            pluginLanguageTag = pluginLanguageTag,
            runPluginEntry = runPluginEntry
        )
    }

    var reopenRightDrawerOnDetailBack by remember { mutableStateOf(false) }

    // 从右侧工具抽屉进入详情时，返回后恢复抽屉与列表位置；从全部工具页进入则不恢复。
    val returnFromToolDetail: () -> Unit = {
        // 退场期重复返回只处理一次，不能误弹详情页下层。
        if (navController.currentDestination?.route?.startsWith("plugin_tool_detail") == true) {
            if (reopenRightDrawerOnDetailBack) {
                reopenRightDrawerOnDetailBack = false
                scope.launch { rightDrawerState.open() }
            }
            navController.popBackStack()
        }
    }

    // 底部导航五栏（首页/对话/群聊/文件/设置）：打开默认首页，点对话进选择对话页
    // （选已有或新建后进详情），点群聊进群聊列表；切换保状态不丢对话运行。
    val currentTab = MainTab.fromRoute(currentRoute)
    val agentStates by agentViewModel.agentStates.collectAsStateWithLifecycle()
    val navBarStyle by settingsViewModel.navBarStyle.collectAsStateWithLifecycle()
    // 只读布尔：直接读 ime inset 数值会让整个导航树随键盘动画逐帧重组，
    // 全局液态玻璃下再叠每卡折射采样，弹出/收起都卡。derivedStateOf
    // 仅在键盘显隐翻转时重组。
    val imeDensity = LocalDensity.current
    // WindowInsets.ime 是 @Composable getter，必须在组合上下文读取后
    // 再捕获进 derivedStateOf，不能在 lambda 里直接读（编译错误）。
    val imeInsets = WindowInsets.ime
    val imeVisible by remember(imeInsets, imeDensity) {
        derivedStateOf { imeInsets.getBottom(imeDensity) > 0 }
    }
    var homeReselectSignal by remember { mutableStateOf(0) }
    var chatPickerReselectSignal by remember { mutableStateOf(0) }
    var subTabBarPageOpen by remember { mutableStateOf(false) }
    // 群聊详情打开时隐藏主底部栏，与对话详情同规则；群聊列表页显示并高亮「群聊」。
    var groupChatDetailOpen by remember { mutableStateOf(false) }
    val settingsReselectSignalState = remember { mutableStateOf(0) }
    // 进对话详情：栈里已有 chat 就退回它（不堆叠），否则压在当前页之上
    // （从选择页进时返回键回选择页，从首页最近会话进时返回键回首页）。
    val openChatDetail: () -> Unit = {
        // 手机上详情页与编辑器二选一：从选择页/首页进对话要露聊天面，不能还停在编辑器。
        editorSurface.revealChatOnPhone()
        if (navController.currentDestination?.route != "chat") {
            if (!navController.popBackStack("chat", inclusive = false)) {
                navController.navigate("chat") {
                    launchSingleTop = true
                    restoreState = true
                }
            }
        }
    }
    val selectTab: (MainTab) -> Unit = { tab ->
        when {
            // 对话 tab 永远落在选择页：在详情页点它退回选择页，
            // 在其他 tab 点它切到选择页（不恢复保存栈，免得恢复出选择页+详情整栈），
            // 已在选择页则滚回顶部。
            tab == MainTab.CHAT -> {
                if (currentRoute == "chat_picker") {
                    chatPickerReselectSignal++
                } else if (!navController.popBackStack("chat_picker", inclusive = false)) {
                    navController.navigate("chat_picker") {
                        popUpTo("home") { saveState = true }
                        launchSingleTop = true
                        restoreState = false
                    }
                }
            }
            tab != currentTab -> {
                navController.navigate(tab.route) {
                    popUpTo("home") { saveState = true }
                    launchSingleTop = true
                    // 文件页不恢复保存栈：旧版本打开文件曾把 chat 压在 files 之上，
                    // 保存栈里可能残留 files+chat，恢复会让点「文件」跳回对话。
                    // 文件树状态都在 ViewModel 里，文件页本身无须恢复。
                    restoreState = tab != MainTab.FILES
                }
            }
            else -> {
                // 重选当前 tab：文件刷新、首页滚顶、设置回菜单根（对话已在上面处理）。
                when (tab) {
                    MainTab.CHAT -> Unit
                    // 群聊详情页主栏隐藏点不到；列表页重选不做额外动作（不丢已选群状态）。
                    MainTab.GROUP_CHAT -> Unit
                    MainTab.FILES -> agentViewModel.refreshBrowse()
                    MainTab.HOME -> homeReselectSignal++
                    MainTab.SETTINGS -> settingsReselectSignalState.value++
                }
            }
        }
    }
    // 首次引导的目标在对话详情/设置页：引导激活时若停在首页，直接进对话详情（不经选择页）。
    LaunchedEffect(onboardingUiState.active, currentRoute) {
        if (onboardingUiState.active && currentRoute == "home") openChatDetail()
    }

    // 页面主体（NavHost）：大屏放进 Row 的右侧，窄窗放进 modal 抽屉容器里。
    val navBody: @Composable () -> Unit = {
      // 三种风格统一悬浮居中胶囊覆盖在内容上（液态玻璃另在内容层录入 backdrop
      // 真折射背景，Kyant0/AndroidLiquidGlass 的 layerBackdrop + drawBackdrop 配对用法）。
      // 悬浮覆盖层下五栏页面统一按栏高 + 系统导航条留底距，
      // 否则首页/文件最后一项、对话输入框会被栏挡住点不到。
      // 设置页例外：菜单视口直达屏幕最底部，选项从底边（胶囊后方）滑出，
      // 不再像从导航栏上沿冒出来；底距改传进设置页作菜单末尾内容内边距，
      // 滚到底时「关于」仍能滑到胶囊上方完整露出。
      val groupChatDetail = currentRoute == "group_chat" && groupChatDetailOpen
      val showBottomBar = currentTab != null && currentRoute != "chat" && !groupChatDetail && !imeVisible && !onboardingUiState.active &&
          // 自带子导航栏的页面（供应商编辑「配置 / 模型」、连接与同步
          // 「连接配置 / 挂载目录 / 内置FTP」）隐藏主导航，避免两栏叠挡；
          // 大屏双栏下主胶囊居中于全宽、子胶囊居中于详情区，几何上仍重叠，
          // 故不分宽窄一律隐藏。
          !subTabBarPageOpen
      // backdrop 录入层只跟导航栏风格走，键盘弹起时不摘：摘掉全屏 layerBackdrop 与
      // 玻璃栏卸载、视口留距跳变挤在键盘动画同一帧，暂停结算/列表重建再撞上来时
      // 容易触发 backdrop 的 RenderThread 崩溃（表现为点输入框弹键盘瞬间闪退）。
      // 键盘期间只隐藏玻璃栏本体并收回留距，录入层保持挂载，键盘收起直接复用。
      // 对话详情与自带子导航栏的页面不显示主底栏，backdrop 无人采样：不再挂全屏录入层，
      // 否则长思考流式输出时整屏每帧离屏重录，弹键盘逐帧位移时最容易卡死/闪退。
      // 摘层发生在导航切换帧而非键盘动画帧，不触碰上面「键盘时不摘层」的防崩口径。
      // 全局液态玻璃强制主栏液态：backdrop 录入条件同步放行，否则主栏无背景可折射退回普通胶囊。
      // 全局 MIUI 优先于导航风格与全局液态玻璃（MainBottomBar 同口径）：
      // MIUI 时主栏是纯色胶囊，不再挂全屏 backdrop 录入层白耗性能。
      val liquidGlassBackdrop = currentTab != null && currentRoute != "chat" && !groupChatDetail &&
          !subTabBarPageOpen && !onboardingUiState.active &&
          !com.hulicode.core.theme.LocalMiuiGlobal.current &&
          (navBarStyle == NavBarStyle.LIQUID_GLASS ||
              com.hulicode.core.theme.LocalLiquidGlassGlobal.current)
      val liquidGlass = showBottomBar && liquidGlassBackdrop
      val density = LocalDensity.current
      val navigationBarInset = with(density) {
          WindowInsets.navigationBars.getBottom(density).toDp()
      }
      // 键盘弹出时玻璃栏隐藏、底距收回：留距必须随键盘动画渐变收回，
      // 一帧清零会让内容先跳一截再被键盘顶起。录入层仍保持挂载（见上）。
      val bottomClearance by animateDpAsState(
          targetValue = if (showBottomBar) {
              floatingBottomBarClearance(navigationBarInset, density.fontScale)
          } else {
              0.dp
          },
          // 键盘弹出时底距直接清零跟随 IME inset，不再另跑 250ms 动画
          // 逐帧改 LocalBottomBarClearance 引发各页列表重组与键盘动画打架；
          // 键盘收起后底栏回来仍走渐变。
          animationSpec = if (imeVisible) snap() else tween(durationMillis = 250),
          label = "floating-bottom-bar-clearance"
      )
      // backdrop 底色强制不透明且随深浅色重建：此前 pageBackground 在玻璃/自定义
      // 背景下 alpha=0，切深浅色时旧层残留透出；key 变化整层重录清残留。
      val pageBackground = MaterialTheme.colorScheme.background
      val backdrop = androidx.compose.runtime.key(pageBackground) {
          rememberLayerBackdrop {
              drawRect(pageBackground)
              drawContent()
          }
      }
      // 录入层重录保活：layerBackdrop 节点只在自身 draw 时把内容录进
      // GraphicsLayer；设置页 verticalScroll / 列表滚动在子层内平移，
      // 不触发祖先录入节点重绘，采样层停在滚动前旧帧，导航栏后方
      // 模糊内容与实际滑过的内容脱节、看起来模糊消失（真机反馈）。
      // 手势活跃期（按下/移动后 1.5 秒，覆盖松手惯性滑动）逐帧递增
      // frameTick 并在录入层外层 drawWithContent 读取，强制整层重绘
      // 连带录入节点重录；静止时不跑帧、不额外耗电。
      var backdropActiveUntilMs by remember { mutableLongStateOf(0L) }
      var backdropFrameTick by remember { mutableIntStateOf(0) }
      LaunchedEffect(liquidGlassBackdrop) {
          if (!liquidGlassBackdrop) return@LaunchedEffect
          var frame = 0
          while (true) {
              withFrameNanos {
                  // 限 30fps 重录：全屏 GraphicsLayer 逐帧重录内存 churn 大，
                  // 隔帧足够模糊跟随滚动，降 OOM/RenderThread 压力。
                  if (++frame % 2 == 0 &&
                      android.os.SystemClock.uptimeMillis() < backdropActiveUntilMs) {
                      backdropFrameTick++
                  }
              }
          }
      }
      Box(modifier = Modifier.fillMaxSize()) {
      // 胶囊占高下发给各页：视口铺到最底部、内容从胶囊后方滑出，
      // 各滚动列表把这段高度加进底部内容内边距（LocalBottomBarClearance）。
      CompositionLocalProvider(LocalBottomBarClearance provides bottomClearance) {
      Column(
          modifier = Modifier.fillMaxSize()
              .then(
                  if (liquidGlassBackdrop) {
                      Modifier
                          // Initial pass 只观察不消费：滚动/点击照常，
                          // 仅刷新录入层活跃期（见 backdropFrameTick）。
                          .pointerInput(Unit) {
                              awaitEachGesture {
                                  while (true) {
                                      val event = awaitPointerEvent(PointerEventPass.Initial)
                                      if (event.changes.any { it.pressed }) {
                                          backdropActiveUntilMs =
                                              android.os.SystemClock.uptimeMillis() + 600L
                                      }
                                      if (event.changes.none { it.pressed }) break
                                  }
                              }
                          }
                          .drawWithContent {
                              // 读取 frameTick 建立重绘依赖：活跃期逐帧
                              // 重绘本层，内层 layerBackdrop 随之重录。
                              backdropFrameTick
                              drawContent()
                          }
                          .layerBackdrop(backdrop)
                  } else Modifier
              )
      ) {
        Box(modifier = Modifier.weight(1f)) {
        NavHost(
            navController = navController,
            startDestination = "home",
            // 过渡期间退场页会向左移出自身区域，大屏下不夹住会画到左侧常驻会话侧栏上。
            modifier = Modifier.fillMaxSize().clipToBounds(),
            enterTransition = { pageEnter(forward = true) },
            exitTransition = { pageExit(forward = true) },
            popEnterTransition = { pageEnter(forward = false) },
            popExitTransition = { pageExit(forward = false) }
        ) {
            composable("home") {
                HomeScreen(
                    settingsViewModel = settingsViewModel,
                    agentViewModel = agentViewModel,
                    reselectSignal = homeReselectSignal,
                    onOpenSession = { sessionId ->
                        agentViewModel.selectSession(sessionId)
                        openChatDetail()
                    }
                )
            }
            // 对话 tab 落地页：选择已有对话或新建对话，选中后才进对话详情。
            composable("chat_picker") {
                val isLoadingSessions by agentViewModel.isLoadingSessions
                    .collectAsStateWithLifecycle()
                ChatPickerScreen(
                    workspaceGroups = workspaceGroups,
                    currentSessionId = currentSessionId,
                    agentStates = agentStates,
                    sessionsLoading = isLoadingSessions,
                    reselectSignal = chatPickerReselectSignal,
                    onOpenSession = { session ->
                        val group = workspaceNavigation.groupForSession(session)
                        if (group != null) {
                            // 跨工作区先切工作区（可能弹停会话/脏文件确认），
                            // 确认放行后才跳详情，取消就留在选择页。
                            workspaceNavigation.requestWorkspaceNavigation(
                                WorkspaceNavigation(group.ref, group.path, sessionId = session.id)
                            ) { openChatDetail() }
                        } else {
                            agentViewModel.selectSession(session.id)
                            openChatDetail()
                        }
                    },
                    // 与侧边栏共用同一置顶/删除状态与二次确认口径（见 ChatPickerScreen）。
                    onTogglePin = { agentViewModel.togglePinSession(it.id) },
                    onDelete = { session, deleteRepo ->
                        agentViewModel.deleteSession(session.id, deleteRepo)
                    },
                    onNewSession = {
                        val group = workspaceGroups.firstOrNull {
                            it.ref == currentWorkspace?.ref
                        }
                        if (group != null) {
                            workspaceNavigation.requestWorkspaceNavigation(
                                WorkspaceNavigation(group.ref, group.path, newSession = true)
                            ) { openChatDetail() }
                        } else {
                            agentViewModel.newSession()
                            openChatDetail()
                        }
                    }
                )
            }
            composable("files") {
                FilesScreen(
                    agentViewModel = agentViewModel,
                    workspaceViewModel = workspaceViewModel,
                    scope = scope,
                    imageViewerState = drawerImageViewerState,
                    openFile = openFile,
                    fileTreePluginEntries = fileTreePluginEntries,
                    pluginLanguageTag = pluginLanguageTag,
                    runPluginEntry = runPluginEntry
                )
            }
            chatNavGraph(
                ChatNavGraphState(
                    agentViewModel = agentViewModel,
                    settingsViewModel = settingsViewModel,
                    workspaceViewModel = workspaceViewModel,
                    codeEditorViewModel = codeEditorViewModel,
                    pluginsViewModel = pluginsViewModel,
                    editorEditSessions = editorEditSessions,
                    editorSurface = editorSurface,
                    expanded = expanded,
                    sidebarCollapsed = sidebarCollapsedState,
                    drawerState = drawerState,
                    scope = scope,
                    onEnterTouchLock = onEnterTouchLock,
                    pluginLanguageTag = pluginLanguageTag,
                    headerPluginEntries = headerPluginEntries,
                    welcomePluginEntries = welcomePluginEntries,
                    editorPluginEntries = editorPluginEntries,
                    panePluginPage = panePluginPage,
                    drawerBlocksEditorBack = drawerBlocksEditorBack,
                    openFile = openFile,
                    openFileDrawer = openFileDrawer,
                    openWorkbench = openWorkbench,
                    runPluginEntry = runPluginEntry,
                    onboardingUiState = onboardingUiState,
                    onboardingCoordinator = onboardingCoordinator,
                    homeStateHolder = homeStateHolder
                )
            )
            settingsNavGraph(
                navController = navController,
                settingsViewModel = settingsViewModel,
                agentViewModel = agentViewModel,
                workspaceNavigation = workspaceNavigation,
                onboardingRepository = onboardingRepository,
                onboardingCoordinator = onboardingCoordinator,
                onboardingUiStateFlow = onboardingStateHolder.state,
                starPromptCoordinator = starPromptCoordinator,
                expanded = expanded,
                scope = scope,
                drawerState = drawerState,
                revealChatOnPhone = { editorSurface.revealChatOnPhone() },
                reselectSignalState = settingsReselectSignalState,
                onSubTabBarPageVisibleChanged = { subTabBarPageOpen = it }
            )
            toolsNavGraph(
                navController = navController,
                openFile = openFile
            )
            pluginNavGraph(
                navController = navController,
                projectToolsViewModel = projectToolsViewModel,
                pluginsViewModel = pluginsViewModel,
                returnFromToolDetail = returnFromToolDetail
            )
            groupChatNavGraph(
                navController,
                onDetailOpenChanged = { groupChatDetailOpen = it }
            )
        }
        }
      }
      // 底部栏只在五栏主页面显示（对话/群聊详情隐藏），键盘弹起时收起不挤输入框。
      // 引导期间隐藏底栏：首页/文件在引导期不可达，避免跳出引导流程。
      // 三种风格都是悬浮覆盖层，内容从胶囊两侧/下方透出。
      // 主栏采样合并层：静态背景图 + 页面内容；只采内容时底色不透明白被采样成实心白胶囊。
      val glassBgBackdrop = com.hulicode.core.ui.LocalGlassBackdrop.current
      // 无条件调用 rememberCombinedBackdrop：条件调用在背景层开关切换时槽位错位会崩。
      val combinedBarBackdrop = rememberCombinedBackdrop(glassBgBackdrop ?: backdrop, backdrop)
      // 无静态背景层时只采内容一层：此前 combined(backdrop, backdrop)
      // 同层叠两次，背景层有无（背景图加载/开关切换）会让主栏明暗与
      // 折射流光跳变，表现为有时有有时没有。
      val mainBarBackdrop = if (glassBgBackdrop != null) combinedBarBackdrop else backdrop
      if (showBottomBar) {
          Box(modifier = Modifier.align(Alignment.BottomCenter)) {
              MainBottomBar(
                  current = currentTab,
                  chatRunning = isChatRunning(agentStates),
                  style = navBarStyle,
                  onSelect = selectTab,
                  backdrop = if (liquidGlass) mainBarBackdrop else null
              )
          }
      }
      }
      }
    }

    val projectToolsListState = rememberLazyListState()

    val rightDrawerSheet: @Composable () -> Unit = {
        ProjectToolsDrawerSheet(
            projectToolsViewModel = projectToolsViewModel,
            listState = projectToolsListState,
            navController = navController,
            rightDrawerState = rightDrawerState,
            scope = scope,
            onToolDetailOpened = { reopenRightDrawerOnDetailBack = true }
        )
    }

    CompositionLocalProvider(
        LocalOnboardingTargetRegistry provides onboardingRegistry,
        LocalImageViewer provides drawerImageViewerState,
        // 页面内子导航栏（供应商编辑、连接与同步等）跟随外观设置的导航栏风格。
        LocalFloatingTabBarStyle provides when (navBarStyle) {
            NavBarStyle.DEFAULT -> FloatingTabBarStyle.DEFAULT
            NavBarStyle.LIQUID_GLASS -> FloatingTabBarStyle.LIQUID_GLASS
            NavBarStyle.MIUI -> FloatingTabBarStyle.MIUI
        }
    ) {
    Box(modifier = Modifier.fillMaxSize()) {
    // 文件树里点开的图片走这个查看器；聊天面板自带一个，两层互不影响。
    ImageViewerHost(state = drawerImageViewerState, load = drawerImageLoad)
    if (expanded) {
        // 大屏左侧会话侧栏常驻，不走 ModalNavigationDrawer；右侧工具抽屉仍用 Modal 覆盖内容区。
        // 侧栏只在聊天页展开，且可以被左上角按钮收起：设置页自己就是「菜单 + 详情」两栏，
        // 外面再套一层会话侧栏就成了三栏。
        // 宽度走补间而不是直接增删，否则右侧区域宽度突变，切页时会明显闪一下，收起侧栏也会很生硬；
        // 时长与页面过渡取同一个值，两段动画同时收尾。
        val sidebarWidth by animateDpAsState(
            targetValue = if (currentRoute == "chat" && !sidebarCollapsed) drawerWidth() else 0.dp,
            animationSpec = tween(durationMillis = PAGE_MOTION_MS),
            label = "sidebar-width"
        )
        // 侧栏完全收起后整棵子树离开组合，要拿 SaveableStateHolder 接住内部状态，
        // 否则每次从设置页回来 tab 都跳回「会话」、文件树滚动位置也丢。
        val sidebarStateHolder = rememberSaveableStateHolder()
        Row(modifier = Modifier.fillMaxSize()) {
            if (sidebarWidth > 0.dp) {
                Box(
                    modifier = Modifier
                        .width(sidebarWidth)
                        .fillMaxHeight()
                        .clipToBounds()
                ) {
                    // 内容按完整宽度渲染再裁剪：收起过程中不去重排侧栏内部布局。
                    Box(
                        modifier = Modifier
                            .width(drawerWidth())
                            .fillMaxHeight()
                            // 不垫容器色：ChatDrawer 自带单层材质，再垫一层
                            // 近不透明容器色会把壁纸合成到几乎看不见。
                    ) {
                        sidebarStateHolder.SaveableStateProvider("chat-sidebar") {
                            drawerBody(currentRoute == "chat" && sidebarWidth > 0.dp)
                        }
                    }
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Box(modifier = Modifier.weight(1f)) {
                EndModalDrawer(
                    state = rightDrawerState,
                    // 编辑态禁用手势：右半屏起手会抢编辑器的选区拖动。
                    gesturesEnabled = currentRoute == "chat" && editorSurface.paneKind != WorkbenchPaneKind.EDITOR,
                    drawerWidth = drawerWidth(),
                    drawerContent = { rightDrawerSheet() }
                ) {
                    navBody()
                }
            }
        }
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            // 仅在聊天页启用手势滑出；其他页面禁止（但已打开时始终可关闭）。
            // 聊天页允许左缘滑出侧栏；编辑态只通过左上菜单打开，避免抢编辑器横向滑动。
            // 抽屉已经打开时仍保留手势关闭。
            gesturesEnabled = (currentRoute == "chat" && editorSurface.paneKind != WorkbenchPaneKind.EDITOR) ||
                drawerState.isOpen,
            drawerContent = {
                ModalDrawerSheet(
                    drawerShape = RectangleShape,
                    // 左抽屉高不透明：settingsPageBackground 在玻璃/自定义背景下
                    // alpha=0，抽屉透明底与下层对话文字重叠（P0）；容器玻璃档
                    // alpha=DRAWER_GLASS_ALPHA 非全不透，靠 ChatDrawer 面层 tint 保可读。
                    // 容器透明：ChatDrawer 自带单层玻璃/MIUI/默认材质，此前
                    // 容器 0.92 再叠抽屉磨砂面合成近实心白，壁纸透不出。
                    drawerContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    drawerTonalElevation = 0.dp,
                    // Sheet 默认自带 statusBars insets：顶部状态栏区只有容器色
                    // 一块白底，抽屉面层玻璃从状态栏下方才开始（真机截图）。
                    // 清掉后玻璃面延伸到屏顶，内容区由 ChatDrawer 自身的
                    // systemBars top padding 避开状态栏，不重叠。
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    modifier = Modifier.width(drawerWidth())
                ) {
                    drawerBody(
                        drawerState.currentValue == DrawerValue.Open ||
                            drawerState.targetValue == DrawerValue.Open
                    )
                }
            }
        ) {
            EndModalDrawer(
                state = rightDrawerState,
                // 编辑态禁用手势：右半屏起手会抢编辑器的选区拖动。
                gesturesEnabled = currentRoute == "chat" && editorSurface.paneKind != WorkbenchPaneKind.EDITOR,
                drawerWidth = drawerWidth(),
                drawerContent = { rightDrawerSheet() }
            ) {
                navBody()
            }
        }
    }

    // 左抽屉返回键先关抽屉、不退页面：在 NavHost 内容之后注册，优先级
    // 高于页面/NavHost 返回处理（同右抽屉 EndModalDrawer 修法）；其后
    // 注册的插件页/弹窗返回处理仍可先处理自身层级。正在关闭不再吞返回。
    BackHandler(enabled = leftDrawerBlocking) {
        scope.launch { drawerState.close() }
    }

    // 插件槽位页的全局宿主：侧栏与顶栏入口共用；大屏聊天页走右栏，设置页在自身分栏内渲染。
    activeSlotPage?.let { page ->
        PluginPageHost(
            page = page,
            languageTag = pluginLanguageTag,
            pluginsViewModel = pluginsViewModel,
            onClose = {
                activeSlotPage = null
                activeSlotContext = PluginEntryContext()
            },
            modifier = Modifier.fillMaxSize(),
            context = {
                if (activeSlotContext.sessionId == null) {
                    activeSlotContext.copy(sessionId = agentViewModel.currentSessionId.value)
                } else {
                    activeSlotContext
                }
            }
        )
    }

    pendingPluginAction?.let { (entry, actionContext) ->
        AppAlertDialog(
            containerColor = opaqueOverlayColor(),
            onDismissRequest = { pendingPluginAction = null },
            title = { Text(stringResource(R.string.plugins_action_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.plugins_action_confirm_message,
                        entry.title.resolve(pluginLanguageTag)
                    )
                )
            },
            confirmButton = {
                AppTextButton(onClick = {
                    pendingPluginAction = null
                    runPluginAction(entry, actionContext)
                }) { Text(stringResource(R.string.common_confirm)) }
            },
            dismissButton = {
                AppTextButton(onClick = { pendingPluginAction = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    // 检查更新弹窗（全局宿主：自动检测与关于页手动检查共用，覆盖所有页面）
    val updateCheckState by settingsViewModel.updateCheckState.collectAsStateWithLifecycle()
    val updateCheckVisible by settingsViewModel.updateCheckVisible.collectAsStateWithLifecycle()
    val updateDialogShowing =
        agreementAccepted && !touchLockActive && updateCheckVisible && updateCheckState != UpdateCheckUiState.Idle
    UpdateCheckDialogHost(
        settingsViewModel = settingsViewModel,
        state = updateCheckState,
        showing = updateDialogShowing
    )

    StarPromptDialogHost(
        starPromptCoordinator = starPromptCoordinator,
        agreementAccepted = agreementAccepted,
        onboardingActive = !onboardingChecked || onboardingUiState.active,
        updateDialogVisible = updateDialogShowing,
        pluginActionPending = pendingPluginAction != null,
        activeSlotPageOpen = activeSlotPage != null,
        drawerOpen = (!permanentDrawer && drawerState.isOpen) || rightDrawerState.isOpen,
        touchLockActive = touchLockActive,
        currentRoute = currentRoute
    )

    // 首次启动引导覆层（覆盖所有路由之上，全程常驻顶层，页面切换平滑过渡绝不闪烁）。
    if (agreementAccepted && onboardingUiState.active && !touchLockActive) {
        OnboardingOverlayHost(
            stateHolder = onboardingStateHolder,
            coordinator = onboardingCoordinator,
            registry = onboardingRegistry,
            navController = navController,
            settingsViewModel = settingsViewModel,
            agentViewModel = agentViewModel,
            expanded = expanded,
            sidebarCollapsed = sidebarCollapsedState,
            drawerState = drawerState,
            scope = scope
        )
    }
    }
    }
}
