package com.hulicode.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.plugin.PluginSettingsController
import com.hulicode.feature.plugin.domain.InstalledPlugin
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.settings.data.repository.AppearanceConfiguration
import com.hulicode.feature.terminal.domain.model.TerminalSettings
import com.hulicode.feature.settings.data.repository.ThemePackSelection
import androidx.compose.runtime.getValue

/** 外观 / 主题包 / 首页菜单分区渲染所需的只读数据。 */
internal data class SettingsAppearanceState(
    val expanded: Boolean,
    val menuBody: @Composable () -> Unit,
    val viewModel: SettingsViewModel,
    val themeMode: AppThemeMode,
    val themePresetId: String?,
    val appThemePackName: String?,
    val dynamicColorEnabled: Boolean,
    val themePackSelection: ThemePackSelection,
    val appearance: AppearanceConfiguration,
    val plugins: List<InstalledPlugin>,
    val pluginController: PluginSettingsController,
    val pluginLanguageTag: String,
    val terminalSettings: TerminalSettings
)

@Composable
internal fun SettingsAppearanceGroupBody(
    current: SettingsSection,
    state: SettingsAppearanceState,
    ui: SettingsUiState
) {
    with(state) {
        with(ui) {
            when (current) {
                SettingsSection.Menu -> if (expanded) SettingsDetailPlaceholder() else menuBody()
                SettingsSection.Appearance -> AppearanceSettingsSection(
                    themeMode = themeMode,
                    presetId = themePresetId,
                    appThemePackActive = appThemePackName != null,
                    dynamicColorEnabled = dynamicColorEnabled,
                    activePackCount = themePackSelection.packs.values.map { it.key }.toSet().size,
                    onModeSelected = viewModel::setThemeMode,
                    onPresetSelected = viewModel::setThemePreset,
                    onDynamicColorChanged = viewModel::setDynamicColorEnabled,
                    onOpenThemePacks = { section = SettingsSection.ThemePacks },
                    fontSettings = viewModel.fontSettings.collectAsStateWithLifecycle().value,
                    onFontModeSelected = viewModel::setFontMode,
                    onImportFont = viewModel::importFont,
                    onClearCustomFont = viewModel::clearCustomFont,
                    onFontScaleChanged = viewModel::setFontScale,
                    onLineHeightScaleChanged = viewModel::setLineHeightScale,
                    navBarStyle = viewModel.navBarStyle.collectAsStateWithLifecycle().value,
                    onNavBarStyleSelected = viewModel::setNavBarStyle,
                    backgroundAlpha = viewModel.backgroundAlpha.collectAsStateWithLifecycle().value,
                    hasBackgroundImage = appearance.backgroundPath != null,
                    onBackgroundAlphaChanged = viewModel::setBackgroundAlpha,
                    cardAlpha = appearance.cardAlpha,
                    onCardAlphaChanged = viewModel::setCardAlpha,
                    backgroundBlurDp = appearance.backgroundBlurDp,
                    onBackgroundBlurChanged = viewModel::setBackgroundBlurDp,
                    navBarAlpha = appearance.navBarAlpha,
                    onNavBarAlphaChanged = viewModel::setNavBarAlpha,
                    cardCornerRadiusDp = appearance.cardCornerRadiusDp,
                    onCardCornerRadiusChanged = viewModel::setCardCornerRadiusDp,
                    customPrimary = appearance.customPrimary,
                    customSecondary = appearance.customSecondary,
                    customTertiary = appearance.customTertiary,
                    customBackground = appearance.customBackground,
                    onCustomThemeColorChanged = viewModel::setCustomThemeColor,
                    liquidGlassGlobal = appearance.liquidGlassGlobal,
                    onLiquidGlassGlobalChanged = viewModel::setLiquidGlassGlobal,
                    miuiGlobal = appearance.miuiGlobal,
                    onMiuiGlobalChanged = viewModel::setMiuiGlobal,
                    popupMenuMaterial = com.hulicode.core.theme.PopupMenuMaterial.fromPersisted(
                        appearance.popupMenuMaterial
                    ),
                    onPopupMenuMaterialSelected = viewModel::setPopupMenuMaterial
                )
                SettingsSection.ThemePacks -> {
                    val themes by viewModel.availableThemePacks.collectAsStateWithLifecycle()
                    val loaded by viewModel.themePacksLoaded.collectAsStateWithLifecycle()
                    val pluginNames = remember(plugins, pluginLanguageTag) {
                        plugins.filter { it.manifest != null }.associate { it.id to pluginController.displayName(it, pluginLanguageTag) }
                    }
                    LaunchedEffect(viewModel) { viewModel.loadThemePacks() }
                    ThemePackSettingsSection(
                        themes = themes,
                        loaded = loaded,
                        appearance = appearance,
                        terminalTheme = terminalSettings.theme,
                        pluginNames = pluginNames,
                        busy = appearanceBusy,
                        onSelectTheme = { theme, slots -> updateAppearance { viewModel.applyThemePack(theme, slots) } },
                        onSelectAppPreset = { id -> updateAppearance { viewModel.selectAppearancePreset(id) } },
                        onUseDynamicColor = { updateAppearance { viewModel.selectDynamicAppearance() } },
                        onUseBuiltInIcons = { updateAppearance { viewModel.useBuiltInIcons() } },
                        onSelectTerminalPreset = { id -> updateAppearance { viewModel.selectTerminalAppearance(id) } },
                        onUseBuiltInEditorTheme = { updateAppearance { viewModel.useBuiltInEditorTheme() } },
                        onSelectBackground = { usePersonal -> updateAppearance { viewModel.selectAppearanceBackground(usePersonal) } },
                        onUseDefaultPersonalization = { updateAppearance { viewModel.useDefaultPersonalization() } }
                    )
                }
                else -> {}
            }
        }
    }
}
