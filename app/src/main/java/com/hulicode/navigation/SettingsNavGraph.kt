package com.hulicode.navigation

import androidx.compose.material3.DrawerState
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.hulicode.WorkspaceNavigation
import com.hulicode.WorkspaceNavigationStateHolder
import com.hulicode.feature.agent.presentation.AIAgentViewModel
import com.hulicode.feature.onboarding.data.OnboardingRepository
import com.hulicode.feature.onboarding.domain.OnboardingCoordinator
import com.hulicode.feature.onboarding.domain.OnboardingStep
import com.hulicode.feature.onboarding.domain.OnboardingUiState
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.presentation.component.HuliAccountScreen
import com.hulicode.feature.settings.presentation.component.SettingsScreen
import com.hulicode.feature.starprompt.domain.StarPromptCoordinator
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 设置页路由。 */
internal fun NavGraphBuilder.settingsNavGraph(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
    agentViewModel: AIAgentViewModel,
    workspaceNavigation: WorkspaceNavigationStateHolder,
    onboardingRepository: OnboardingRepository,
    onboardingCoordinator: OnboardingCoordinator,
    onboardingUiState: OnboardingUiState,
    starPromptCoordinator: StarPromptCoordinator,
    expanded: Boolean,
    scope: CoroutineScope,
    drawerState: DrawerState,
    revealChatOnPhone: () -> Unit,
    reselectSignal: Int = 0,
    // 悬浮导航栏占用的底部高度：设置菜单全屏铺到最底部，
    // 这段高度在菜单内作末尾内容内边距，最后一项（关于）能滑到栏上方。
    bottomBarClearance: Dp = 0.dp,
    onSubTabBarPageVisibleChanged: (Boolean) -> Unit = {}
) {
    composable("settings") {
        // 复用 Activity 级 settingsViewModel（MainActivity 顶部已创建并 init），
        // 避免进入设置页时再建一个 NavBackStackEntry 级实例、重复跑 init 与 9 路 flow 订阅，
        // 这是侧边栏点设置「卡一下」的主因。
        SettingsScreen(
            viewModel = settingsViewModel,
            onNavigateBack = {
                val previousRoute = navController.previousBackStackEntry?.destination?.route
                if (!navController.popBackStack()) {
                    navController.navigate("home") { launchSingleTop = true }
                }
                // 只有返回聊天页才弹侧栏；从底部栏进设置返回首页不弹。
                if (!expanded && previousRoute == "chat") scope.launch { drawerState.open() }
            },
            onStopAllAndCloseTerminal = { agentViewModel.stopAllAndCloseTerminal() },
            onOpenSessionInWorkspace = { targetWs, sessionId ->
                workspaceNavigation.requestWorkspaceNavigation(
                    WorkspaceNavigation(targetWs.ref, targetWs.path, sessionId = sessionId)
                )
                // 打开会话必须回对话页：只 pop 一层的话，从底部栏进设置时会
                // 回到首页而不是会话。按 tab 方式切 chat 且不重复堆叠。
                if (!navController.popBackStack("chat", inclusive = false)) {
                    navController.navigate("chat") {
                        popUpTo("home") { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            },
            onFollowMovedSession = { targetWs, sessionId ->
                workspaceNavigation.requestWorkspaceNavigation(
                    WorkspaceNavigation(targetWs.ref, targetWs.path, sessionId = sessionId)
                )
            },
            onSessionsMutated = {
                agentViewModel.ensureCurrentSessionStillInWorkspace()
            },
            onRerunOnboarding = {
                // 从设置页「重新运行引导」：清状态回 in_progress、激活引导并回聊天页。
                scope.launch {
                    onboardingRepository.resetToInProgress()
                    onboardingCoordinator.resetAndStart()
                    revealChatOnPhone()
                    if (!navController.popBackStack("chat", inclusive = false)) {
                        navController.navigate("chat") {
                            popUpTo("home") { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                }
            },
            onShowStarPrompt = { starPromptCoordinator.showManual() },
            reselectSignal = reselectSignal,
            bottomBarClearance = bottomBarClearance,
            onSubTabBarPageVisibleChanged = onSubTabBarPageVisibleChanged,
            onOpenAccount = {
                if (navController.currentDestination?.route != "account") {
                    navController.navigate("account") { launchSingleTop = true }
                }
            },
            onboardingStep = onboardingUiState.step.takeIf { onboardingUiState.active },
            onOnboardingModelAdded = {
                if (onboardingUiState.active && onboardingUiState.step == OnboardingStep.SIMULATE_FETCH_DIALOG) {
                    navController.popBackStack()
                    onboardingCoordinator.nextStep()
                }
            },
            onOnboardingDismissFetchDialog = {
                if (onboardingUiState.active && onboardingUiState.step == OnboardingStep.SIMULATE_FETCH_DIALOG) {
                    onboardingCoordinator.goToStep(OnboardingStep.PROVIDER_FETCH_MODELS)
                }
            }
        )
    }
    composable("account") { entry ->
        val providers by settingsViewModel.providers.collectAsStateWithLifecycle()
        HuliAccountScreen(
            providers = providers,
            onSaveProvider = { settingsViewModel.saveProvider(it) },
            onBack = {
                // 退场期重复返回不能再弹下层；栈空才回首页。
                if (navController.currentBackStackEntry === entry &&
                    !navController.popBackStack()
                ) {
                    navController.navigate("home") { launchSingleTop = true }
                }
            }
        )
    }
}
