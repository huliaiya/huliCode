package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.AppThemePreset
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.isDynamicColorSupported
import com.hulicode.core.theme.semanticColors
import com.hulicode.R
import com.hulicode.core.ui.McpPill
import com.hulicode.core.ui.ModelSearchField
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.hulicode.core.plugin.PluginPage
import com.hulicode.core.plugin.PluginUiSlots
import com.hulicode.core.ui.pluginPageIcon
import compose.icons.FeatherIcons
import compose.icons.feathericons.BarChart2
import compose.icons.feathericons.Bell
import compose.icons.feathericons.Book
import compose.icons.feathericons.BookOpen
import compose.icons.feathericons.Box
import compose.icons.feathericons.Cloud
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Heart
import compose.icons.feathericons.Image
import compose.icons.feathericons.Info
import compose.icons.feathericons.Lock
import compose.icons.feathericons.Moon
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.Package
import compose.icons.feathericons.PieChart
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Save
import compose.icons.feathericons.Server
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Users
import compose.icons.feathericons.X
import compose.icons.feathericons.Zap
import com.hulicode.feature.onboarding.domain.OnboardingStep
import com.hulicode.feature.onboarding.presentation.onboardingTarget
import com.hulicode.feature.terminal.domain.model.TerminalSettings
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow

