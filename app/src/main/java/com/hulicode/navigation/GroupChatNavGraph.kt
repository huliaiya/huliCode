package com.hulicode.navigation

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.hulicode.feature.groupchat.presentation.GroupChatRoute

/** AI 群聊路由（底部导航「群聊」tab 落地页为群聊列表）。[onDetailOpenChanged] 上报是否在群聊详情，主导航据此按对话详情同规则隐藏。 */
internal fun NavGraphBuilder.groupChatNavGraph(
    navController: NavHostController,
    onDetailOpenChanged: (Boolean) -> Unit = {}
) {
    composable("group_chat") { entry ->
        GroupChatRoute(
            onDetailOpenChanged = onDetailOpenChanged,
            onNavigateBack = {
                if (navController.currentBackStackEntry === entry) {
                    navController.popBackStack()
                }
            }
        )
    }
}
