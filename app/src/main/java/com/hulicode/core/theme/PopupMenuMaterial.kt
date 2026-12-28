package com.hulicode.core.theme

/**
 * 弹出菜单材质（外观主题 → 个性化调节 → 弹出菜单材质）：
 *
 * - [GLASS]（默认）：半透明毛玻璃面 + 渐变高光描边，菜单在独立 Popup
 *   窗口里无法采样主窗口背景做真折射/模糊，用高不透明度的磨砂面保证
 *   文字可读、不与下层文字重叠发糊；
 * - [DEFAULT]：Material3 原样菜单面，跟随主题 surfaceContainer。
 */
enum class PopupMenuMaterial {
    DEFAULT,
    GLASS;

    companion object {
        fun fromPersisted(value: String?): PopupMenuMaterial =
            entries.firstOrNull { it.name == value } ?: GLASS
    }
}
