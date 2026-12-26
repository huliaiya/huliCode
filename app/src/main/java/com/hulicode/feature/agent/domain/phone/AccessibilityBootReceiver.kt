package com.hulicode.feature.agent.domain.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.hulicode.core.util.FileLogger

/**
 * 开机 / 应用更新后检查无障碍状态：
 * - 开关仍开着时系统会自动重绑服务，这里只刷新记录，不打扰用户；
 * - 开关被系统关闭（部分 OEM 更新/重启后会关）时，由管理器发一次恢复提醒，
 *   点击直达系统无障碍设置重新开启。应用不能自行开启无障碍，不绕过系统授权。
 */
class AccessibilityBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        runCatching {
            AccessibilityControlManager(context.applicationContext).refresh()
        }.onFailure {
            FileLogger.w(TAG, "开机/更新后无障碍状态检查失败: ${it.message}")
        }
    }

    private companion object {
        const val TAG = "AccessibilityBoot"
    }
}
