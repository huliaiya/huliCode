package com.hulicode.navigation

import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.hulicode.feature.browser.presentation.BrowserScreen
import com.hulicode.feature.browser.presentation.BrowserViewModel
import com.hulicode.feature.credentials.presentation.component.CredentialScreen
import com.hulicode.feature.credentials.presentation.CredentialViewModel
import com.hulicode.feature.git.presentation.GitViewModel
import com.hulicode.feature.git.presentation.component.GitScreen
import com.hulicode.feature.terminal.presentation.TerminalViewModel
import com.hulicode.feature.terminal.presentation.component.TerminalScreen

/** 终端 / 浏览器 / Git / 凭据四个全屏工具路由。 */
internal fun NavGraphBuilder.toolsNavGraph(
    navController: NavHostController,
    openFile: (String, Int) -> Unit
) {
    composable("terminal") { entry ->
        val terminalViewModel: TerminalViewModel = hiltViewModel()
        TerminalScreen(
            viewModel = terminalViewModel,
            onNavigateBack = {
                // 退场期间仍可能收到点击，不能弹出已经成为当前页的聊天首页。
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            }
        )
    }
    // 以下各页与终端页同一守卫：退场期间的重复返回/点击不能弹出下层页面，
    // 前进导航 launchSingleTop 防连点重复入栈。
    composable("browser") { entry ->
        val browserViewModel: BrowserViewModel = hiltViewModel()
        BrowserScreen(
            browserManager = browserViewModel.browserManager,
            onNavigateBack = {
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            }
        )
    }
    composable("git") { entry ->
        val gitViewModel: GitViewModel = hiltViewModel()
        GitScreen(
            viewModel = gitViewModel,
            onNavigateToCredentials = {
                if (navController.currentBackStackEntry === entry) {
                    navController.navigate("credentials") { launchSingleTop = true }
                }
            },
            onNavigateBack = {
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            },
            onOpenFile = { path -> openFile(path, 0) }
        )
    }
    composable("credentials") { entry ->
        val credentialViewModel: CredentialViewModel = hiltViewModel()
        CredentialScreen(
            viewModel = credentialViewModel,
            onNavigateBack = {
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            }
        )
    }
    // 聊天页三点菜单「凭证」入口：只显示凭证页，不显示署名。
    composable("credentialsOnly") { entry ->
        val credentialViewModel: CredentialViewModel = hiltViewModel()
        CredentialScreen(
            viewModel = credentialViewModel,
            onNavigateBack = {
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            },
            credentialsOnly = true
        )
    }
}
