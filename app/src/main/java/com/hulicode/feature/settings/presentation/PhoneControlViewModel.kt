package com.hulicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.feature.agent.domain.phone.AccessibilityControlManager
import com.hulicode.feature.agent.domain.phone.AccessibilityStatus
import com.hulicode.feature.agent.domain.phone.RootManager
import com.hulicode.feature.agent.domain.phone.RootState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 无障碍手机控制与 Root 权限的设置页状态与操作入口。 */
@HiltViewModel
class PhoneControlViewModel @Inject constructor(
    private val accessibilityControlManager: AccessibilityControlManager,
    private val rootManager: RootManager
) : ViewModel() {

    val accessibilityEnabled: StateFlow<Boolean> = accessibilityControlManager.enabled
    val accessibilityStatus: StateFlow<AccessibilityStatus> = accessibilityControlManager.status
    val rootState: StateFlow<RootState> = rootManager.state

    fun refreshAccessibility() = accessibilityControlManager.refresh()

    fun openAccessibilitySettings() = accessibilityControlManager.openAccessibilitySettings()

    fun checkRoot() {
        viewModelScope.launch { rootManager.checkRoot() }
    }
}
