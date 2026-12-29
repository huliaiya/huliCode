package com.hulicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.feature.agent.domain.phone.AccessibilityControlManager
import com.hulicode.feature.agent.domain.phone.AccessibilityStatus
import com.hulicode.feature.agent.domain.phone.RootManager
import com.hulicode.feature.agent.domain.phone.RootState
import com.hulicode.feature.agent.domain.shizuku.ShizukuManager
import com.hulicode.feature.agent.domain.shizuku.ShizukuState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 无障碍手机控制与 Root 权限的设置页状态与操作入口。 */
@HiltViewModel
class PhoneControlViewModel @Inject constructor(
    private val accessibilityControlManager: AccessibilityControlManager,
    private val rootManager: RootManager,
    private val shizukuManager: ShizukuManager
) : ViewModel() {

    val accessibilityEnabled: StateFlow<Boolean> = accessibilityControlManager.enabled
    val accessibilityStatus: StateFlow<AccessibilityStatus> = accessibilityControlManager.status
    val rootState: StateFlow<RootState> = rootManager.state
    val autoRestoreEnabled: StateFlow<Boolean> = accessibilityControlManager.autoRestoreEnabled
    val writeSecureGranted: StateFlow<Boolean> = accessibilityControlManager.writeSecureGranted

    fun refreshAccessibility() = accessibilityControlManager.refresh()

    fun openAccessibilitySettings() = accessibilityControlManager.openAccessibilitySettings()

    fun setAutoRestoreEnabled(enabled: Boolean) =
        accessibilityControlManager.setAutoRestoreEnabled(enabled)

    /**
     * 一键授权 WRITE_SECURE_SETTINGS：Shizuku 就绪走 shell pm grant，
     * 否则 root 就绪走 su；执行后以 checkSelfPermission 验证为准，
     * 都不可用时界面展示电脑 ADB 命令降级手动。
     */
    fun grantWriteSecureSettings(packageName: String) {
        viewModelScope.launch {
            val manager = accessibilityControlManager
            if (!manager.keeper.writeSecureSettingsGranted()) {
                val command =
                    "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
                runCatching {
                    when {
                        shizukuManager.state.value == ShizukuState.READY ->
                            shizukuManager.runCommand(command, 15_000L)
                        rootManager.state.value == RootState.READY ->
                            rootManager.runCommand(command, 15_000L)
                        else -> Unit
                    }
                }
            }
            manager.refresh()
            if (manager.keeper.writeSecureSettingsGranted()) {
                manager.keeper.checkAsync("授权完成")
            }
        }
    }

    fun checkRoot() {
        viewModelScope.launch { rootManager.checkRoot() }
    }
}
