package com.hulicode.core.ui

import android.content.Context
import android.view.View
import android.view.ViewParent
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import com.hulicode.core.theme.LocalScreenCaptureBlocked

/**
 * 禁止截屏录屏在弹层独立窗口上的落地。
 *
 * 主窗口的 FLAG_SECURE 不传播到 Compose 的 Dialog / ModalBottomSheet /
 * Popup（DropdownMenu）——它们各是独立 Window，系统截图/录屏时只把
 * 带 FLAG_SECURE 的层遮黑，非 secure 的弹层层照常被拍到（凭据弹窗、
 * 模型 Key 底栏、菜单文字都会漏）。每个弹层窗口必须自己增删标志。
 *
 * 用法：在弹层内容组合的最外层调用一次（AlertDialog 放进 text/title
 * 槽、Dialog/BottomSheet/DropdownMenu 放进 content 槽首行）。标志跟随
 * [LocalScreenCaptureBlocked]（MainActivity 由开关流注入，默认 true
 * fail-safe），开关在弹层打开期间变化也即时增删，与主窗口/浮层同口径。
 *
 * SideEffect 在首帧绘制前执行，窗口加标志早于内容可见帧；即便如此，
 * 弹层窗口创建到首帧组合之间仍有极短窗口，截图恰好卡在这一帧的
 * 概率可忽略，但不是形式化保证。
 */
@Composable
fun SecureOverlayWindowEffect() {
    val blocked = LocalScreenCaptureBlocked.current
    val view = LocalView.current
    SideEffect {
        applySecureFlag(view, blocked)
    }
}

private fun applySecureFlag(view: View, blocked: Boolean) {
    // Dialog / ModalBottomSheet：沿父链找 DialogWindowProvider 拿真窗口。
    var parent: ViewParent? = view.parent
    while (parent != null) {
        if (parent is DialogWindowProvider) {
            val window = parent.window
            if (blocked) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            return
        }
        parent = parent.parent
    }
    // Popup（DropdownMenu）：组合宿主 View 本身经 WindowManager 挂载，
    // layoutParams 即窗口参数；沿父链找第一个带 WM 参数的 View。
    var current: View? = view
    while (current != null) {
        val lp = current.layoutParams as? WindowManager.LayoutParams
        if (lp != null) {
            val next = if (blocked) {
                lp.flags or WindowManager.LayoutParams.FLAG_SECURE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            }
            if (next != lp.flags) {
                lp.flags = next
                val wm = current.context
                    .getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                // 弹层已在消失途中时 updateViewLayout 会抛 IllegalArgument，
                // 标志无处可落也不需要落，吞掉即可。
                runCatching { wm?.updateViewLayout(current, lp) }
            }
            return
        }
        current = current.parent as? View
    }
    // 两条路都没找到独立窗口（预览/测试宿主）：无事可做，不误伤主窗口。
}
