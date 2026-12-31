package com.hulicode

import android.net.Uri
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.hulicode.core.ui.EndDrawerState
import com.hulicode.core.ui.drawerWidth
import com.hulicode.feature.plugin.presentation.drawer.ProjectToolsDrawer
import com.hulicode.feature.plugin.presentation.drawer.ProjectToolsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 右侧「项目工具」抽屉的整页内容。 */
@Composable
internal fun ProjectToolsDrawerSheet(
    projectToolsViewModel: ProjectToolsViewModel,
    listState: LazyListState,
    navController: NavHostController,
    rightDrawerState: EndDrawerState,
    scope: CoroutineScope,
    onToolDetailOpened: () -> Unit
) {
    ModalDrawerSheet(
        drawerShape = RectangleShape,
        // 与左抽屉一致清零 insets，避免状态栏区只有容器色一条分层。
        windowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        // 单层材质：面层只留 EndModalDrawer 一层，容器透明；此前容器
        // 0.92/0.86 再盖一层，折射只剩 8%、MIUI 合成 0.98 壁纸消失。
        drawerContainerColor = androidx.compose.ui.graphics.Color.Transparent,
        drawerTonalElevation = 0.dp,
        modifier = Modifier.width(drawerWidth())
    ) {
        val tools by projectToolsViewModel.projectTools.collectAsStateWithLifecycle()
        val activeTools by projectToolsViewModel.activePluginTools.collectAsStateWithLifecycle()
        val toolsMap = remember(activeTools) { activeTools.associateBy { it.key } }

        ProjectToolsDrawer(
            workspacePath = projectToolsViewModel.currentWorkspacePath,
            tools = tools,
            pluginToolsMap = toolsMap,
            listState = listState,
            onOpenToolDetail = { tool, item ->
                onToolDetailOpened()
                scope.launch { rightDrawerState.close() }
                projectToolsViewModel.selectTool(tool)
                navController.navigate(
                    "plugin_tool_detail/${Uri.encode(tool.key)}"
                ) { launchSingleTop = true }
            },
            onOpenAllTools = {
                scope.launch { rightDrawerState.close() }
                if (navController.currentDestination?.route != "plugin_all_tools") {
                    navController.navigate("plugin_all_tools") { launchSingleTop = true }
                }
            }
        )
    }
}
