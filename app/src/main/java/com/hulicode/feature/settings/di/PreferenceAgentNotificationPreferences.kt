package com.hulicode.feature.settings.di

import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.hulicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.GeneralSettingsRepository
import com.hulicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/** 把 agent 提示音、实时通知与审批通知三个开关按 agent 侧端口暴露。 */
@Singleton
class PreferenceAgentNotificationPreferences @Inject constructor(
    private val sound: AgentSoundSettingsRepository,
    live: LiveNotificationSettingsRepository,
    approval: ApprovalNotificationSettingsRepository,
    private val general: GeneralSettingsRepository
) : AgentNotificationPreferences {

    override val superIslandEnabled: Flow<Boolean> = general.superIslandEnabledFlow

    override val liveNotificationEnabled: Flow<Boolean> = live.enabledFlow

    override val approvalNotificationEnabled: Flow<Boolean> = approval.enabledFlow

    override val soundEnabled: Flow<Boolean> = sound.enabledFlow

    override suspend fun isSoundEnabled(): Boolean = sound.isEnabled()

    override val floatingWindowSettings =
        general.floatingWindowSettingsFlow

    override suspend fun saveFloatingWindowPosition(x: Int, y: Int) =
        general.saveFloatingWindowPosition(x, y)
}
