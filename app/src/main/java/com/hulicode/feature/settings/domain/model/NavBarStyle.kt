package com.hulicode.feature.settings.domain.model

/** 底部导航栏风格：三者均为悬浮胶囊：默认灰 pill、iOS 液态玻璃、MIUI 主题色浅底。 */
enum class NavBarStyle {
    DEFAULT,
    LIQUID_GLASS,
    MIUI;

    companion object {
        fun fromPersisted(value: String?): NavBarStyle =
            entries.firstOrNull { it.name == value } ?: DEFAULT
    }
}
