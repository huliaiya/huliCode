package com.hulicode.feature.agent.presentation.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemSuperIslandTest {

    @Test
    fun xiaomiBrandsDetected() {
        assertTrue(isXiaomiDevice("Xiaomi", "Xiaomi"))
        assertTrue(isXiaomiDevice("Xiaomi", "Redmi"))
        assertTrue(isXiaomiDevice(null, "POCO"))
        assertFalse(isXiaomiDevice("Google", "google"))
        assertFalse(isXiaomiDevice(null, null))
    }

    @Test
    fun brandChannelsDetected() {
        assertEquals(SuperIslandBrand.XIAOMI, superIslandBrand("Xiaomi", "Redmi"))
        assertEquals(SuperIslandBrand.XIAOMI, superIslandBrand(null, "POCO"))
        assertEquals(SuperIslandBrand.OPPO, superIslandBrand("OPPO", "OPPO"))
        assertEquals(SuperIslandBrand.OPPO, superIslandBrand("OnePlus", "OnePlus"))
        assertEquals(SuperIslandBrand.OPPO, superIslandBrand("realme", "realme"))
        assertEquals(SuperIslandBrand.VIVO, superIslandBrand("vivo", "vivo"))
        assertEquals(SuperIslandBrand.VIVO, superIslandBrand("vivo", "iQOO"))
        // 只适配小米/vivo/OPPO一加，其余品牌一律 OTHER 降级普通通知。
        assertEquals(SuperIslandBrand.OTHER, superIslandBrand("HUAWEI", "HUAWEI"))
        assertEquals(SuperIslandBrand.OTHER, superIslandBrand("HONOR", "HONOR"))
        assertEquals(SuperIslandBrand.OTHER, superIslandBrand("samsung", "samsung"))
        assertEquals(SuperIslandBrand.OTHER, superIslandBrand("Google", "google"))
        assertEquals(SuperIslandBrand.OTHER, superIslandBrand(null, null))
    }

    @Test
    fun islandOperationLifecycle() {
        assertEquals(0, superIslandOperation(isFirstShow = true, isEnding = false))
        assertEquals(1, superIslandOperation(isFirstShow = false, isEnding = false))
        assertEquals(2, superIslandOperation(isFirstShow = false, isEnding = true))
        assertEquals(2, superIslandOperation(isFirstShow = true, isEnding = true))
    }

    @Test
    fun vivoExtrasKeys() {
        assertEquals("notification.superx.operation", VivoSuperxKeys.OPERATION)
        assertEquals("notification.superx.baseInfos", VivoSuperxKeys.BASE_INFOS)
    }

    @Test
    fun liveNotificationVisibilityRules() {
        // 超级岛开且品牌有岛：前后台都发。
        assertTrue(shouldShowLiveNotification(true, true, false, true, SuperIslandBrand.XIAOMI))
        assertTrue(shouldShowLiveNotification(true, true, false, false, SuperIslandBrand.VIVO))
        // 超级岛开但品牌无岛（OTHER）：前台不挂 ongoing，后台发普通通知。
        assertFalse(shouldShowLiveNotification(true, true, false, true, SuperIslandBrand.OTHER))
        assertTrue(shouldShowLiveNotification(true, true, false, false, SuperIslandBrand.OTHER))
        // 只开实时通知：仅后台（有岛品牌也一样）。
        assertFalse(shouldShowLiveNotification(true, false, true, true, SuperIslandBrand.XIAOMI))
        assertTrue(shouldShowLiveNotification(true, false, true, false, SuperIslandBrand.XIAOMI))
        // 都关或没任务：不发。
        assertFalse(shouldShowLiveNotification(true, false, false, false, SuperIslandBrand.XIAOMI))
        assertFalse(shouldShowLiveNotification(false, true, true, false, SuperIslandBrand.XIAOMI))
    }

    @Test
    fun islandExtrasFollowSuperIslandSwitch() {
        // 关超级岛连品牌 extras 一起关；OTHER 永不附加。
        assertTrue(shouldAttachIslandExtras(true, SuperIslandBrand.XIAOMI))
        assertTrue(shouldAttachIslandExtras(true, SuperIslandBrand.OPPO))
        assertFalse(shouldAttachIslandExtras(false, SuperIslandBrand.XIAOMI))
        assertFalse(shouldAttachIslandExtras(false, SuperIslandBrand.VIVO))
        assertFalse(shouldAttachIslandExtras(true, SuperIslandBrand.OTHER))
    }

    @Test
    fun islandSequenceNeverGoesBackwards() {
        // 进程重启后持久化值/时间戳任一更大都取大者加一，不回退。
        assertEquals(101L, nextIslandSequence(persisted = 100, nowEpochSeconds = 50))
        assertEquals(1001L, nextIslandSequence(persisted = 100, nowEpochSeconds = 1000))
        assertEquals(1L, nextIslandSequence(persisted = 0, nowEpochSeconds = 0))
        assertTrue(nextIslandSequence(100, 1000) > nextIslandSequence(100, 999))
    }

    @Test
    fun refreshIntervalBeatsIslandTimeout() {
        // 周期刷新必须在小米岛 timeout 与通知过期之前续期，长任务岛不消失。
        assertTrue(NOTIFICATION_REFRESH_INTERVAL_MS < XIAOMI_FOCUS_TIMEOUT_MINUTES * 60_000L)
        assertTrue(NOTIFICATION_REFRESH_INTERVAL_MS < NOTIFICATION_TIMEOUT_AFTER_MS)
    }

    @Test
    fun approvalAlertsOnlyForNewRequests() {
        assertTrue(approvalShouldAlert(emptySet(), setOf("a")))
        // 同一批重复渲染不重复响。
        assertFalse(approvalShouldAlert(setOf("a"), setOf("a")))
        // 新审批加入必须重新提醒，不能被 onlyAlertOnce 吞掉。
        assertTrue(approvalShouldAlert(setOf("a"), setOf("a", "b")))
        assertFalse(approvalShouldAlert(setOf("a", "b"), setOf("b")))
    }

    @Test
    fun xiaomiFocusParamCarriesStatusAndEscapes() {
        val param = xiaomiFocusParam("写入文件 · Main.kt", "会话\"一\"", 7)
        assertTrue(param.contains("\"param_v2\""))
        assertTrue(param.contains("\"business\":\"ai_agent\""))
        assertTrue(param.contains("\"updatable\":true"))
        assertTrue(param.contains("\"sequence\":7"))
        assertTrue(param.contains("写入文件 · Main.kt"))
        assertTrue(param.contains("会话\\\"一\\\""))
        assertTrue(param.contains(XIAOMI_FOCUS_PIC_KEY))
        assertEquals("miui.focus.param", XIAOMI_FOCUS_PARAM_KEY)
    }
}
