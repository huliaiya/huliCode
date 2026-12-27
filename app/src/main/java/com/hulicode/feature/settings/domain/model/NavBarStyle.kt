package com.hulicode.feature.settings.domain.model

/** 底部导航栏风格：默认贴边栏、iOS 液态玻璃悬浮胶囊、MIUI 风格。 */
enum class NavBarStyle {
    DEFAULT,
    LIQUID_GLASS,
    MIUI;

    companion object {
        fun fromPersisted(value: String?): NavBarStyle =
            entries.firstOrNull { it.name == value } ?: DEFAULT
    }
}
