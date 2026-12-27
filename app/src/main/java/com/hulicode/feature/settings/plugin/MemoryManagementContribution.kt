package com.hulicode.feature.settings.plugin

import androidx.compose.runtime.Composable

/**
 * agent feature 向设置页提供的「记忆管理」页面入口，实现由 agent 侧经 Hilt 绑定。
 * 不放在 presentation 包下，避免 ArchitectureRulesTest 的 R4 跨 feature presentation 引用。
 */
interface MemoryManagementContribution {
    @Composable
    fun Section()
}
