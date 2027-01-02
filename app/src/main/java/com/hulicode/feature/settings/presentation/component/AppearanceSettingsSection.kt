package com.hulicode.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState as rememberHScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import com.hulicode.core.ui.AppSlider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.AppThemePreset
import com.hulicode.core.theme.CUSTOM_THEME_PRESET_ID
import com.hulicode.core.theme.normalizeHexColor
import com.hulicode.core.theme.parseHexColor
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.globalCardSurface
import com.hulicode.core.theme.PopupMenuMaterial
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.isDynamicColorSupported
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.ContentWidth
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.feature.settings.domain.model.AppThemeMode
import android.net.Uri
import com.hulicode.feature.settings.domain.model.FontMode
import com.hulicode.feature.settings.domain.model.FontSettings
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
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
    onNavBarStyleSelected: (NavBarStyle) -> Unit = {},
    backgroundAlpha: Float = BackgroundSettingsRepository.DEFAULT_ALPHA,
    hasBackgroundImage: Boolean = false,
    onBackgroundAlphaChanged: (Float) -> Unit = {},
    cardAlpha: Float = 1f,
    onCardAlphaChanged: (Float) -> Unit = {},
    backgroundBlurDp: Float = 0f,
    onBackgroundBlurChanged: (Float) -> Unit = {},
    navBarAlpha: Float = 1f,
    onNavBarAlphaChanged: (Float) -> Unit = {},
    cardCornerRadiusDp: Float = 14f,
    onCardCornerRadiusChanged: (Float) -> Unit = {},
    customPrimary: String = "#2563EB",
    customSecondary: String = "#0284C7",
    customTertiary: String = "#16A34A",
    customBackground: String = "#F4F5F7",
    onCustomThemeColorChanged: (String, String) -> Unit = { _, _ -> },
    liquidGlassGlobal: Boolean = false,
    onLiquidGlassGlobalChanged: (Boolean) -> Unit = {},
    miuiGlobal: Boolean = false,
    onMiuiGlobalChanged: (Boolean) -> Unit = {},
    popupMenuMaterial: PopupMenuMaterial = PopupMenuMaterial.GLASS,
    onPopupMenuMaterialSelected: (PopupMenuMaterial) -> Unit = {}
) {
    val useDynamicColor = isDynamicColorSupported && dynamicColorEnabled
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val activePreset = AppThemePreset.findById(presetId)
    // 背景透明度滑块由本地状态驱动（与背景图弹窗同一理由）：落盘有防抖、回读会带着整页
    // 重组，直接绑外部值滑块跟不上手指。外部值被别处改动（弹窗/主题包）时再同步进来，
    // 拖动自身的回读与滑块位置只差映射取整，不触发同步。
    var backgroundSliderPercent by remember {
        mutableFloatStateOf(BackgroundSettingsRepository.alphaToSlider(backgroundAlpha))
    }
    LaunchedEffect(backgroundAlpha) {
        val externalPercent = BackgroundSettingsRepository.alphaToSlider(backgroundAlpha)
        // 阈值只防拖动回读取整抖动（<0.5），此前 >1 会让主题包/恢复
        // 默认的小幅变更（≤1%）滑块停在旧值与实际生效不一致。
        if (kotlin.math.abs(externalPercent - backgroundSliderPercent) > 0.5f) {
            backgroundSliderPercent = externalPercent
        }
    }
    // alpha 提交节流：拖动中只更新本地滑杆位置，至多每 250ms 提交
    // 一次预览、松手必提交终值。此前每个拖动值都提交，80ms 防抖
    // 挡不住慢拖的连续落盘，每次回读都带着主题/玻璃层整树重组。
    var backgroundAlphaLastCommitMs by remember { mutableLongStateOf(0L) }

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
                    val selected = !useDynamicColor && !appThemePackActive && presetId != CUSTOM_THEME_PRESET_ID && preset.id == activePreset.id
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

            SettingsGroup {
                val customSelected = !useDynamicColor && !appThemePackActive &&
                    presetId == CUSTOM_THEME_PRESET_ID
                SettingsRow(
                    title = stringResource(R.string.theme_preset_custom),
                    subtitle = stringResource(R.string.theme_custom_desc),
                    enabled = !useDynamicColor,
                    modifier = Modifier.selectable(
                        selected = customSelected,
                        enabled = !useDynamicColor,
                        role = Role.RadioButton
                    ) { onPresetSelected(CUSTOM_THEME_PRESET_ID) },
                    trailing = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .background(
                                        parseHexColor(customBackground) ?: MaterialTheme.colorScheme.background,
                                        CircleShape
                                    )
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.size(12.dp).background(
                                        parseHexColor(customPrimary) ?: MaterialTheme.colorScheme.primary,
                                        CircleShape
                                    )
                                )
                            }
                            Box(Modifier.size(20.dp)) {
                                if (customSelected) SelectedAppearanceOption()
                            }
                        }
                    }
                )
                if (customSelected) {
                    SettingsDivider()
                    Column(
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        CustomColorEditor(
                            label = stringResource(R.string.theme_custom_primary),
                            value = customPrimary,
                            onChanged = { onCustomThemeColorChanged("primary", it) }
                        )
                        CustomColorEditor(
                            label = stringResource(R.string.theme_custom_secondary),
                            value = customSecondary,
                            onChanged = { onCustomThemeColorChanged("secondary", it) }
                        )
                        CustomColorEditor(
                            label = stringResource(R.string.theme_custom_tertiary),
                            value = customTertiary,
                            onChanged = { onCustomThemeColorChanged("tertiary", it) }
                        )
                        CustomColorEditor(
                            label = stringResource(R.string.theme_custom_background),
                            value = customBackground,
                            onChanged = { onCustomThemeColorChanged("background", it) }
                        )
                    }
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

            SettingsGroupHeader(stringResource(R.string.settings_background_image))
            SettingsGroup {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg)
                        .padding(top = Spacing.md, bottom = Spacing.sm)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.settings_background_image_alpha),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            // 背景不透明度口径：百分比即实际不透明度，0% 完全透明、100% 背景图完全显示。
                            text = "${backgroundSliderPercent.toInt()}%",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    AppSlider(
                        value = backgroundSliderPercent,
                        onValueChange = { opacityPercent ->
                            backgroundSliderPercent = opacityPercent
                            val nowMs = android.os.SystemClock.uptimeMillis()
                            if (nowMs - backgroundAlphaLastCommitMs >= 250L) {
                                backgroundAlphaLastCommitMs = nowMs
                                onBackgroundAlphaChanged(
                                    BackgroundSettingsRepository.sliderToAlpha(opacityPercent)
                                )
                            }
                        },
                        onValueChangeFinished = {
                            backgroundAlphaLastCommitMs =
                                android.os.SystemClock.uptimeMillis()
                            onBackgroundAlphaChanged(
                                BackgroundSettingsRepository.sliderToAlpha(backgroundSliderPercent)
                            )
                        },
                        valueRange = 0f..100f
                    )
                    if (!hasBackgroundImage) {
                        Text(
                            text = stringResource(R.string.settings_background_image_none),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = Spacing.sm)
                        )
                    }
                }
            }

            SettingsGroupHeader(stringResource(R.string.appearance_personalization_section))
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.appearance_popup_menu_material),
                    subtitle = stringResource(R.string.appearance_popup_menu_material_desc)
                )
                SettingsDivider()
                PopupMenuMaterial.entries.forEachIndexed { index, material ->
                    if (index > 0) SettingsDivider()
                    val selected = material == popupMenuMaterial
                    SettingsRow(
                        title = stringResource(
                            when (material) {
                                PopupMenuMaterial.DEFAULT -> R.string.appearance_popup_menu_material_default
                                PopupMenuMaterial.GLASS -> R.string.appearance_popup_menu_material_glass
                            }
                        ),
                        subtitle = if (material == PopupMenuMaterial.GLASS) {
                            stringResource(R.string.appearance_popup_menu_material_glass_desc)
                        } else null,
                        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) {
                            onPopupMenuMaterialSelected(material)
                        },
                        trailing = { if (selected) SelectedAppearanceOption() }
                    )
                }
            }
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.appearance_liquid_glass_global),
                    subtitle = stringResource(R.string.appearance_liquid_glass_global_desc),
                    trailing = {
                        AppSwitch(
                            checked = liquidGlassGlobal,
                            onCheckedChange = onLiquidGlassGlobalChanged
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.appearance_miui_global),
                    subtitle = stringResource(R.string.appearance_miui_global_desc),
                    trailing = {
                        AppSwitch(
                            checked = miuiGlobal,
                            onCheckedChange = onMiuiGlobalChanged
                        )
                    }
                )
            }
            SettingsGroup {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg)
                        .padding(top = Spacing.md, bottom = Spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    PersonalizationSlider(
                        label = stringResource(R.string.appearance_card_transparency),
                        value = (1f - cardAlpha) * 100f,
                        valueRange = 0f..70f,
                        valueText = { "${it.toInt()}%" },
                        // 卡片 alpha 进主题 colorScheme + static
                        // LocalCardAlpha，每次提交整树重组、逐卡玻璃
                        // 重绘：拖动中节流提交、松手提交终值。
                        throttleMs = 250L,
                        onChanged = { onCardAlphaChanged(1f - it / 100f) }
                    )
                    Text(
                        text = stringResource(R.string.appearance_card_transparency_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    PersonalizationSlider(
                        label = stringResource(R.string.appearance_nav_bar_transparency),
                        value = (1f - navBarAlpha) * 100f,
                        valueRange = 0f..60f,
                        valueText = { "${it.toInt()}%" },
                        onChanged = { onNavBarAlphaChanged(1f - it / 100f) }
                    )
                    PersonalizationSlider(
                        label = stringResource(R.string.appearance_background_blur),
                        value = backgroundBlurDp,
                        valueRange = 0f..24f,
                        valueText = { "${it.toInt()}dp" },
                        onChanged = onBackgroundBlurChanged
                    )
                    PersonalizationSlider(
                        label = stringResource(R.string.appearance_card_corner),
                        value = cardCornerRadiusDp,
                        valueRange = 0f..28f,
                        valueText = { "${it.toInt()}dp" },
                        onChanged = onCardCornerRadiusChanged
                    )
                    // 实时预览卡：直接吃当前语义卡面（已含卡片透明度）与圆角设置。
                    // 预览与实际同材质：玻璃真折射、MIUI 固定 16dp 无描边，
                    // 此前平面语义色+滑杆圆角，预览比真卡透且圆角撒谎。
                    val previewCorner = com.hulicode.core.ui.globalCardCornerDp(cardCornerRadiusDp).dp
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (com.hulicode.core.theme.LocalLiquidGlassGlobal.current ||
                                    com.hulicode.core.theme.LocalMiuiGlobal.current
                                ) {
                                    Modifier.globalCardSurface(
                                        RoundedCornerShape(previewCorner),
                                        MaterialTheme.semanticColors.cardSurface
                                    )
                                } else {
                                    Modifier.clip(RoundedCornerShape(previewCorner))
                                        .background(MaterialTheme.semanticColors.cardSurface)
                                        .border(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant,
                                            RoundedCornerShape(previewCorner)
                                        )
                                }
                            )
                            .padding(Spacing.md)
                    ) {
                        Column {
                            Text(
                                text = stringResource(R.string.appearance_preview_card),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.appearance_preview_card_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(Modifier.height(Spacing.sm))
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


@Composable
private fun PersonalizationSlider(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: (Float) -> String,
    // >0 时拖动中至多每 throttleMs 提交一次、松手必提交终值，
    // 本地位置照常逐帧跟手；0 保持逐值提交（模糊/圆角等便宜项）。
    throttleMs: Long = 0L,
    onChanged: (Float) -> Unit
) {
    var local by remember { mutableFloatStateOf(value) }
    var lastCommitMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(value) {
        // 同背景滑块：小幅外部变更也要同步，阈值只防取整抖动。
        if (kotlin.math.abs(value - local) > 0.05f) local = value
    }
    Column {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = valueText(local),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        AppSlider(
            value = local.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = {
                local = it
                if (throttleMs <= 0L) {
                    onChanged(it)
                } else {
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    if (nowMs - lastCommitMs >= throttleMs) {
                        lastCommitMs = nowMs
                        onChanged(it)
                    }
                }
            },
            onValueChangeFinished = {
                if (throttleMs > 0L) {
                    lastCommitMs = android.os.SystemClock.uptimeMillis()
                    onChanged(local)
                }
            },
            valueRange = valueRange,
            modifier = Modifier.semantics { contentDescription = "$label ${valueText(local)}" }
        )
    }
}

private val CustomColorPalette = listOf(
    "#2563EB", "#0284C7", "#16A34A", "#C15F3C", "#7C3AED", "#DB2777",
    "#DC2626", "#EA580C", "#CA8A04", "#0F766E", "#334155", "#F4F5F7",
    "#FFFFFF", "#111827", "#000000"
)

@Composable
private fun CustomColorEditor(
    label: String,
    value: String,
    onChanged: (String) -> Unit
) {
    var text by remember(label) { mutableStateOf(value) }
    // 外部变更同步（主题包/appControl/恢复默认改了四色）：本地文本与外部值
    // 规范化后不一致才覆盖，避免用户输入 #fff 这类简写时被回读改写打断。
    LaunchedEffect(value) {
        if (normalizeHexColor(text) != normalizeHexColor(value)) text = value
    }
    val parsed = parseHexColor(text)
    val invalid = text.isNotBlank() && parsed == null
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(parsed ?: Color.Transparent, CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
            )
            Spacer(Modifier.size(Spacing.sm))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = text,
                onValueChange = { input ->
                    text = input
                    normalizeHexColor(input)?.let(onChanged)
                },
                singleLine = true,
                isError = invalid,
                placeholder = { Text("#RRGGBB") },
                modifier = Modifier
                    .widthIn(max = 150.dp)
                    .semantics { contentDescription = label }
            )
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberHScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            CustomColorPalette.forEach { hex ->
                val isSelected = normalizeHexColor(text) == hex
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .background(parseHexColor(hex) ?: Color.Transparent, CircleShape)
                        .border(
                            if (isSelected) 2.dp else 1.dp,
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant,
                            CircleShape
                        )
                        .semantics {
                            contentDescription = "$label $hex"
                            selected = isSelected
                        }
                        .clickable(role = Role.RadioButton) {
                            text = hex
                            onChanged(hex)
                        }
                )
            }
        }
        if (invalid) {
            Text(
                text = stringResource(R.string.theme_custom_hex_invalid),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            )
        }
    }
}
