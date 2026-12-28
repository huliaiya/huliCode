package com.hulicode.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.hulicode.ChatPickerScreen
import com.hulicode.MainBottomBar
import com.hulicode.MainTab
import com.hulicode.R
import com.hulicode.core.theme.AIEditorTheme
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.FloatingTabBar
import com.hulicode.core.ui.FloatingTabBarStyle
import com.hulicode.core.ui.FloatingTabItem
import com.hulicode.core.ui.LocalFloatingTabBarStyle
import com.hulicode.core.ui.SegmentedTabs
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.feature.settings.domain.model.NavBarStyle
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Info
import compose.icons.feathericons.Server
import compose.icons.feathericons.UploadCloud
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Sliders

/**
 * Android CLI Compose Preview 入口（仅 debug 源码集，不进正式包）。
 *
 * 渲染：`scripts/android-cli-preview.sh`
 * 或：`android preview render :app --fqn=com.hulicode.preview.HulicodePreviewsKt.MainBottomBarDefaultPreview`
 *
 * 这里只放无 ViewModel / 无网络 / 无容器依赖的静态界面，方便 AI 改 UI 后
 * 先渲染 PNG 自查遮挡、间距和选中态，再决定是否构建 APK 真机验证。
 */
@Composable
private fun PreviewScaffold(
    darkTheme: Boolean = false,
    content: @Composable () -> Unit
) {
    AIEditorTheme(darkTheme = darkTheme) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.semanticColors.pageBackground)
        ) {
            content()
        }
    }
}

@Preview(name = "Bottom bar - default", widthDp = 411, heightDp = 180, showBackground = true)
@Composable
fun MainBottomBarDefaultPreview() {
    PreviewScaffold {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            MainBottomBar(
                current = MainTab.SETTINGS,
                chatRunning = false,
                style = NavBarStyle.DEFAULT,
                onSelect = {}
            )
        }
    }
}

@Preview(name = "Bottom bar - MIUI", widthDp = 411, heightDp = 180, showBackground = true)
@Composable
fun MainBottomBarMiuiPreview() {
    PreviewScaffold {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            MainBottomBar(
                current = MainTab.CHAT,
                chatRunning = true,
                style = NavBarStyle.MIUI,
                onSelect = {}
            )
        }
    }
}

@Preview(name = "Bottom bar - dark", widthDp = 411, heightDp = 180, showBackground = true)
@Composable
fun MainBottomBarDarkPreview() {
    PreviewScaffold(darkTheme = true) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            MainBottomBar(
                current = MainTab.HOME,
                chatRunning = false,
                style = NavBarStyle.DEFAULT,
                onSelect = {}
            )
        }
    }
}

@Preview(name = "Settings bottom clearance", widthDp = 411, heightDp = 760, showBackground = true)
@Composable
fun SettingsBottomClearancePreview() {
    PreviewScaffold {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.lg),
            verticalArrangement = Arrangement.Bottom
        ) {
            SettingsGroupHeader(stringResource(R.string.main_tab_settings))
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Sliders,
                    title = stringResource(R.string.main_tab_settings),
                    onClick = {}
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Settings,
                    title = stringResource(R.string.settings_about),
                    onClick = {}
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Info,
                    title = stringResource(R.string.settings_about),
                    onClick = {}
                )
            }
            Spacer(Modifier.height(96.dp))
            Text(
                text = stringResource(R.string.settings_about),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = Spacing.sm),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            MainBottomBar(
                current = MainTab.SETTINGS,
                chatRunning = false,
                style = NavBarStyle.DEFAULT,
                onSelect = {}
            )
        }
    }
}

