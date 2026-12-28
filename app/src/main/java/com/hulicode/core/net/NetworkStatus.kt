package com.hulicode.core.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程级网络可用性镜像。
 *
 * [NetworkConnectivityObserver] 在系统网络回调中更新它；不持有 Context 的纯 domain 层
 * （如重试策略）可直接读取，无需注入。默认视为可用，注册回调前不会误判为离线。
 */
object NetworkStatus {
    @Volatile
    var isOnline: Boolean = true
        private set

    private val _onlineFlow = MutableStateFlow(true)

    /**
     * [isOnline] 的事件化镜像：离线等待方挂起收集（如 `first { it }`）零轮询等恢复。
     * 唯一写入点是 [update]，与 [isOnline] 在同一处同步更新，两者始终一致；
     * StateFlow 会向新收集者重放当前值，等待开始前刚恢复也不会错过唤醒。
     */
    val onlineFlow: StateFlow<Boolean> = _onlineFlow.asStateFlow()

    fun update(online: Boolean) {
        // 先写 volatile 再发 flow：被 flow 唤醒的等待方回读 isOnline 时已是新值。
        isOnline = online
        _onlineFlow.value = online
    }

    /**
     * App 是否在后台（MainActivity onStart/onStop 更新）。退后台时链路最容易
     * 被系统收回/切换，流式断流的形态也更杂（泛化 IOException 无重置文案）；
     * 重试判定据此放宽已吐字断流的传输层识别、延长等网络恢复的窗口，
     * 前台则收紧，避免把非传输层故障当断流整请求重发重复计费。
     *
     * 冷启动初值按后台论：进程可能被 IM 桥接/保活服务在后台拉起，MainActivity
     * 从未 onStart，此前默认前台会把后台断流按前台收紧口径误判、整轮中断。
     * 用户点开 App 后 onStart 立即纠正为前台，误放宽窗口仅启动瞬间。
     */
    @Volatile
    var isInBackground: Boolean = true
        private set

    /** 是否收到过前台/后台信号；未收到（冷启动后台拉起）按后台论。 */
    @Volatile
    private var backgroundSignalReceived: Boolean = false

    @Volatile
    private var lastBackgroundedAtMs: Long = 0L

    fun updateBackground(inBackground: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (inBackground && backgroundSignalReceived && !isInBackground) {
            lastBackgroundedAtMs = nowMs
        }
        backgroundSignalReceived = true
        isInBackground = inBackground
    }

    /** 当前在后台（含冷启动未收到前台信号），或刚从后台回来（[windowMs] 内退过后台）。 */
    fun wasRecentlyBackgrounded(
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = RECENT_BACKGROUND_WINDOW_MS
    ): Boolean {
        if (!backgroundSignalReceived || isInBackground) return true
        val at = lastBackgroundedAtMs
        return at > 0L && nowMs - at in 0..windowMs
    }

    /** 测试用：清掉后台状态与历史（按已收到前台信号论），避免用例间互相污染。 */
    fun clearBackgroundHistory() {
        backgroundSignalReceived = true
        isInBackground = false
        lastBackgroundedAtMs = 0L
    }

    /** 测试用：恢复冷启动未收到前后台信号的状态。 */
    fun resetToColdStartForTest() {
        backgroundSignalReceived = false
        isInBackground = true
        lastBackgroundedAtMs = 0L
    }

    /** 退后台影响窗口：回前台后链路重建/NAT 失效的断流多发生在数分钟内。 */
    const val RECENT_BACKGROUND_WINDOW_MS = 10 * 60 * 1000L
}
