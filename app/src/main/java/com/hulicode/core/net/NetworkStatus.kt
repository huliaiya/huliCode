package com.hulicode.core.net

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

    fun update(online: Boolean) {
        isOnline = online
    }

    /**
     * App 是否在后台（MainActivity onStart/onStop 更新）。退后台时链路最容易
     * 被系统收回/切换，流式断流的形态也更杂（泛化 IOException 无重置文案）；
     * 重试判定据此放宽已吐字断流的传输层识别、延长等网络恢复的窗口，
     * 前台则收紧，避免把非传输层故障当断流整请求重发重复计费。
     */
    @Volatile
    var isInBackground: Boolean = false
        private set

    @Volatile
    private var lastBackgroundedAtMs: Long = 0L

    fun updateBackground(inBackground: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (inBackground && !isInBackground) lastBackgroundedAtMs = nowMs
        isInBackground = inBackground
    }

    /** 当前在后台，或刚从后台回来（[windowMs] 内退过后台）：断流大概率与退后台有关。 */
    fun wasRecentlyBackgrounded(
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = RECENT_BACKGROUND_WINDOW_MS
    ): Boolean {
        if (isInBackground) return true
        val at = lastBackgroundedAtMs
        return at > 0L && nowMs - at in 0..windowMs
    }

    /** 测试用：清掉后台状态与历史，避免用例间互相污染。 */
    fun clearBackgroundHistory() {
        isInBackground = false
        lastBackgroundedAtMs = 0L
    }

    /** 退后台影响窗口：回前台后链路重建/NAT 失效的断流多发生在数分钟内。 */
    const val RECENT_BACKGROUND_WINDOW_MS = 10 * 60 * 1000L
}
