package com.hulicode.feature.settings.presentation.section

import com.hulicode.core.net.DEFAULT_GITHUB_MIRROR
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.feature.settings.data.repository.GitHubMirrorSettingsRepository
import com.hulicode.feature.settings.data.repository.MirrorSpeedTestState
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** GitHub 加速镜像（偏好设置 → 网络）：更新包、插件商店、仓库数据与插件进程共用，空串表示直连。 */
@ViewModelScoped
class GitHubMirrorStateHolder @Inject constructor(
    private val repository: GitHubMirrorSettingsRepository
) : SectionStateHolder() {
    private val _mirror = MutableStateFlow(DEFAULT_GITHUB_MIRROR)
    val mirror: StateFlow<String> = _mirror.asStateFlow()

    private val _mode = MutableStateFlow(GitHubMirrorMode.AUTO)
    val mode: StateFlow<GitHubMirrorMode> = _mode.asStateFlow()

    private val _speedTestState = MutableStateFlow(MirrorSpeedTestState())
    val speedTestState: StateFlow<MirrorSpeedTestState> = _speedTestState.asStateFlow()

    override fun onAttached() {
        viewModelScope.launch {
            repository.mirror.collect { _mirror.value = it }
        }
        viewModelScope.launch {
            repository.mode.collect { _mode.value = it }
        }
        viewModelScope.launch {
            repository.speedTestState.collect { _speedTestState.value = it }
        }
    }

    fun setMirror(value: String) {
        viewModelScope.launch { repository.setMirror(value) }
    }

    fun setAutoMode() {
        viewModelScope.launch {
            repository.setAutoMode()
            repository.speedTestAndSelect()
        }
    }

    fun setCustomMirror(value: String) {
        viewModelScope.launch { repository.setCustomMirror(value) }
    }

    fun setDirect() {
        viewModelScope.launch { repository.setDirect() }
    }

    fun setProxy() {
        viewModelScope.launch { repository.setProxy() }
    }

    fun retest() {
        viewModelScope.launch { repository.speedTestAndSelect() }
    }
}
