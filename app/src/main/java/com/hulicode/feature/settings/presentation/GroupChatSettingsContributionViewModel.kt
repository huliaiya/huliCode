package com.hulicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import com.hulicode.feature.settings.plugin.GroupChatSettingsContribution
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/** 把 groupchat 侧的 AI 群聊设置页面端口带进设置页组合树。 */
@HiltViewModel
class GroupChatSettingsContributionViewModel @Inject constructor(
    val contribution: GroupChatSettingsContribution
) : ViewModel()
