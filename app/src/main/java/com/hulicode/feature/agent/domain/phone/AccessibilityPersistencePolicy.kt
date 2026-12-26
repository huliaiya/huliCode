package com.hulicode.feature.agent.domain.phone

/**
 * 无障碍服务持久化状态：
 * - [CONNECTED] 系统开关已开且服务实例已连接，可用；
 * - [ENABLED_NOT_CONNECTED] 系统开关已开但服务实例未连接（进程被杀后系统正在重绑、
 *   刚开机/刚更新完等），通常稍等系统会自动恢复，不需要用户重新授权；
 * - [DISABLED] 系统开关未开（从未开启，或被系统/用户关闭，需要用户去系统设置重新开启）。
 */
enum class AccessibilityState { CONNECTED, ENABLED_NOT_CONNECTED, DISABLED }

/** 无障碍状态快照，供设置页实时显示与恢复引导使用。 */
data class AccessibilityStatus(
    val state: AccessibilityState = AccessibilityState.DISABLED,
    /** 历史上曾经开启并连接过（用于区分「从未开启」与「掉线了」）。 */
    val wasEnabledBefore: Boolean = false,
    /** 曾经开启过、现在开关已关：判定为掉线，需要引导重新开启。 */
    val dropped: Boolean = false,
    val lastConnectedAtMs: Long = 0L
) {
    val connected: Boolean get() = state == AccessibilityState.CONNECTED
}

/**
 * 无障碍持久化的纯逻辑：状态判定、系统设置串解析、掉线提醒防重复。
 * 不触碰 Android API，可单测。注意：应用无法自行开启无障碍（系统强制用户手动授权），
 * 这里只做检测、记录与引导，不绕过系统授权。
 */
object AccessibilityPersistencePolicy {

    /** 掉线提醒冷却：同一掉线状态下最多每 6 小时提醒一次，避免反复打扰。 */
    const val DROP_PROMPT_COOLDOWN_MS: Long = 6L * 60 * 60 * 1000

    fun resolveState(enabledInSettings: Boolean, serviceConnected: Boolean): AccessibilityState = when {
        serviceConnected -> AccessibilityState.CONNECTED
        enabledInSettings -> AccessibilityState.ENABLED_NOT_CONNECTED
        else -> AccessibilityState.DISABLED
    }

    fun isDropped(wasEnabledBefore: Boolean, state: AccessibilityState): Boolean =
        wasEnabledBefore && state == AccessibilityState.DISABLED

    /** 是否应弹出/发出掉线恢复提醒：掉线且距上次提醒超过冷却期。 */
    fun shouldPromptRecovery(
        dropped: Boolean,
        lastPromptAtMs: Long,
        nowMs: Long,
        cooldownMs: Long = DROP_PROMPT_COOLDOWN_MS
    ): Boolean {
        if (!dropped) return false
        if (lastPromptAtMs <= 0L) return true
        return nowMs - lastPromptAtMs >= cooldownMs
    }

    /**
     * 解析 Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES（冒号分隔的组件名列表），
     * 判断指定服务是否在已开启列表中。组件名有两种写法：
     * `包名/完整类名` 与 `包名/.相对类名`，两种都要认。
     */
    fun isEnabledInSettingsString(settingValue: String?, packageName: String, className: String): Boolean {
        if (settingValue.isNullOrBlank()) return false
        val relativeClass = if (className.startsWith("$packageName.")) {
            "." + className.removePrefix("$packageName.")
        } else {
            className
        }
        return settingValue.split(':').any { entry ->
            val trimmed = entry.trim()
            trimmed == "$packageName/$className" || trimmed == "$packageName/$relativeClass"
        }
    }
}
