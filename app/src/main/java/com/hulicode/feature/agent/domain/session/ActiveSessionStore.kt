package com.hulicode.feature.agent.domain.session

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 当前聊天页选中的本地会话 id，供 Git 页等独立页面跟随会话仓库。 */
@Singleton
class ActiveSessionStore @Inject constructor() {
    private val _current = MutableStateFlow<String?>(null)
    val current: StateFlow<String?> = _current.asStateFlow()

    fun set(sessionId: String?) {
        _current.value = sessionId
    }
}
