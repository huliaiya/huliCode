package com.hulicode.core.ui

import androidx.compose.runtime.compositionLocalOf

/**
 * 设置搜索跳转后的目标行标题。
 *
 * 设置菜单搜索命中具体设置项后，把该行标题写进本 CompositionLocal；分区页里
 * 标题相同的 [SettingsRow] 会滚动到可视区并短暂高亮，避免用户跳过来却找不到在哪。
 * 为 null 或已过期时所有行行为不变。
 */
val LocalSettingsFocusTitle = compositionLocalOf<String?> { null }
