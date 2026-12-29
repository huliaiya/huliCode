package com.hulicode.feature.agent.domain.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * HuliCode 无障碍服务：读取当前活动窗口的节点树，并在用户授权后执行点击、长按、滑动、
 * 文本输入与系统全局动作。所有能力仅在 AI 调用 `PhoneControl` 工具且用户逐次确认后触发。
 */
@AndroidEntryPoint
class PhoneControlAccessibilityService : AccessibilityService() {

    @Inject
    lateinit var manager: AccessibilityControlManager

    override fun onServiceConnected() {
        super.onServiceConnected()
        manager.attach(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        manager.detach(this)
        // 返回 true 允许系统重绑时回调 onRebind，进程被杀/重启后更快恢复连接。
        return true
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        manager.attach(this)
    }

    override fun onDestroy() {
        manager.detach(this)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 节流心跳：校准连接状态并补登保活 owner，防前台服务被厂商
        // 回收后无障碍裸奔、退后台被清理关开关。
        manager.onServiceEvent()
    }

    override fun onInterrupt() = Unit

    suspend fun dumpUi(maxNodes: Int): String = withContext(Dispatchers.Main.immediate) {
        val root = activeRoot() ?: return@withContext "无法获取当前界面内容：请确认无障碍服务已开启并处于连接状态"
        val limit = maxNodes.coerceIn(1, MAX_DUMP_NODES)
        val builder = StringBuilder()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var count = 0
        while (queue.isNotEmpty() && count < limit) {
            val (node, depth) = queue.removeFirst()
            builder.append(formatNode(count, depth, node)).append('\n')
            count++
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it to depth + 1) }
            }
        }
        if (queue.isNotEmpty()) builder.append("... 节点过多，已截断（共显示 $count 个）")
        builder.toString().trimEnd()
    }

    suspend fun click(selector: PhoneUiSelector): String = withContext(Dispatchers.Main.immediate) {
        if (selector.isEmpty) return@withContext "缺少节点选择条件：请提供 text、textContains、contentDescription 或 viewId"
        val node = findNode(selector) ?: return@withContext "未找到匹配的节点：${selector.describe()}"
        val target = nearestClickable(node) ?: node
        if (target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return@withContext "已点击：${describeNode(target)}"
        }
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return@withContext "节点不可点击且没有可点击区域：${describeNode(target)}"
        }
        val ok = dispatchTap(bounds.centerX().toFloat(), bounds.centerY().toFloat(), TAP_DURATION_MS)
        if (ok) "已点击（手势）：${describeNode(target)}" else "点击失败：${describeNode(target)}"
    }

    suspend fun tap(x: Int, y: Int): String = withContext(Dispatchers.Main.immediate) {
        if (x < 0 || y < 0) return@withContext "坐标不能为负数"
        val ok = dispatchTap(x.toFloat(), y.toFloat(), TAP_DURATION_MS)
        if (ok) "已点击坐标 ($x, $y)" else "点击坐标 ($x, $y) 失败"
    }

    suspend fun longClick(selector: PhoneUiSelector?, x: Int?, y: Int?, durationMs: Long): String =
        withContext(Dispatchers.Main.immediate) {
            val duration = durationMs.coerceIn(100L, 5_000L)
            val targetX: Float
            val targetY: Float
            val targetDesc: String
            if (selector != null && !selector.isEmpty) {
                val node = findNode(selector) ?: return@withContext "未找到匹配的节点：${selector.describe()}"
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.width() <= 0 || bounds.height() <= 0) {
                    return@withContext "节点没有可操作区域：${describeNode(node)}"
                }
                targetX = bounds.centerX().toFloat()
                targetY = bounds.centerY().toFloat()
                targetDesc = describeNode(node)
            } else if (x != null && y != null) {
                if (x < 0 || y < 0) return@withContext "坐标不能为负数"
                targetX = x.toFloat()
                targetY = y.toFloat()
                targetDesc = "坐标 ($x, $y)"
            } else {
                return@withContext "请提供节点选择条件或 x/y 坐标"
            }
            val ok = dispatchTap(targetX, targetY, duration)
            if (ok) "已长按：$targetDesc" else "长按失败：$targetDesc"
        }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String =
        withContext(Dispatchers.Main.immediate) {
            if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return@withContext "坐标不能为负数"
            val duration = durationMs.coerceIn(50L, 5_000L)
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
                .build()
            val ok = dispatchGestureSuspending(gesture)
            if (ok) "已滑动 ($x1, $y1) → ($x2, $y2)" else "滑动失败"
        }

    suspend fun inputText(text: String, selector: PhoneUiSelector?): String =
        withContext(Dispatchers.Main.immediate) {
            val node = when {
                selector != null && !selector.isEmpty -> findNode(selector)
                else -> activeRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                    ?: findFirstEditable()
            } ?: return@withContext "未找到可编辑的输入框"
            if (!node.isEditable) return@withContext "目标节点不可编辑：${describeNode(node)}"
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) "已输入文本" else "输入文本失败：${describeNode(node)}"
        }

    suspend fun globalAction(action: String): String = withContext(Dispatchers.Main.immediate) {
        val actionId = when (action.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "powerdialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lockscreen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else null
            else -> null
        } ?: return@withContext "不支持的系统动作：$action（支持 back/home/recents/notifications/quickSettings/powerDialog/lockScreen）"
        if (performGlobalAction(actionId)) "已执行系统动作：$action" else "执行系统动作失败：$action"
    }

    private fun activeRoot(): AccessibilityNodeInfo? =
        rootInActiveWindow ?: runCatching { windows.firstOrNull { it.isActive }?.root }.getOrNull()

    private fun findNode(selector: PhoneUiSelector): AccessibilityNodeInfo? {
        if (selector.isEmpty) return null
        val wantedIndex = selector.index.coerceAtLeast(0)
        val root = activeRoot() ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var matched = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            if (matches(node, selector)) {
                if (matched == wantedIndex) return node
                matched++
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return null
    }

    private fun findFirstEditable(): AccessibilityNodeInfo? {
        val root = activeRoot() ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_SEARCH_NODES) {
            val node = queue.removeFirst()
            visited++
            if (node.isEditable && node.isEnabled) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::add)
            }
        }
        return null
    }

    private fun matches(node: AccessibilityNodeInfo, selector: PhoneUiSelector): Boolean {
        selector.text?.takeIf { it.isNotBlank() }?.let { wanted ->
            if (node.text?.toString() != wanted) return false
        }
        selector.textContains?.takeIf { it.isNotBlank() }?.let { wanted ->
            if (!node.text?.toString().orEmpty().contains(wanted, ignoreCase = true)) return false
        }
        selector.contentDescription?.takeIf { it.isNotBlank() }?.let { wanted ->
            if (node.contentDescription?.toString() != wanted) return false
        }
        selector.viewId?.takeIf { it.isNotBlank() }?.let { wanted ->
            val actual = node.viewIdResourceName ?: return false
            if (actual != wanted && actual.substringAfterLast('/') != wanted) return false
        }
        return true
    }

    private fun nearestClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.isEnabled) return current
            current = current.parent
        }
        return null
    }

    private fun describeNode(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.take(40)
        val desc = node.contentDescription?.toString()?.take(40)
        val id = node.viewIdResourceName?.substringAfterLast('/')
        return listOfNotNull(
            text?.takeIf { it.isNotBlank() }?.let { "text=$it" },
            desc?.takeIf { it.isNotBlank() }?.let { "desc=$it" },
            id?.takeIf { it.isNotBlank() }?.let { "id=$it" }
        ).joinToString(", ").ifEmpty { node.className?.toString()?.substringAfterLast('.') ?: "node" }
    }

    private fun formatNode(index: Int, depth: Int, node: AccessibilityNodeInfo): String {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val text = if (node.isPassword) "***" else node.text?.toString()?.replace("\n", "\\n")?.take(MAX_TEXT_CHARS)
        val desc = node.contentDescription?.toString()?.replace("\n", "\\n")?.take(MAX_TEXT_CHARS)
        val flags = buildList {
            if (node.isClickable) add("clickable")
            if (node.isLongClickable) add("longClickable")
            if (node.isEditable) add("editable")
            if (node.isScrollable) add("scrollable")
            if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
            if (node.isFocused) add("focused")
            if (!node.isEnabled) add("disabled")
        }.joinToString(",")
        val flagsPart = if (flags.isNotEmpty()) " [$flags]" else ""
        return "#$index d=$depth ${node.className?.toString()?.substringAfterLast('.') ?: "?"} " +
            "id=${node.viewIdResourceName ?: "-"} " +
            "text=\"${text.orEmpty()}\" desc=\"${desc.orEmpty()}\" " +
            "bounds=[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]$flagsPart"
    }

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L)))
            .build()
        return dispatchGestureSuspending(gesture)
    }

    private suspend fun dispatchGestureSuspending(gesture: GestureDescription): Boolean =
        withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                val accepted = dispatchGesture(gesture, callback, null)
                if (!accepted && cont.isActive) cont.resume(false)
            }
        } ?: false

    private fun PhoneUiSelector.describe(): String = buildList {
        text?.takeIf { it.isNotBlank() }?.let { add("text=$it") }
        textContains?.takeIf { it.isNotBlank() }?.let { add("textContains=$it") }
        contentDescription?.takeIf { it.isNotBlank() }?.let { add("contentDescription=$it") }
        viewId?.takeIf { it.isNotBlank() }?.let { add("viewId=$it") }
        if (index != 0) add("index=$index")
    }.joinToString(", ")

    private companion object {
        const val TAP_DURATION_MS = 60L
        const val GESTURE_TIMEOUT_MS = 5_000L
        const val MAX_DUMP_NODES = 500
        const val MAX_SEARCH_NODES = 3_000
        const val MAX_TEXT_CHARS = 120
    }
}
