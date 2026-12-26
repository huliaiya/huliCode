package com.hulicode.feature.settings.di

import com.hulicode.core.net.GitHubMirrorLookup
import com.hulicode.feature.agent.domain.notification.AgentPushNotifier
import com.hulicode.feature.agent.domain.preferences.AgentNotificationPreferences
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.preferences.AppLanguageSettings
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopPreferences
import com.hulicode.feature.agent.domain.preferences.SessionModeMemory
import com.hulicode.feature.agent.domain.preferences.ToolSafetyPreferences
import com.hulicode.feature.settings.data.repository.GeneralSettingsRepository
import com.hulicode.feature.settings.data.repository.GitHubMirrorSettingsRepository
import com.hulicode.feature.settings.data.repository.ReasoningLoopSettingsRepository
import com.hulicode.feature.settings.data.repository.ToolSafetySettingsRepository
import com.hulicode.feature.settings.data.remote.PushNotificationDispatcher
import com.hulicode.feature.settings.domain.model.PushNotificationSender
import com.hulicode.feature.terminal.domain.KeepalivePreferences
import com.hulicode.feature.workspace.domain.WorkspaceRemovalSettings
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 把「偏好设置」仓储绑定到 core / agent / terminal / workspace 侧定义的只读端口。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SettingsPortsModule {

    @Binds
    abstract fun bindGitHubMirrorLookup(impl: GitHubMirrorSettingsRepository): GitHubMirrorLookup

    @Binds
    abstract fun bindAgentRuntimeSettings(impl: GeneralSettingsRepository): AgentRuntimeSettings

    @Binds
    abstract fun bindReasoningLoopPreferences(impl: ReasoningLoopSettingsRepository): ReasoningLoopPreferences

    @Binds
    abstract fun bindSessionModeMemory(impl: GeneralSettingsRepository): SessionModeMemory

    @Binds
    abstract fun bindWorkspaceRemovalSettings(impl: GeneralSettingsRepository): WorkspaceRemovalSettings

    @Binds
    abstract fun bindToolSafetyPreferences(impl: ToolSafetySettingsRepository): ToolSafetyPreferences

    @Binds
    abstract fun bindAgentNotificationPreferences(
        impl: PreferenceAgentNotificationPreferences
    ): AgentNotificationPreferences

    @Binds
    abstract fun bindAgentPushNotifier(impl: PushNotificationDispatcher): AgentPushNotifier

    @Binds
    abstract fun bindPushNotificationSender(impl: PushNotificationDispatcher): PushNotificationSender

    @Binds
    abstract fun bindKeepalivePreferences(impl: PreferenceKeepalivePreferences): KeepalivePreferences

    @Binds
    abstract fun bindAppLanguageSettings(impl: PreferenceAppLanguageSettings): AppLanguageSettings
}
