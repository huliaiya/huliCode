package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.preferencesDataStoreFile
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.terminal.data.repository.terminalDataStore
import kotlinx.coroutines.flow.first

internal val THEME_MODE_KEY = stringPreferencesKey("theme_mode")
internal val DARK_THEME_KEY = booleanPreferencesKey("dark_theme_enabled")
internal val THEME_PRESET_KEY = stringPreferencesKey("theme_preset_id")
internal val DYNAMIC_COLOR_KEY = booleanPreferencesKey("dynamic_color_enabled")
internal val BACKGROUND_IMAGE_KEY = stringPreferencesKey("background_image_path")
internal val PERSONAL_BACKGROUND_HIDDEN_KEY = booleanPreferencesKey("personal_background_hidden")
internal val BACKGROUND_ALPHA_KEY = floatPreferencesKey("background_alpha")
internal val BACKGROUND_ALPHA_MIGRATED_KEY = booleanPreferencesKey("background_alpha_v2_migrated")
internal val TERMINAL_THEME_KEY = stringPreferencesKey("terminal_theme_id")
internal val THEME_PACK_SELECTION_KEY = stringPreferencesKey("theme_pack_selection")
internal val FONT_MODE_KEY = stringPreferencesKey("font_mode")
internal val CUSTOM_FONT_PATH_KEY = stringPreferencesKey("custom_font_path")
internal val CUSTOM_FONT_NAME_KEY = stringPreferencesKey("custom_font_name")
internal val FONT_SCALE_KEY = floatPreferencesKey("font_scale")
internal val FONT_LINE_HEIGHT_SCALE_KEY = floatPreferencesKey("font_line_height_scale")
internal val NAV_BAR_STYLE_KEY = stringPreferencesKey("nav_bar_style")
internal val CARD_ALPHA_KEY = floatPreferencesKey("card_alpha")
internal val BACKGROUND_BLUR_KEY = floatPreferencesKey("background_blur_dp")
internal val NAV_BAR_ALPHA_KEY = floatPreferencesKey("nav_bar_alpha")
internal val CARD_CORNER_RADIUS_KEY = floatPreferencesKey("card_corner_radius_dp")
internal val CUSTOM_PRIMARY_KEY = stringPreferencesKey("custom_theme_primary")
internal val CUSTOM_SECONDARY_KEY = stringPreferencesKey("custom_theme_secondary")
internal val CUSTOM_TERTIARY_KEY = stringPreferencesKey("custom_theme_tertiary")
internal val CUSTOM_BACKGROUND_KEY = stringPreferencesKey("custom_theme_background")
internal val LIQUID_GLASS_GLOBAL_KEY = booleanPreferencesKey("liquid_glass_global")
internal val MIUI_GLOBAL_KEY = booleanPreferencesKey("miui_global")
internal val POPUP_MENU_MATERIAL_KEY = stringPreferencesKey("popup_menu_material")

private val APPEARANCE_MIGRATED_KEY = booleanPreferencesKey("appearance_migrated")

internal val Context.themeDataStore by preferencesDataStore(
    name = "theme_prefs",
    corruptionHandler = preferencesCorruptionHandler,
    produceMigrations = { listOf(AppearancePreferencesMigration(it)) }
)

internal val Context.legacyBackgroundDataStore by preferencesDataStore(
    name = "background_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

private class AppearancePreferencesMigration(private val context: Context) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean = currentData[APPEARANCE_MIGRATED_KEY] != true

    override suspend fun migrate(currentData: Preferences): Preferences {
        val background = if (context.preferencesDataStoreFile("background_prefs").isFile) {
            context.legacyBackgroundDataStore.data.first()
        } else emptyPreferences()
        val terminal = if (context.preferencesDataStoreFile("terminal_settings_prefs").isFile) {
            context.terminalDataStore.data.first()
        } else emptyPreferences()
        return currentData.toMutablePreferences().apply {
            (this[BACKGROUND_IMAGE_KEY] ?: background[BACKGROUND_IMAGE_KEY])?.let { this[BACKGROUND_IMAGE_KEY] = it }
            (this[BACKGROUND_ALPHA_KEY] ?: background[BACKGROUND_ALPHA_KEY])?.let { this[BACKGROUND_ALPHA_KEY] = it }
            (this[TERMINAL_THEME_KEY] ?: terminal[TERMINAL_THEME_KEY])?.let { this[TERMINAL_THEME_KEY] = it }
            this[APPEARANCE_MIGRATED_KEY] = true
        }
    }

    override suspend fun cleanUp() = Unit
}

internal fun MutablePreferences.resetAppearanceSourcePreferences() {
    remove(THEME_PACK_SELECTION_KEY)
    // 明暗（含旧版深色开关）、配色方案、动态取色与自定义四色一并清掉，
    // 否则恢复默认后旧明暗/旧四色仍在，日后切回自定义还会「复活」。
    remove(THEME_MODE_KEY)
    remove(DARK_THEME_KEY)
    remove(THEME_PRESET_KEY)
    remove(DYNAMIC_COLOR_KEY)
    remove(CUSTOM_PRIMARY_KEY)
    remove(CUSTOM_SECONDARY_KEY)
    remove(CUSTOM_TERTIARY_KEY)
    remove(CUSTOM_BACKGROUND_KEY)
    remove(TERMINAL_THEME_KEY)
    remove(BACKGROUND_ALPHA_KEY)
    // 个性化调节一并回默认（卡片/导航透明度、模糊、圆角、液态玻璃、导航风格、字体倍率）。
    remove(CARD_ALPHA_KEY)
    remove(NAV_BAR_ALPHA_KEY)
    remove(BACKGROUND_BLUR_KEY)
    remove(CARD_CORNER_RADIUS_KEY)
    remove(LIQUID_GLASS_GLOBAL_KEY)
    remove(MIUI_GLOBAL_KEY)
    remove(POPUP_MENU_MATERIAL_KEY)
    remove(NAV_BAR_STYLE_KEY)
    remove(FONT_MODE_KEY)
    remove(CUSTOM_FONT_PATH_KEY)
    remove(CUSTOM_FONT_NAME_KEY)
    remove(FONT_SCALE_KEY)
    remove(FONT_LINE_HEIGHT_SCALE_KEY)
    this[PERSONAL_BACKGROUND_HIDDEN_KEY] = true
}

internal fun Preferences.appThemeMode(): AppThemeMode =
    AppThemeMode.fromPersisted(this[THEME_MODE_KEY])
        ?: this[DARK_THEME_KEY]?.let { if (it) AppThemeMode.DARK else AppThemeMode.LIGHT }
        ?: AppThemeMode.AUTO
