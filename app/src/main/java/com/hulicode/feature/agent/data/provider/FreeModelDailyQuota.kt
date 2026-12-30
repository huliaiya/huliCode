package com.hulicode.feature.agent.data.provider

import android.content.Context
import com.hulicode.core.net.LocalPolicyException
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_GATE_ID
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MODEL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_PROFILE_ID
import com.hulicode.feature.agent.domain.provider.model.isFreeQuotaRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 内置「免费模型」每日次数的本地计数：每天最多 [DAILY_LIMIT] 次以服务端限流为准（服务端判定优先、可能更早限流），本地计数仅作参考与本地拦截
 * （按实际发送的生成请求计，不按 token），上海时间（Asia/Shanghai）
 * 凌晨 0 点重置。今日已用满时 [recordSend] 直接抛
 * [FreeModelDailyLimitExceededException] 拦截，请求不发出；服务端
 * 限流（HTTP 429）仍可能更早触发。清数据/换设备后本机计数归零，
 * 也不代表服务端额度恢复。
 *
 * 计数口径与文案一致：只数真正发往免费网关的生成请求——对话（含内部
 * 重试/切 Key 重发/纠正重发，每次实际发送各计 1 次）、测连通的真实
 * 生成请求、生图请求。排队中取消、发送前失败不计数；跨上海 0 点排队
 * 的请求按实际发送那天计数。自备 Key 打同一主机、明文 http、非 443
 * 端口、带 userinfo 的地址不计数（见 isFreeQuotaRequest）。
 * 计数存 SharedPreferences 并同步提交，重启/杀进程不丢增量。
 */
@Singleton
class FreeModelDailyQuota @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    // 同步提交失败（磁盘异常）时内存值兜底，进程内计数不回退。
    private var memoryDay: String? = null
    private var memoryCount: Int = 0

    private val _usedToday = MutableStateFlow(readUsedToday())

    /** 今日已发送次数（上海时间口径）的可观察流，首页次数卡订阅它实时刷新。 */
    val usedTodayFlow: StateFlow<Int> = _usedToday.asStateFlow()

    /**
     * 重新读取今日计数（跨上海 0 点后首页恢复/定时刷新时调用，流随之归零）。
     * 与 [recordSend] 同锁串行：刷新读到的旧值不能在计数之后写回流里，
     * 否则首页 stale 在刷新前/跨日前的数字，直到下一次刷新才纠正。
     */
    fun refreshUsedToday() {
        synchronized(lock) {
            _usedToday.value = readUsedToday()
        }
    }

    private fun readUsedToday(): Int {
        val today = LocalDate.now(SHANGHAI_ZONE).toString()
        val stored = if (prefs.getString(KEY_DAY, null) == today) prefs.getInt(KEY_COUNT, 0) else 0
        val memory = if (memoryDay == today) memoryCount else 0
        return maxOf(stored, memory)
    }

    /**
     * 实际发送一次生成请求前调用：走免费额度通道才计数 +1 并同步落盘，
     * 返回是否计数。今日已达 [DAILY_LIMIT] 次时抛
     * [FreeModelDailyLimitExceededException] 硬拦截，本次请求不发出、
     * 也不再计数（计数不超上限）。
     * [baseUrl]/[apiKey] 必须是本次实际取用的地址与 Key（多 Key 切条目
     * 后判定跟随新条目），不能用装配时的快照。
     */
    fun recordSend(
        baseUrl: String,
        model: String,
        apiKey: String = "",
        customHeaders: Map<String, String> = emptyMap()
    ): Boolean {
        if (!isFreeModel(baseUrl, model, apiKey, customHeaders)) return false
        synchronized(lock) {
            val today = LocalDate.now(SHANGHAI_ZONE).toString()
            val current = readUsedToday()
            if (current >= DAILY_LIMIT) {
                _usedToday.value = current
                throw FreeModelDailyLimitExceededException()
            }
            val used = current + 1
            // 同步 commit：apply 异步落盘在杀进程时会丢增量，计数随之少算。
            prefs.edit()
                .putString(KEY_DAY, today)
                .putInt(KEY_COUNT, used)
                .commit()
            memoryDay = today
            memoryCount = used
            _usedToday.value = used
        }
        return true
    }

    /** 今日已发送次数（上海时间口径），供 UI/诊断展示。 */
    fun usedToday(): Int = synchronized(lock) { readUsedToday() }

    /** 今日剩余次数（本地计数口径，用满为 0；实际以服务端限流为准），供首页次数卡展示。 */
    fun remainingToday(): Int = (DAILY_LIMIT - usedToday()).coerceAtLeast(0)

    companion object {
        /** 每日硬上限次数：用满后软件拦截、不再发送，上海 0 点重置。 */
        const val DAILY_LIMIT = 1000

        /** 兼容旧引用名；语义同 [DAILY_LIMIT] 硬上限。 */
        const val DAILY_SOFT_LIMIT = DAILY_LIMIT
        const val FREE_MODEL_ID = FREE_PROVIDER_MODEL
        const val FREE_GATEWAY_HOST = "aiapi.huliaiya.icu"
        const val FREE_GATEWAY_BASE_URL = "https://aiapi.huliaiya.icu"

        /** 内置免费供应商的固定 id（开箱预置、不用用户添加）。 */
        const val BUILTIN_PROVIDER_ID = FREE_PROVIDER_GATE_ID

        /** 内置免费供应商对应的厂商档案 id（见 ProviderCatalog）。 */
        const val VENDOR_PROFILE_ID = FREE_PROVIDER_PROFILE_ID
        private const val PREFS_NAME = "free_model_daily_quota"
        private const val KEY_DAY = "day_shanghai"
        private const val KEY_COUNT = "count"
        private val SHANGHAI_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

        /** 本次发送是否走免费额度通道（自备 Key/明文/非 443/userinfo 不算）。 */
        fun isFreeModel(
            baseUrl: String,
            model: String,
            apiKey: String = "",
            customHeaders: Map<String, String> = emptyMap()
        ): Boolean = isFreeQuotaRequest(baseUrl, model, apiKey, customHeaders)
    }
}

/** 免费模型今日次数用满（本地计数达上限，以服务端限流为准）的拦截文案。 */
const val FREE_MODEL_DAILY_LIMIT_MESSAGE: String =
    "免费模型今日次数已用完（每天最多 1000 次，以服务端限流为准），上海时间凌晨 0 点重置；" +
        "请明天再试，或改用自备供应商 API Key。"

/**
 * 免费模型今日次数用满：本地策略硬拦截，请求未发出。继承
 * [LocalPolicyException] 使重试/切 Key 分类快速失败，不反复重试烧次数。
 */
class FreeModelDailyLimitExceededException :
    LocalPolicyException(FREE_MODEL_DAILY_LIMIT_MESSAGE)

/** 免费网关限流（HTTP 429）的专属文案：说明是服务端限流而非 Key/配置问题。 */
const val FREE_MODEL_RATE_LIMIT_MESSAGE: String =
    "免费模型当前请求较多，已被服务端限流（HTTP 429）。免费模型每天最多 1000 次" +
        "以服务端限流为准（上海时间凌晨 0 点重置），服务端可能更早限流、判定优先；" +
        "请稍后再试、降低并发，或改用自备供应商 API Key。"

/** 免费网关限流错误：保留 HTTP 429 字样，上层限流分类与退避口径不变。 */
class FreeModelRateLimitedException(cause: Throwable) :
    IllegalStateException(FREE_MODEL_RATE_LIMIT_MESSAGE, cause)
