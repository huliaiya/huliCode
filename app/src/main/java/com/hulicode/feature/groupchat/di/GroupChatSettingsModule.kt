package com.hulicode.feature.groupchat.di

import com.hulicode.feature.groupchat.presentation.GroupChatSettingsContributionImpl
import com.hulicode.feature.settings.plugin.GroupChatSettingsContribution
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 将设置页依赖的 AI 群聊设置页面端口绑定到 groupchat 侧实现。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class GroupChatSettingsModule {

    @Binds
    abstract fun bindGroupChatSettingsContribution(
        impl: GroupChatSettingsContributionImpl
    ): GroupChatSettingsContribution
}
