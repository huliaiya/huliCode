package com.hulicode.feature.settings.plugin

import androidx.compose.runtime.Composable

/**
 * groupchat feature 向设置页提供的「AI 群聊设置」页面入口，实现由 groupchat 侧经 Hilt 绑定。
 * 不放在 presentation 包下，避免 ArchitectureRulesTest 的 R4 跨 feature presentation 引用。
 */
interface GroupChatSettingsContribution {
    @Composable
    fun Section()
}
