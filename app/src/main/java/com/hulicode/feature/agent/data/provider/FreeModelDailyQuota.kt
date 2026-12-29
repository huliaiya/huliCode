package com.hulicode.feature.agent.data.provider

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 内置「免费模型」每日调用次数硬限制：每人每天最多 1000 次（按次数，不按 token），
 * 软件内本地计数拦截，上海时间（Asia/Shanghai）凌晨 0 点重置。
 *
 * 只对免费网关的唯一免费模型生效（baseUrl 主机 aiapi.huliaiya.icu + 模型 huli-free），
 * 用户自备供应商/Key 不受影响。计数存 SharedPreferences，重启不丢；
 * 每次逻辑调用（complete / completeStream 入口）计 1 次，内部网络重试不重复计数。
 * 达到上限直接抛错拦截，不发请求；次日上海时间 0 点后自动恢复。
 */
@Singleton
class FreeModelDailyQuota @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _usedToday = MutableStateFlow(readUsedToday())

    /** 今日已用次数（上海时间口径）的可观察流，首页次数卡订阅它实时刷新。 */
    val usedTodayFlow: StateFlow<Int> = _usedToday.asStateFlow()

    /** 重新读取今日计数（跨上海 0 点后首页恢复时调用，流随之归零）。 */
    fun refreshUsedToday() {
        _usedToday.value = readUsedToday()
    }

    private fun readUsedToday(): Int {
        val today = LocalDate.now(SHANGHAI_ZONE).toString()
        return if (prefs.getString(KEY_DAY, null) == today) prefs.getInt(KEY_COUNT, 0) else 0
    }

    /** 非免费模型直接放行；免费模型计数 +1，超限抛 [FreeModelQuotaExceededException]。 */
    fun consumeOrThrow(baseUrl: String, model: String) {
        if (!isFreeModel(baseUrl, model)) return
        synchronized(lock) {
            val today = LocalDate.now(SHANGHAI_ZONE).toString()
            val storedDay = prefs.getString(KEY_DAY, null)
            val used = if (storedDay == today) prefs.getInt(KEY_COUNT, 0) else 0
            if (used >= DAILY_LIMIT) {
                throw FreeModelQuotaExceededException(
                    "免费模型今日调用次数已达上限（每天最多 $DAILY_LIMIT 次，按次数计算），" +
                        "上海时间凌晨 0 点重置。重置前请改用自备供应商 API Key。"
                )
            }
            prefs.edit()
                .putString(KEY_DAY, today)
                .putInt(KEY_COUNT, used + 1)
                .apply()
            _usedToday.value = used + 1
        }
    }

    /** 今日已用次数（上海时间口径），供 UI/诊断展示。 */
    fun usedToday(): Int = synchronized(lock) { readUsedToday() }

    /** 今日剩余次数（上海时间口径），供首页次数卡展示。 */
    fun remainingToday(): Int = (DAILY_LIMIT - usedToday()).coerceAtLeast(0)

    companion object {
        const val DAILY_LIMIT = 1000
        const val FREE_MODEL_ID = "huli-free"
        const val FREE_GATEWAY_HOST = "aiapi.huliaiya.icu"
        const val FREE_GATEWAY_BASE_URL = "https://aiapi.huliaiya.icu"
        /** 内置免费供应商的固定 id（开箱预置、不用用户添加）。 */
        const val BUILTIN_PROVIDER_ID = "builtin-free-model"
        /** 内置免费供应商对应的厂商档案 id（见 ProviderCatalog）。 */
        const val VENDOR_PROFILE_ID = "hulicode"
        private const val PREFS_NAME = "free_model_daily_quota"
        private const val KEY_DAY = "day_shanghai"
        private const val KEY_COUNT = "count"
        private val SHANGHAI_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

        fun isFreeModel(baseUrl: String, model: String): Boolean =
            model.trim() == FREE_MODEL_ID &&
                runCatching { java.net.URI(baseUrl.trim()).host }
                    .getOrNull().equals(FREE_GATEWAY_HOST, ignoreCase = true)
    }
}

/** 免费模型每日次数超限：终局错误，不应重试（重试只会再次被本地拦截）。 */
class FreeModelQuotaExceededException(message: String) : IllegalStateException(message)

 /** 免费网关限流（HTTP 429）的专属文案：说明是免费通道限流而非 Key/配置问题。 */
const val FREE_MODEL_RATE_LIMIT_MESSAGE: String =
    "免费模型当前请求较多，已被限流（HTTP 429）。免费额度为每天最多 1000 次、" +
        "上海时间凌晨 0 点重置；请稍后再试、降低并发，或改用自备供应商 API Key。"

/** 免费网关限流错误：保留 HTTP 429 字样，上层限流分类与退避口径不变。 */
class FreeModelRateLimitedException(cause: Throwable) :
    IllegalStateException(FREE_MODEL_RATE_LIMIT_MESSAGE, cause)