@Preview(name = "Chat picker", widthDp = 411, heightDp = 760, showBackground = true)
@Composable
fun ChatPickerPreview() {
    fun session(id: String, title: String, updatedAt: Long, pinned: Boolean = false) =
        com.hulicode.feature.agent.domain.model.ChatSession(
            id = id,
            title = title,
            createdAt = updatedAt,
            updatedAt = updatedAt,
            isPinned = pinned
        )
    PreviewScaffold {
        ChatPickerScreen(
            workspaceGroups = listOf(
                com.hulicode.feature.agent.presentation.WorkspaceSessionGroup(
                    ref = com.hulicode.core.workspace.model.WorkspaceRef("preview", "w1"),
                    name = "hulicode",
                    path = "/preview/w1",
                    sessions = listOf(
                        session("1", "修复登录和仓库绑定问题", 1_700_000_000_000, pinned = true),
                        session("2", "插件与图库", 1_699_000_000_000)
                    )
                ),
                com.hulicode.feature.agent.presentation.WorkspaceSessionGroup(
                    ref = com.hulicode.core.workspace.model.WorkspaceRef("preview", "w2"),
                    name = "hulibot",
                    path = "/preview/w2",
                    sessions = listOf(session("3", "OneBot 连接排查", 1_698_000_000_000))
                )
            ),
            currentSessionId = "2",
            agentStates = mapOf(
                "1" to com.hulicode.feature.agent.presentation.AgentUIState.Streaming
            ),
            sessionsLoading = false,
            onOpenSession = {},
            onNewSession = {}
        )
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            MainBottomBar(
                current = MainTab.CHAT,
                chatRunning = true,
                style = NavBarStyle.DEFAULT,
                onSelect = {}
            )
        }
    }
}

/** 子导航栏（连接与同步同款三项）跟随外观导航栏风格的三种预览。 */
@Composable
private fun SubTabBarPreview(style: FloatingTabBarStyle) {
    PreviewScaffold {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            CompositionLocalProvider(LocalFloatingTabBarStyle provides style) {
                FloatingTabBar(
                    selected = 0,
                    onSelect = {},
                    items = listOf(
                        FloatingTabItem(FeatherIcons.Server, stringResource(R.string.remote_tab_connections)),
                        FloatingTabItem(FeatherIcons.Folder, stringResource(R.string.remote_tab_mounts)),
                        FloatingTabItem(FeatherIcons.UploadCloud, stringResource(R.string.remote_tab_ftp))
                    ),
                    maskColor = MaterialTheme.semanticColors.pageBackground
                )
            }
        }
    }
}

@Preview(name = "Sub tab bar - default", widthDp = 411, heightDp = 180, showBackground = true)
@Composable
fun SubTabBarDefaultPreview() = SubTabBarPreview(FloatingTabBarStyle.DEFAULT)

@Preview(name = "Sub tab bar - liquid glass", widthDp = 411, heightDp = 180, showBackground = true)
@Composable
fun SubTabBarLiquidGlassPreview() = SubTabBarPreview(FloatingTabBarStyle.LIQUID_GLASS)

@Preview(name = "Sub tab bar - MIUI", widthDp = 411, heightDp = 180, showBackground = true)
@Composable
fun SubTabBarMiuiPreview() = SubTabBarPreview(FloatingTabBarStyle.MIUI)

/** 分段控件（侧栏会话/文件、MCP 编辑同款）三风格预览：选中 pill 胶囊对齐、无灰块。 */
@Composable
private fun SegmentedTabsPreview(style: FloatingTabBarStyle, selected: Int) {
    PreviewScaffold {
        CompositionLocalProvider(LocalFloatingTabBarStyle provides style) {
            SegmentedTabs(
                selected = selected,
                labels = listOf("会话", "文件"),
                onSelect = {},
                modifier = Modifier.padding(16.dp)
            )
        }
    }
}

@Preview(name = "Segmented - default", widthDp = 320, heightDp = 90, showBackground = true)
@Composable
fun SegmentedDefaultPreview() = SegmentedTabsPreview(FloatingTabBarStyle.DEFAULT, 0)

@Preview(name = "Segmented - liquid glass", widthDp = 320, heightDp = 90, showBackground = true)
@Composable
fun SegmentedLiquidGlassPreview() = SegmentedTabsPreview(FloatingTabBarStyle.LIQUID_GLASS, 1)

@Preview(name = "Segmented - MIUI", widthDp = 320, heightDp = 90, showBackground = true)
@Composable
fun SegmentedMiuiPreview() = SegmentedTabsPreview(FloatingTabBarStyle.MIUI, 0)
