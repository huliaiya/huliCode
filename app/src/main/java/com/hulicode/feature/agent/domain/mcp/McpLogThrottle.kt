package com.hulicode.feature.agent.domain.mcp

import java.util.concurrent.atomic.AtomicLong

/**
 * MCP server 驱动的日志限流：stderr / 非 JSON stdout / 无匹配响应等都由
 * 不可信 server 控制速率，逐行落盘会被洪泛刷爆日志文件并拖慢 IO。
 * 每窗口最多放行 [maxPerWindow] 条，被抑制的条数在下一条放行时汇总带出。
 */
internal class McpLogThrottle(
    private val maxPerWindow: Int = 20,
    private val windowMs: Long = 10_000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val windowStart = AtomicLong(0)
    private val emitted = AtomicLong(0)
    private val suppressed = AtomicLong(0)

    /**
     * 是否放行本条。放行时若此前有被抑制的条数，返回其数量（调用方拼进日志），
     * 否则返回 0；不放行返回 -1。
     */
    fun tryAcquire(): Long {
        val now = clock()
        synchronized(this) {
            if (now - windowStart.get() >= windowMs) {
                windowStart.set(now)
                emitted.set(0)
            }
            if (emitted.get() >= maxPerWindow) {
                suppressed.incrementAndGet()
                return -1
            }
            emitted.incrementAndGet()
            return suppressed.getAndSet(0)
        }
    }
}
