package com.hulicode.feature.settings.data.repository

import com.hulicode.feature.settings.domain.model.NavBarStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** 底部导航栏风格持久化，与外观设置共用同一 DataStore。 */
@Singleton
class NavBarStyleRepository @Inject constructor(
    private val themePacks: ThemePackRepository
) {
    val styleFlow: Flow<NavBarStyle> = themePacks.preferences.map { prefs ->
        NavBarStyle.fromPersisted(prefs[NAV_BAR_STYLE_KEY])
    }

    suspend fun snapshot(): NavBarStyle = styleFlow.first()

    suspend fun setStyle(style: NavBarStyle) {
        themePacks.editAppearance { it[NAV_BAR_STYLE_KEY] = style.name }
    }
}
