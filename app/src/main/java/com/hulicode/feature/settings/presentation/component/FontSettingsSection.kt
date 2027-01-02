package com.hulicode.feature.settings.presentation.component

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AppSlider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.FontSettings

/** 外观页字体设置：跟随系统/内置/自定义导入，字号与行高倍率。 */
@Composable
internal fun FontSettingsSection(
    fontSettings: FontSettings,
    onModeSelected: (FontMode) -> Unit,
    onImportFont: (Uri) -> Unit,
    onClearCustomFont: () -> Unit,
    onFontScaleChanged: (Float) -> Unit,
    onLineHeightScaleChanged: (Float) -> Unit
) {
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) onImportFont(uri)
    }
    SettingsGroupHeader(stringResource(R.string.font_settings_section))
    SettingsGroup(modifier = Modifier.selectableGroup()) {
        val options = listOf(
            FontMode.SYSTEM to R.string.font_mode_system,
            FontMode.SANS_SERIF to R.string.font_mode_sans_serif,
            FontMode.SERIF to R.string.font_mode_serif,
            FontMode.MONOSPACE to R.string.font_mode_monospace
        )
        options.forEachIndexed { index, (mode, labelRes) ->
            if (index > 0) SettingsDivider()
            val selected = fontSettings.mode == mode
            SettingsRow(
                title = stringResource(labelRes),
                subtitle = if (mode == FontMode.SYSTEM) stringResource(R.string.font_mode_system_desc) else null,
                modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) { onModeSelected(mode) },
                trailing = { if (selected) SelectedAppearanceOption() }
            )
        }
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.font_mode_custom),
            subtitle = fontSettings.customFontName ?: stringResource(R.string.font_mode_custom_desc),
            onClick = { fontPicker.launch("*/*") },
            trailing = { if (fontSettings.mode == FontMode.CUSTOM) SelectedAppearanceOption() }
        )
        if (fontSettings.customFontPath != null) {
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.font_clear_custom),
                subtitle = stringResource(R.string.font_clear_custom_desc),
                onClick = onClearCustomFont
            )
        }
    }
    SettingsGroup {
        Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
            Text(
                text = stringResource(R.string.font_scale_label, (fontSettings.fontScale * 100).toInt()),
                style = MaterialTheme.typography.bodyMedium
            )
            AppSlider(
                value = fontSettings.fontScale,
                onValueChange = onFontScaleChanged,
                valueRange = FontSettings.MIN_FONT_SCALE..FontSettings.MAX_FONT_SCALE
            )
            Text(
                text = stringResource(R.string.font_line_height_label, (fontSettings.lineHeightScale * 100).toInt()),
                style = MaterialTheme.typography.bodyMedium
            )
            AppSlider(
                value = fontSettings.lineHeightScale,
                onValueChange = onLineHeightScaleChanged,
                valueRange = FontSettings.MIN_LINE_HEIGHT_SCALE..FontSettings.MAX_LINE_HEIGHT_SCALE
            )
            Text(
                text = stringResource(R.string.font_preview),
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}
