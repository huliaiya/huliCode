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
    fun systemIslandLikelyRules() {
        // 小米 + 通知开：系统岛接管（哪怕 Android 版本不高）。
        assertTrue(systemSuperIslandLikely(34, "Xiaomi", "Redmi", true, false))
        // 没通知权限：回退应用内岛。
        assertFalse(systemSuperIslandLikely(36, "Xiaomi", "Redmi", false, true))
        // 非小米 Android 16 且允许 promoted：Live Updates 接管。
        assertTrue(systemSuperIslandLikely(36, "Google", "google", true, true))
        // 非小米旧系统或不允许 promoted：回退应用内岛。
        assertFalse(systemSuperIslandLikely(35, "Google", "google", true, true))
        assertFalse(systemSuperIslandLikely(36, "Google", "google", true, false))
    }

    @Test
    fun liveNotificationVisibilityRules() {
        // 超级岛开：前后台都发。
        assertTrue(shouldShowLiveNotification(true, true, false, true))
        assertTrue(shouldShowLiveNotification(true, true, false, false))
        // 只开实时通知：仅后台。
        assertFalse(shouldShowLiveNotification(true, false, true, true))
        assertTrue(shouldShowLiveNotification(true, false, true, false))
        // 都关或没任务：不发。
        assertFalse(shouldShowLiveNotification(true, false, false, false))
        assertFalse(shouldShowLiveNotification(false, true, true, false))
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
