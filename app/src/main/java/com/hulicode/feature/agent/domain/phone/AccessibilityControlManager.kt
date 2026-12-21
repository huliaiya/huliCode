package com.hulicode.feature.agent.domain.phone

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import com.hulicode.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 无障碍节点选择条件；至少提供一项匹配条件。 */
data class PhoneUiSelector(
    val text: String? = null,
    val textContains: String? = null,
    val contentDescription: String? = null,
    val viewId: String? = null,
    val index: Int = 0
) {
    val isEmpty: Boolean
        get() = text.isNullOrBlank() && textContains.isNullOrBlank() &&
            contentDescription.isNullOrBlank() && viewId.isNullOrBlank()
}

/**
 * 无障碍手机控制后端：维护 [PhoneControlAccessibilityService] 连接状态，
 * 并在工具调用时把界面读取、点击、滑动、输入等操作转交给无障碍服务执行。
 */
@Singleton
class AccessibilityControlManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val _enabled = MutableStateFlow(isServiceEnabled())
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile
    private var service: PhoneControlAccessibilityService? = null

    fun attach(service: PhoneControlAccessibilityService) {
        this.service = service
        _enabled.value = true
    }

    fun detach(service: PhoneControlAccessibilityService) {
        if (this.service === service) this.service = null
        refresh()
    }

    fun refresh() {
        _enabled.value = isServiceEnabled()
    }

    private fun isServiceEnabled(): Boolean = runCatching {
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return@runCatching false
        val expected = ComponentName(context, PhoneControlAccessibilityService::class.java)
        am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
            serviceInfo.packageName == expected.packageName && serviceInfo.name == expected.className
        }
    }.getOrDefault(false)

    fun openAccessibilitySettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun requireService(): PhoneControlAccessibilityService =
        service ?: throw IllegalStateException(context.getString(R.string.tool_phone_control_not_ready))

    suspend fun dumpUi(maxNodes: Int): String = requireService().dumpUi(maxNodes)

    suspend fun click(selector: PhoneUiSelector): String = requireService().click(selector)

    suspend fun tap(x: Int, y: Int): String = requireService().tap(x, y)

    suspend fun longClick(selector: PhoneUiSelector?, x: Int?, y: Int?, durationMs: Long): String =
        requireService().longClick(selector, x, y, durationMs)

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String =
        requireService().swipe(x1, y1, x2, y2, durationMs)

    suspend fun inputText(text: String, selector: PhoneUiSelector?): String =
        requireService().inputText(text, selector)

    suspend fun globalAction(action: String): String = requireService().globalAction(action)
}