/** 设置首页：每个分区一个可点击的二级菜单入口。 */
@Composable
internal fun SettingsMenu(
    scrollState: ScrollState,
    themeMode: AppThemeMode,
    themePresetId: String?,
    appThemePackName: String?,
    dynamicColorEnabled: Boolean,
    terminalSettings: TerminalSettings,
    currentLanguageDisplayName: String,
    backgroundImagePath: String?,
    backgroundAlpha: Float,
    onOpenTerminalSettingsSheet: () -> Unit,
    onOpenBackgroundSheet: () -> Unit,
    onOpenLanguageSheet: () -> Unit,
    onOpenManual: () -> Unit,
    onRerunOnboarding: () -> Unit,
    pluginPages: List<PluginPage>,
    onOpenPluginPage: (PluginPage) -> Unit,
    onOpen: (SettingsSection) -> Unit
) {
    val pluginLanguageTag = currentLanguageTag()
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val normalizedQuery = searchQuery.trim()
    val searchItems = settingsSearchItems(
        onOpenTerminalSettingsSheet = onOpenTerminalSettingsSheet,
        onOpenBackgroundSheet = onOpenBackgroundSheet,
        onOpenLanguageSheet = onOpenLanguageSheet,
        onOpenManual = onOpenManual,
        onRerunOnboarding = onRerunOnboarding,
        onOpen = onOpen
    )
    val searchResults = if (normalizedQuery.isEmpty()) emptyList() else searchItems.filter { item ->
        item.title.contains(normalizedQuery, ignoreCase = true) ||
            item.keywords.contains(normalizedQuery, ignoreCase = true) ||
            item.subtitle.contains(normalizedQuery, ignoreCase = true)
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        ModelSearchField(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            placeholder = stringResource(R.string.settings_search_placeholder),
            iconKey = "settings.search",
            modifier = Modifier.padding(top = Spacing.sm),
            trailing = if (searchQuery.isEmpty()) null else {
                {
                    IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(24.dp)) {
                        Icon(
                            FeatherIcons.X,
                            contentDescription = stringResource(R.string.common_clear),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        )
        if (normalizedQuery.isNotEmpty()) {
            SettingsGroupHeader(text = stringResource(R.string.settings_search_results))
            if (searchResults.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_search_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.md)
                )
            } else {
                SettingsGroup {
                    searchResults.forEachIndexed { index, item ->
                        if (index > 0) SettingsDivider()
                        SettingsRow(
                            icon = null,
                            title = item.title,
                            subtitle = item.subtitle.takeIf { it.isNotBlank() },
                            onClick = {
                                searchQuery = ""
                                item.onClick()
                            }
                        )
                    }
                }
            }
        } else {
        // ── 通用设置 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_general))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Sliders,
                iconKey = "settings.general",
                title = stringResource(SettingsSection.General.titleRes),
                onClick = { onOpen(SettingsSection.General) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Moon,
                iconKey = "settings.appearance",
                title = stringResource(SettingsSection.Appearance.titleRes),
                onClick = { onOpen(SettingsSection.Appearance) },
                trailing = {
                    val colorLabel = if (dynamicColorEnabled && isDynamicColorSupported) {
                        stringResource(R.string.theme_dynamic_color)
                    } else {
                        appThemePackName ?: stringResource(AppThemePreset.findById(themePresetId).nameRes)
                    }
                    Text(
                        text = "${stringResource(themeMode.labelRes)} · $colorLabel",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Terminal,
                iconKey = "settings.terminal",
                title = stringResource(R.string.terminal_settings_title),
                onClick = onOpenTerminalSettingsSheet,
                trailing = {
                    Text(
                        text = terminalSettings.packThemeName ?: stringResource(terminalSettings.theme.nameRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Image,
                iconKey = "settings.background",
                title = stringResource(R.string.settings_background_image),
                onClick = onOpenBackgroundSheet,
                trailing = {
                    Text(
                        text = if (backgroundImagePath != null) "${BackgroundSettingsRepository.alphaToSlider(backgroundAlpha).toInt()}%"
                        else stringResource(R.string.settings_background_image_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Globe,
                iconKey = "settings.language",
                title = stringResource(R.string.settings_language),
                onClick = onOpenLanguageSheet,
                trailing = {
                    Text(
                        text = currentLanguageDisplayName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            PluginSettingsRows(pluginPages, PluginUiSlots.SETTINGS_GENERAL, pluginLanguageTag, onOpenPluginPage)
        }

        // ── AI 配置 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_ai))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Cloud,
                iconKey = "settings.providers",
                title = stringResource(SettingsSection.Providers.titleRes),
                onClick = { onOpen(SettingsSection.Providers) },
                modifier = Modifier.onboardingTarget(OnboardingStep.CONFIG_PROVIDER)
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Cpu,
                iconKey = "settings.defaultModels",
                title = stringResource(SettingsSection.DefaultModels.titleRes),
                onClick = { onOpen(SettingsSection.DefaultModels) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Box,
                iconKey = "settings.mcp",
                title = stringResource(SettingsSection.Mcp.titleRes),
                onClick = { onOpen(SettingsSection.Mcp) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.MessageSquare,
                iconKey = "settings.imBridge",
                title = stringResource(SettingsSection.ImBridge.titleRes),
                onClick = { onOpen(SettingsSection.ImBridge) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Book,
                iconKey = "settings.skills",
                title = stringResource(SettingsSection.Skills.titleRes),
                onClick = { onOpen(SettingsSection.Skills) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Users,
                iconKey = "settings.subAgents",
                title = stringResource(SettingsSection.SubAgents.titleRes),
                onClick = { onOpen(SettingsSection.SubAgents) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Sliders,
                iconKey = "settings.subAgentSettings",
                title = stringResource(SettingsSection.SubAgentSettings.titleRes),
                onClick = { onOpen(SettingsSection.SubAgentSettings) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Package,
                iconKey = "settings.plugins",
                title = stringResource(SettingsSection.Plugins.titleRes),
                onClick = { onOpen(SettingsSection.Plugins) },
                trailing = {
                    McpPill(
                        text = stringResource(R.string.common_beta),
                        textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        backgroundColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.MessageSquare,
                iconKey = "settings.prompts",
                title = stringResource(SettingsSection.Prompts.titleRes),
                onClick = { onOpen(SettingsSection.Prompts) }
            )
            PluginSettingsRows(pluginPages, PluginUiSlots.SETTINGS_AI, pluginLanguageTag, onOpenPluginPage)
        }

        // ── 运行环境 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_environment))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.HardDrive,
                iconKey = "settings.container",
                title = stringResource(SettingsSection.Container.titleRes),
                onClick = { onOpen(SettingsSection.Container) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Globe,
                iconKey = "settings.proxy",
                title = stringResource(SettingsSection.Proxy.titleRes),
                onClick = { onOpen(SettingsSection.Proxy) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Server,
                iconKey = "settings.remoteServers",
                title = stringResource(SettingsSection.RemoteServers.titleRes),
                onClick = { onOpen(SettingsSection.RemoteServers) }
            )
            PluginSettingsRows(pluginPages, PluginUiSlots.SETTINGS_ENVIRONMENT, pluginLanguageTag, onOpenPluginPage)
        }

        // ── 权限与后台 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_permissions))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Lock,
                iconKey = "settings.permissions",
                title = stringResource(SettingsSection.Permissions.titleRes),
                onClick = { onOpen(SettingsSection.Permissions) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                iconKey = "settings.appPermissions",
                title = stringResource(SettingsSection.AppPermissions.titleRes),
                onClick = { onOpen(SettingsSection.AppPermissions) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                iconKey = "settings.backgroundRun",
                title = stringResource(SettingsSection.BackgroundRun.titleRes),
                onClick = { onOpen(SettingsSection.BackgroundRun) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Bell,
                iconKey = "settings.push",
                title = stringResource(SettingsSection.Push.titleRes),
                onClick = { onOpen(SettingsSection.Push) }
            )
            PluginSettingsRows(pluginPages, PluginUiSlots.SETTINGS_PERMISSIONS, pluginLanguageTag, onOpenPluginPage)
        }

        // ── 数据与诊断 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_data))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.MessageSquare,
                iconKey = "settings.sessionManagement",
                title = stringResource(SettingsSection.SessionManagement.titleRes),
                onClick = { onOpen(SettingsSection.SessionManagement) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.BarChart2,
                iconKey = "settings.tokenStats",
                title = stringResource(SettingsSection.TokenStats.titleRes),
                onClick = { onOpen(SettingsSection.TokenStats) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.PieChart,
                iconKey = "settings.storage",
                title = stringResource(SettingsSection.Storage.titleRes),
                onClick = { onOpen(SettingsSection.Storage) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Save,
                iconKey = "settings.backup",
                title = stringResource(SettingsSection.Backup.titleRes),
                onClick = { onOpen(SettingsSection.Backup) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.FileText,
                iconKey = "settings.log",
                title = stringResource(SettingsSection.Log.titleRes),
                onClick = { onOpen(SettingsSection.Log) }
            )
            PluginSettingsRows(pluginPages, PluginUiSlots.SETTINGS_DATA, pluginLanguageTag, onOpenPluginPage)
        }

        // ── 帮助与关于 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_help))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.BookOpen,
                iconKey = "settings.userGuide",
                title = stringResource(R.string.settings_user_guide),
                onClick = onOpenManual
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                iconKey = "settings.onboarding",
                title = stringResource(R.string.settings_rerun_onboarding),
                onClick = onRerunOnboarding
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Heart,
                iconKey = "settings.sponsor",
                title = stringResource(SettingsSection.Sponsor.titleRes),
                onClick = { onOpen(SettingsSection.Sponsor) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Info,
                iconKey = "settings.about",
                title = stringResource(SettingsSection.About.titleRes),
                onClick = { onOpen(SettingsSection.About) }
            )
            PluginSettingsRows(pluginPages, PluginUiSlots.SETTINGS_HELP, pluginLanguageTag, onOpenPluginPage)
        }
        }
    }
}

private data class SettingsSearchItem(
    val title: String,
    val subtitle: String,
    val keywords: String,
    val onClick: () -> Unit
)

@Composable
private fun searchSection(
    section: SettingsSection,
    onOpen: (SettingsSection) -> Unit,
    keywords: String = "",
    subtitle: String = ""
): SettingsSearchItem = SettingsSearchItem(
    title = stringResource(section.titleRes),
    subtitle = subtitle,
    keywords = "${stringResource(section.titleRes)} $keywords",
    onClick = { onOpen(section) }
)

@Composable
private fun searchSetting(
    titleRes: Int,
    section: SettingsSection,
    onOpen: (SettingsSection) -> Unit,
    keywords: String
): SettingsSearchItem = SettingsSearchItem(
    title = stringResource(titleRes),
    subtitle = stringResource(section.titleRes),
    keywords = keywords,
    onClick = { onOpen(section) }
)

@Composable
private fun settingsSearchItems(
    onOpenTerminalSettingsSheet: () -> Unit,
    onOpenBackgroundSheet: () -> Unit,
    onOpenLanguageSheet: () -> Unit,
    onOpenManual: () -> Unit,
    onRerunOnboarding: () -> Unit,
    onOpen: (SettingsSection) -> Unit
): List<SettingsSearchItem> {
    return listOf(
        searchSetting(R.string.settings_run_message_delivery, SettingsSection.General, onOpen, "运行中 发送 排队 插入 对话 queue interject message while running"),
        searchSetting(R.string.settings_enter_to_send, SettingsSection.General, onOpen, "回车 发送 enter send"),
        searchSetting(R.string.settings_auto_expand_reasoning, SettingsSection.General, onOpen, "思考 卡片 展开 reasoning"),
        searchSetting(R.string.settings_startup_session, SettingsSection.General, onOpen, "启动 会话 startup session"),
        searchSetting(R.string.settings_default_session_mode, SettingsSection.General, onOpen, "默认 会话 模式 mode"),
        searchSetting(R.string.settings_sidebar_session_groups, SettingsSection.General, onOpen, "侧边栏 会话 分组 折叠 收起 展开 sidebar session group collapse expand"),
        searchSetting(R.string.settings_compaction_threshold, SettingsSection.General, onOpen, "压缩 上下文 compaction context"),
        searchSetting(R.string.settings_first_byte_timeout, SettingsSection.General, onOpen, "首字 超时 timeout"),
        searchSetting(R.string.settings_stream_idle_timeout, SettingsSection.General, onOpen, "流式 超时 timeout"),
        searchSetting(R.string.settings_max_network_retries, SettingsSection.General, onOpen, "网络 重试 retry"),
        searchSetting(R.string.settings_sendfile_max_size, SettingsSection.General, onOpen, "文件 大小 sendfile"),
        searchSetting(R.string.settings_goal_max_turns, SettingsSection.General, onOpen, "目标 轮次 goal"),
        searchSetting(R.string.settings_delete_external_workspace_sessions, SettingsSection.General, onOpen, "外部 工作区 删除 会话 workspace"),
        searchSection(SettingsSection.Appearance, onOpen, "主题 外观 深色 动态颜色 theme appearance"),
        SettingsSearchItem(
            title = stringResource(R.string.settings_background_image),
            subtitle = stringResource(SettingsSection.Appearance.titleRes),
            keywords = "背景 图片 background",
            onClick = onOpenBackgroundSheet
        ),
        SettingsSearchItem(
            title = stringResource(R.string.settings_language),
            subtitle = stringResource(SettingsSection.Appearance.titleRes),
            keywords = "语言 language",
            onClick = onOpenLanguageSheet
        ),
        SettingsSearchItem(
            title = stringResource(R.string.terminal_settings_title),
            subtitle = stringResource(R.string.settings_category_general),
            keywords = "终端 terminal",
            onClick = onOpenTerminalSettingsSheet
        ),
        searchSection(SettingsSection.Providers, onOpen, "供应商 api key provider model"),
        searchSection(SettingsSection.DefaultModels, onOpen, "默认模型 default model"),
        searchSection(SettingsSection.Mcp, onOpen, "mcp 工具 server"),
        searchSection(SettingsSection.ImBridge, onOpen, "qq 微信 飞书 钉钉 桥接 bridge"),
        searchSection(SettingsSection.Skills, onOpen, "技能 skill"),
        searchSection(SettingsSection.SubAgents, onOpen, "子代理 subagent"),
        searchSection(SettingsSection.SubAgentSettings, onOpen, "子代理 设置 subagent"),
        searchSection(SettingsSection.Plugins, onOpen, "插件 plugin"),
        searchSection(SettingsSection.Prompts, onOpen, "提示词 prompt"),
        searchSection(SettingsSection.Container, onOpen, "容器 镜像 container image instabox"),
        searchSection(SettingsSection.ContainerDownloads, onOpen, "下载 镜像 image download"),
        searchSection(SettingsSection.Proxy, onOpen, "代理 网络 proxy github 镜像"),
        searchSection(SettingsSection.RemoteServers, onOpen, "远程 服务器 ssh sftp ftp remote server"),
        searchSection(SettingsSection.Permissions, onOpen, "权限 permission"),
        searchSection(SettingsSection.AppPermissions, onOpen, "应用 权限 app permission"),
        searchSection(SettingsSection.BackgroundRun, onOpen, "后台 运行 保活 通知 background"),
        searchSection(SettingsSection.Push, onOpen, "推送 通知 push notification webhook smtp"),
        searchSection(SettingsSection.SessionManagement, onOpen, "会话 管理 session"),
        searchSection(SettingsSection.TokenStats, onOpen, "token 统计 用量 usage"),
        searchSection(SettingsSection.Storage, onOpen, "存储 空间 storage"),
        searchSection(SettingsSection.Backup, onOpen, "备份 恢复 backup"),
        searchSection(SettingsSection.Log, onOpen, "日志 log"),
        searchSection(SettingsSection.Sponsor, onOpen, "赞助 爱发电 sponsor"),
        searchSection(SettingsSection.About, onOpen, "关于 更新 about update"),
        SettingsSearchItem(
            title = stringResource(R.string.settings_user_guide),
            subtitle = stringResource(R.string.settings_category_help),
            keywords = "使用 手册 文档 guide manual",
            onClick = onOpenManual
        ),
        SettingsSearchItem(
            title = stringResource(R.string.settings_rerun_onboarding),
            subtitle = stringResource(R.string.settings_category_help),
            keywords = "引导 onboarding",
            onClick = onRerunOnboarding
        )
    )
}

/** 插件槽位入口行：按槽位追加到对应分组末尾。 */
@Composable
private fun PluginSettingsRows(
    pages: List<PluginPage>,
    slot: String,
    languageTag: String,
    onOpen: (PluginPage) -> Unit
) {
    pages.filter { it.slot == slot }.forEach { page ->
        SettingsDivider()
        SettingsRow(
            icon = pluginPageIcon(page.icon),
            title = page.title.resolve(languageTag),
            onClick = { onOpen(page) }
        )
    }
}
