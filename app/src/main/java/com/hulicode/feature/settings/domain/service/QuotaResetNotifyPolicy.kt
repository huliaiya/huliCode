package com.hulicode.feature.settings.domain.service

import java.time.Instant
import java.time.OffsetDateTime

/**
 * 额度重置通知的纯决策逻辑（无 Android 依赖，可单测）。
 *
 * 网关 `/auth/me` 的 `quota.reset_at` 是北京时间次日午夜（ISO-8601），
 * 次数与 token 额度在同一时刻一起重置，一条通知覆盖两者。
 * 规则：
 * - 开关默认关；关时不排程、不补发（调用方负责取消已有排程）。
 * - 同一个 reset_at 只发一次：以 reset_at 的 epoch 毫秒为去重键，
 *   已发过的同一时刻不再发（刷新/重排/Worker 重跑都查这把键）。
 * - 补发：reset_at 已过但未发、且距今不超过 [CATCH_UP_WINDOW_MS] 时补发一次
 *   （关机/休眠/通知权限未授予错过午夜，次日上午打开账号页或刷新额度时补上）；
 *   超过窗口视为太旧，不补发，直接排下一次。
 * - 排下一次：优先用服务端新给的 reset_at；Worker 在午夜触发后暂时按
 *   +24 小时排次日（北京时间无夏令时，午夜恒定间隔 24 小时），
 *   下次登录/刷新额度时以服务端 reset_at 为准重排覆盖。
 */
object QuotaResetNotifyPolicy {

    /** 补发窗口：错过重置时刻后 12 小时内仍补发，超过不补。 */
    const val CATCH_UP_WINDOW_MS: Long = 12L * 60 * 60 * 1000

    /** 每日重置间隔（北京时间无夏令时）。 */
    const val DAY_MS: Long = 24L * 60 * 60 * 1000

    enum class Action {
        /** 开关关：不排程、不补发。 */
        DISABLED,

        /** reset_at 缺失/不可解析：保持现状，不动已有排程。 */
        INVALID,

        /** reset_at 在未来：排程到该时刻。 */
        SCHEDULE,

        /** reset_at 已到/刚过且未发过：在补发窗口内，立即发并排下一次。 */
        NOTIFY_NOW,

        /** 已发过同一 reset_at，或已过且超过补发窗口：不发，只排下一次。 */
        SKIP_TO_NEXT
    }

    /**
     * @param notifyResetAtMs [Action.NOTIFY_NOW] 时要发的那个 reset_at（去重键）。
     * @param scheduleAtMs 需要排程的下一次时刻；[Action.SCHEDULE] 时即 reset_at 本身。
     */
    data class Plan(
        val action: Action,
        val notifyResetAtMs: Long? = null,
        val scheduleAtMs: Long? = null
    )

    /**
     * 解析服务端 reset_at：ISO-8601 instant（`2026-12-27T16:00:00.000Z`）、
     * 带偏移（`2026-12-28T00:00:00+08:00`），或纯数字 epoch（秒或毫秒）。
     * 解析不了返回 null。
     */
    fun parseResetAtMs(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        text.toLongOrNull()?.let { value ->
            if (value <= 0) return null
            // 10 位量级按秒、13 位量级按毫秒；阈值取 2001-09-09 的毫秒数。
            return if (value < 1_000_000_000_000L) value * 1000 else value
        }
        runCatching { return Instant.parse(text).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(text).toInstant().toEpochMilli() }
        return null
    }

    /**
     * 给定开关、当前时间、目标 reset_at 与上次已发的 reset_at，决定动作。
     * [lastNotifiedResetAtMs] 为 0 表示从未发过。
     */
    fun plan(
        enabled: Boolean,
        nowMs: Long,
        resetAtMs: Long?,
        lastNotifiedResetAtMs: Long
    ): Plan {
        if (!enabled) return Plan(Action.DISABLED)
        if (resetAtMs == null || resetAtMs <= 0) return Plan(Action.INVALID)
        if (resetAtMs > nowMs) {
            return Plan(Action.SCHEDULE, scheduleAtMs = resetAtMs)
        }
        val next = nextAfter(resetAtMs, nowMs)
        return when {
            lastNotifiedResetAtMs == resetAtMs ->
                Plan(Action.SKIP_TO_NEXT, scheduleAtMs = next)
            nowMs - resetAtMs <= CATCH_UP_WINDOW_MS ->
                Plan(Action.NOTIFY_NOW, notifyResetAtMs = resetAtMs, scheduleAtMs = next)
            else ->
                Plan(Action.SKIP_TO_NEXT, scheduleAtMs = next)
        }
    }

    /** 从 [resetAtMs] 起按整日推进，得到第一个严格晚于 [nowMs] 的重置时刻。 */
    fun nextAfter(resetAtMs: Long, nowMs: Long): Long {
        if (resetAtMs > nowMs) return resetAtMs
        val days = (nowMs - resetAtMs) / DAY_MS + 1
        return resetAtMs + days * DAY_MS
    }
}
