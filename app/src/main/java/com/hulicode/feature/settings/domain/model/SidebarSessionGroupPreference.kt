package com.hulicode.feature.settings.domain.model

/**
 * 侧边栏会话时间分组：决定打开侧边栏时哪些分组默认展开。
 *
 * 默认只展开置顶与今天，其余分组默认收起；用户可在「偏好设置」中调整。
 */
enum class SidebarSessionGroupPreference(val key: String) {
    PINNED("pinned"),
    TODAY("today"),
    YESTERDAY("yesterday"),
    LAST_7_DAYS("7d"),
    LAST_30_DAYS("30d"),
    OLDER("older");

    companion object {
        val DEFAULT_EXPANDED: Set<SidebarSessionGroupPreference> = setOf(PINNED, TODAY)

        fun fromGroupKey(groupKey: String): SidebarSessionGroupPreference? = when (groupKey) {
            "pinned" -> PINNED
            "today" -> TODAY
            "yesterday" -> YESTERDAY
            "7d" -> LAST_7_DAYS
            "30d" -> LAST_30_DAYS
            else -> if (MONTH_GROUP.matches(groupKey)) OLDER else null
        }

        private val MONTH_GROUP = Regex("^\\d{4}-\\d{2}$")
    }
}
