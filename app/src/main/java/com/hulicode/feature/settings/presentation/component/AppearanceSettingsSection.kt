package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.AppThemePreset
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.isDynamicColorSupported
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.ContentWidth
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.feature.settings.domain.model.AppThemeMode
import android.net.Uri
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.FontSettings
import com.hulicode.feature.settings.domain.model.NavBarStyle
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Package
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow

@Composable
internal fun AppearanceSettingsSection(
    themeMode: AppThemeMode,
    presetId: String?,
    appThemePackActive: Boolean,
    dynamicColorEnabled: Boolean,
    activePackCount: Int,
    onModeSelected: (AppThemeMode) -> Unit,
    onPresetSelected: (String) -> Unit,
    onDynamicColorChanged: (Boolean) -> Unit,
    onOpenThemePacks: () -> Unit,
    fontSettings: FontSettings = FontSettings(),
    onFontModeSelected: (FontMode) -> Unit = {},
    onImportFont: (Uri) -> Unit = {},
    onClearCustomFont: () -> Unit = {},
    onFontScaleChanged: (Float) -> Unit = {},
    onLineHeightScaleChanged: (Float) -> Unit = {},
    navBarStyle: NavBarStyle = NavBarStyle.DEFAULT,
    onNavBarStyleSelected: (NavBarStyle) -> Unit = {}
) {
    val useDynamicColor = isDynamicColorSupported && dynamicColorEnabled
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val activePreset = AppThemePreset.findById(presetId)

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = ContentWidth.readable)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            SettingsGroupHeader(stringResource(R.string.theme_mode_section))
            SettingsGroup(modifier = Modifier.selectableGroup()) {
                AppThemeMode.entries.forEachIndexed { index, mode ->
                    if (index > 0) SettingsDivider()
                    val selected = mode == themeMode
                    SettingsRow(
                        title = stringResource(if (mode == AppThemeMode.AUTO) R.string.theme_follow_system else mode.labelRes),
                        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) { onModeSelected(mode) },
                        trailing = { if (selected) SelectedAppearanceOption() }
                    )
                }
            }

            SettingsGroupHeader(stringResource(R.string.theme_preset_section))
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.theme_dynamic_color),
                    subtitle = stringResource(
                        if (isDynamicColorSupported) R.string.theme_dynamic_color_desc
                        else R.string.theme_dynamic_color_unsupported
                    ),
                    trailing = {
                        AppSwitch(
                            checked = useDynamicColor,
                            onCheckedChange = onDynamicColorChanged,
                            enabled = isDynamicColorSupported
                        )
                    }
                )
            }
            SettingsGroup(modifier = Modifier.selectableGroup()) {
                AppThemePreset.ALL_PRESETS.forEachIndexed { index, preset ->
                    if (index > 0) SettingsDivider()
                    val (accent, background) = preset.previewColors(dark)
                    val selected = !useDynamicColor && !appThemePackActive && preset.id == activePreset.id
                    SettingsRow(
                        title = stringResource(preset.nameRes),
                        enabled = !useDynamicColor,
                        modifier = Modifier.selectable(
                            selected = selected,
                            enabled = !useDynamicColor,
                            role = Role.RadioButton
                        ) { onPresetSelected(preset.id) },
                        trailing = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .background(background, CircleShape)
                                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Box(Modifier.size(12.dp).background(accent, CircleShape))
                                }
                                Box(Modifier.size(20.dp)) {
                                    if (selected) SelectedAppearanceOption()
                                }
                            }
                        }
                    )
                }
            }

            SettingsGroupHeader(stringResource(R.string.nav_bar_style_section))
            SettingsGroup(modifier = Modifier.selectableGroup()) {
                NavBarStyle.entries.forEachIndexed { index, style ->
                    if (index > 0) SettingsDivider()
                    val selected = style == navBarStyle
                    SettingsRow(
                        title = stringResource(
                            when (style) {
                                NavBarStyle.DEFAULT -> R.string.nav_bar_style_default
                                NavBarStyle.LIQUID_GLASS -> R.string.nav_bar_style_liquid_glass
                                NavBarStyle.MIUI -> R.string.nav_bar_style_miui
                            }
                        ),
                        subtitle = if (style == NavBarStyle.LIQUID_GLASS) {
                            stringResource(R.string.nav_bar_style_liquid_glass_desc)
                        } else null,
                        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) {
                            onNavBarStyleSelected(style)
                        },
                        trailing = { if (selected) SelectedAppearanceOption() }
                    )
                }
            }

            FontSettingsSection(
                fontSettings = fontSettings,
                onModeSelected = onFontModeSelected,
                onImportFont = onImportFont,
                onClearCustomFont = onClearCustomFont,
                onFontScaleChanged = onFontScaleChanged,
                onLineHeightScaleChanged = onLineHeightScaleChanged
            )

            SettingsGroupHeader(stringResource(R.string.appearance_customization_section))
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Package,
                    title = stringResource(R.string.appearance_pack_title),
                    subtitle = if (activePackCount > 0) {
                        pluralStringResource(R.plurals.appearance_pack_active_count, activePackCount, activePackCount)
                    } else stringResource(R.string.appearance_pack_entry_desc),
                    onClick = onOpenThemePacks
                )
            }
        }
    }
}

@Composable
internal fun SelectedAppearanceOption() {
    Icon(
        imageVector = FeatherIcons.Check,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(20.dp)
    )
}
