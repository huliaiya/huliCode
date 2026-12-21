package com.hulicode.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.hulicode.feature.groupchat.presentation.GroupChatRoute

/** AI 群聊全屏路由。 */
internal fun NavGraphBuilder.groupChatNavGraph(navController: NavHostController) {
    composable("group_chat") { entry ->
        GroupChatRoute(
            onNavigateBack = {
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            }
        )
    }
}
