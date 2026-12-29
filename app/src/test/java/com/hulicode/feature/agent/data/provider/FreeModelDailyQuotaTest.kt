package com.hulicode.feature.agent.data.provider

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class FreeModelDailyQuotaTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences("free_model_daily_quota", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun recordSend_countsEachActualSendAndPersistsSynchronously() {
        val quota = FreeModelDailyQuota(context)
        assertTrue(quota.recordSend("https://aiapi.huliaiya.icu", "huli-free"))
        // 内部重试/测连通/生图的每次实际发送各计 1 次。
        assertTrue(quota.recordSend("https://aiapi.huliaiya.icu/v1", "huli-free"))
        assertEquals(2, quota.usedToday())
        // 同步提交：新实例（模拟重启）读到的计数不丢增量。
        assertEquals(2, FreeModelDailyQuota(context).usedToday())
    }

    @Test
    fun recordSend_selfKeyAndNonExactEndpointNotCounted() {
        val quota = FreeModelDailyQuota(context)
        assertFalse(
            quota.recordSend("https://aiapi.huliaiya.icu", "huli-free", apiKey = "sk-own")
        )
        assertFalse(quota.recordSend("http://aiapi.huliaiya.icu", "huli-free"))
        assertFalse(quota.recordSend("https://aiapi.huliaiya.icu:8443", "huli-free"))
        assertFalse(quota.recordSend("https://user@aiapi.huliaiya.icu", "huli-free"))
        assertFalse(quota.recordSend("https://aiapi.huliaiya.icu", "other-model"))
        assertEquals(0, quota.usedToday())
    }

    @Test
    fun recordSend_hardLimitBlocksPastDailyLimit() {
        val quota = FreeModelDailyQuota(context)
        repeat(FreeModelDailyQuota.DAILY_LIMIT) {
            assertTrue(quota.recordSend("https://aiapi.huliaiya.icu", "huli-free"))
        }
        // 硬限制：第 1001 次发送前拦截抛错，计数不超上限。
        assertThrows(FreeModelDailyLimitExceededException::class.java) {
            quota.recordSend("https://aiapi.huliaiya.icu", "huli-free")
        }
        assertEquals(FreeModelDailyQuota.DAILY_LIMIT, quota.usedToday())
        assertEquals(0, quota.remainingToday())
    }

    @Test
    fun refreshUsedToday_concurrentWithRecordSend_neverRegressesFlow() {
        val quota = FreeModelDailyQuota(context)
        val threads = (1..4).map {
            Thread { repeat(50) { quota.recordSend("https://aiapi.huliaiya.icu", "huli-free") } }
        } + (1..2).map {
            Thread { repeat(100) { quota.refreshUsedToday() } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        quota.refreshUsedToday()
        // 刷新与计数同锁：流最终等于真实计数，不 stale 在刷新前的旧值。
        assertEquals(200, quota.usedToday())
        assertEquals(200, quota.usedTodayFlow.value)
    }
}
