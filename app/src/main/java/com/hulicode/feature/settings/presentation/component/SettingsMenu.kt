package com.hulicode.feature.settings.presentation.component

import android.widget.Toast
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hulicode.core.theme.AppThemePreset
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.isDynamicColorSupported
import com.hulicode.core.theme.semanticColors
import com.hulicode.R
import com.hulicode.core.ui.LoginNotOpenEntry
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
import compose.icons.feathericons.Database
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Heart
import compose.icons.feathericons.Image
import compose.icons.feathericons.Info
import compose.icons.feathericons.Key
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
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow

/** 设置首页：每个分区一个可点击的二级菜单入口。 */
@Composable
internal fun SettingsMenu(
    scrollState: ScrollState,
    // 列表末尾内容内边距：菜单视口铺到屏幕最底部（选项从底边滑出），
    // 靠这段内边距把最后一项（关于）托到悬浮导航栏上方完整露出。
    bottomContentPadding: Dp = Spacing.xl,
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
    providers: List<AIProviderConfig> = emptyList(),
    onSaveProvider: (AIProviderConfig) -> Unit = {},
    onOpen: (SettingsSection) -> Unit,
    onOpenFocused: (SettingsSection, String) -> Unit = { section, _ -> onOpen(section) }
) {
    val pluginLanguageTag = currentLanguageTag()
    val context = LocalContext.current
    val loginNotOpen = stringResource(R.string.login_not_open)
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val normalizedQuery = searchQuery.trim()
    // 索引缓存：此前每次重组（打字、滚动状态变化等）都全量重建
    // 五百余条索引并逐条归一化，空查询也建。现空查询不建；搜索中
    // 只在供应商/插件页/语言变化时重建。回调经 rememberUpdatedState
    // 转发，缓存条目的 onClick 不会捕获过期 lambda。
    val configuration = LocalConfiguration.current
    val latestOnOpenTerminal by rememberUpdatedState(onOpenTerminalSettingsSheet)
    val latestOnOpenBackground by rememberUpdatedState(onOpenBackgroundSheet)
    val latestOnOpenLanguage by rememberUpdatedState(onOpenLanguageSheet)
    val latestOnOpenManual by rememberUpdatedState(onOpenManual)
    val latestOnRerunOnboarding by rememberUpdatedState(onRerunOnboarding)
    val latestOnOpenPluginPage by rememberUpdatedState(onOpenPluginPage)
    val latestOnOpen by rememberUpdatedState(onOpen)
    val latestOnOpenFocused by rememberUpdatedState(onOpenFocused)
    val searchItems = if (normalizedQuery.isEmpty()) {
        emptyList()
    } else {
        remember(providers, pluginPages, pluginLanguageTag, configuration) {
            val localized = context.createConfigurationContext(configuration)
            settingsSearchItems(
                SettingsCatalogArgs(
                    onOpenTerminalSettingsSheet = { latestOnOpenTerminal() },
                    onOpenBackgroundSheet = { latestOnOpenBackground() },
                    onOpenLanguageSheet = { latestOnOpenLanguage() },
                    onOpenManual = { latestOnOpenManual() },
                    onRerunOnboarding = { latestOnRerunOnboarding() },
                    // 与菜单顶部登录入口一致：暂未开放，只提示
                    onOpenLoginEntry = {
                        Toast.makeText(context, loginNotOpen, Toast.LENGTH_SHORT).show()
                    },
                    providers = providers,
                    pluginPages = pluginPages,
                    pluginLanguageTag = pluginLanguageTag,
                    onOpenPluginPage = { page -> latestOnOpenPluginPage(page) },
                    onOpen = { section, focusTitle ->
                        if (focusTitle != null) latestOnOpenFocused(section, focusTitle)
                        else latestOnOpen(section)
                    }
                )
            ) { resId -> localized.getString(resId) }
        }
    }
    // 分词 AND 匹配后按相关度降序；去重键含标题+说明+聚焦行+关键词，
    // 同名不同入口（不同分区/弹层/关键词）不被合并吞掉。结果同样
    // remember，只在索引或查询变化时重算评分，封顶展示（总数在结果头标注）。
    val rankedResults = remember(searchItems, normalizedQuery) {
        val searchTokens = SettingsSearchItem.tokenize(normalizedQuery)
        if (searchTokens.isEmpty()) emptyList()
        else searchItems
            .mapNotNull { item -> item.score(searchTokens).takeIf { it > 0 }?.let { item to it } }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { listOf(it.title, it.subtitle, it.focusTitle, it.keywords) }
    }
    val searchResults = rankedResults.take(MAX_SEARCH_RESULTS)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = Spacing.lg)
            .padding(bottom = bottomContentPadding),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        LoginNotOpenEntry(modifier = Modifier.padding(top = Spacing.sm))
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
            SettingsGroupHeader(
                text = "${stringResource(R.string.settings_search_results)} · ${rankedResults.size}"
            )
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
                icon = FeatherIcons.Database,
                iconKey = "settings.memoryManagement",
                title = stringResource(SettingsSection.MemoryManagement.titleRes),
                onClick = { onOpen(SettingsSection.MemoryManagement) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                iconKey = "settings.superIsland",
                title = stringResource(SettingsSection.SuperIsland.titleRes),
                onClick = { onOpen(SettingsSection.SuperIsland) }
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
                icon = FeatherIcons.Key,
                iconKey = "settings.credentials",
                title = stringResource(SettingsSection.Credentials.titleRes),
                subtitle = stringResource(R.string.settings_credentials_management_desc),
                onClick = { onOpen(SettingsSection.Credentials) }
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
                icon = FeatherIcons.Users,
                iconKey = "settings.groupChat",
                title = stringResource(SettingsSection.GroupChat.titleRes),
                onClick = { onOpen(SettingsSection.GroupChat) }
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

/** 设置搜索结果展示上限：目录条目五百余条，提高到 500 让宽泛查询也能翻到全部命中，总数在结果头标注。 */
private const val MAX_SEARCH_RESULTS = 500
