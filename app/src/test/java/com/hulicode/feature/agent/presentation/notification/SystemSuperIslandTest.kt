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
    fun islandSequenceUsesLastIssuedWithinProcess() {
        // 同秒内连续发包/时钟回拨时以本进程已发最大值为准，序号严格递增不重复。
        assertEquals(102L, nextIslandSequence(persisted = 100, nowEpochSeconds = 100, lastIssued = 101))
        assertEquals(1002L, nextIslandSequence(persisted = 0, nowEpochSeconds = 10, lastIssued = 1001))
    }

    @Test
    fun notificationChannelBlockedAndSilent() {
        // 渠道被单独关掉（IMPORTANCE_NONE=0）视为拦截，应用级开关查不到。
        assertTrue(notificationChannelBlocked(0))
        assertFalse(notificationChannelBlocked(2))
        assertFalse(notificationChannelBlocked(4))
        assertFalse(notificationChannelBlocked(null))
        // 降到 LOW/MIN 为无声：发出占位但不算提醒过；DEFAULT 及以上有声。
        assertTrue(approvalChannelSilent(1))
        assertTrue(approvalChannelSilent(2))
        assertFalse(approvalChannelSilent(0))
        assertFalse(approvalChannelSilent(3))
        assertFalse(approvalChannelSilent(4))
        assertFalse(approvalChannelSilent(null))
        // 权限/渠道复查要明显快于长周期续期，恢复后及时补发。
        assertTrue(NOTIFICATION_PERMISSION_RECHECK_MS < NOTIFICATION_REFRESH_INTERVAL_MS)
    }

    @Test
    fun vivoEndingCancelSurvivesRunningSessions() {
        // 前台关超级岛时任务还在跑：延迟撤销只看代次与岛是否重显，不看列表。
        assertTrue(shouldCancelEndingNotification(3, 3, islandShowing = false))
        // 期间重新上岛（代次递增/岛已显示）不得误撤新通知。
        assertFalse(shouldCancelEndingNotification(3, 4, islandShowing = false))
        assertFalse(shouldCancelEndingNotification(3, 3, islandShowing = true))
    }

    @Test
    fun islandExtrasRedactedOnLockscreen() {
        // 锁屏 extras 换脱敏文案，会话名/状态细节不外露；解锁恢复原文。
        assertEquals(
            "HuliCode 有新动态" to "HuliCode 有新动态",
            islandExtrasText(true, "写入文件 · Secret.kt", "私密会话", "HuliCode 有新动态")
        )
        assertEquals(
            "写入文件 · Secret.kt" to "私密会话",
            islandExtrasText(false, "写入文件 · Secret.kt", "私密会话", "HuliCode 有新动态")
        )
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

    @Test
    fun vivoUpdateThrottledToTenSeconds() {
        // vivo 超限更新被系统丢弃：间隔内必须等待合并，满间隔立即发。
        assertEquals(0L, vivoUpdateDelayMs(0L, 100_000L))
        assertEquals(10_000L, vivoUpdateDelayMs(100_000L, 100_000L))
        assertEquals(1L, vivoUpdateDelayMs(100_000L, 109_999L))
        assertEquals(0L, vivoUpdateDelayMs(100_000L, 110_000L))
        assertEquals(0L, vivoUpdateDelayMs(100_000L, 200_000L))
    }

    @Test
    fun vivoChangeRecordIsIntAndRecreateBeforeEightHours() {
        assertEquals(7, vivoChangeRecord(7L))
        assertEquals(Int.MAX_VALUE, vivoChangeRecord(Long.MAX_VALUE))
        assertEquals(1, vivoChangeRecord(0L))
        assertFalse(vivoShouldRecreate(0L, Long.MAX_VALUE))
        assertFalse(vivoShouldRecreate(1_000L, 1_000L + VIVO_RECREATE_AFTER_MS - 1))
        assertTrue(vivoShouldRecreate(1_000L, 1_000L + VIVO_RECREATE_AFTER_MS))
    }

    @Test
    fun islandTextTruncatesByDisplayWidth() {
        assertEquals("写入文件", truncateIslandText("写入文件 · Main.kt", 8))
        assertEquals("abc", truncateIslandText("abcdef", 3))
        assertEquals("", truncateIslandText("abc", 0))
        assertEquals("短", truncateIslandText("短", 40))
    }

    @Test
    fun approvalSessionWinsIslandPriority() {
        assertTrue(islandKindPriority(FloatingStatusKind.APPROVAL) < islandKindPriority(FloatingStatusKind.THINKING))
        assertTrue(islandKindPriority(FloatingStatusKind.ERROR) < islandKindPriority(FloatingStatusKind.TOOL))
    }

    @Test
    fun truncation_neverSplitsEmoji() {
        val family = "👨‍👩‍👧‍👦"
        assertEquals(family, truncateGraphemes(family + "abc", 1))
        assertEquals("a😀", truncateGraphemes("a😀b", 2))
        // 岛文案按单位截断时 emoji 整簇保留或整簇丢弃，不留半截代理对
        val truncated = truncateIslandText("ab😀cd", 3)
        assertEquals("ab", truncated)
        assertEquals("ab😀", truncateIslandText("ab😀cd", 4))
        assertEquals("😀".repeat(12), shortCriticalText("😀".repeat(20)))
    }

    @Test
    fun xiaomiCancelParamEndsIsland() {
        val param = xiaomiFocusCancelParam(9)
        assertTrue(param.contains("\"cancel\":true"))
        assertTrue(param.contains("\"sequence\":9"))
        val highlighted = xiaomiFocusParam("等待审批", "会话", 3, highlight = true, colorHex = "#FACC15")
        assertTrue(highlighted.contains("\"showHighlightColor\":true"))
        assertTrue(highlighted.contains("\"colorTitle\":\"#FACC15\""))
        assertTrue(highlighted.toByteArray(Charsets.UTF_8).size <= 3072)
    }
}
