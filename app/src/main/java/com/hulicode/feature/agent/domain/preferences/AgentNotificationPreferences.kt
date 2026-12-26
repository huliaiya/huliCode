package com.hulicode.feature.agent.domain.preferences

import kotlinx.coroutines.flow.Flow

/** agent 运行时的通知与提示音开关；由 settings 侧实现并绑定。 */
interface AgentNotificationPreferences {
    /** 超级岛开关（默认开）：开时实时通知前后台都发，驱动系统岛/焦点通知。 */
    val superIslandEnabled: Flow<Boolean>
    val liveNotificationEnabled: Flow<Boolean>
    val approvalNotificationEnabled: Flow<Boolean>
    val soundEnabled: Flow<Boolean>
    suspend fun isSoundEnabled(): Boolean
}
