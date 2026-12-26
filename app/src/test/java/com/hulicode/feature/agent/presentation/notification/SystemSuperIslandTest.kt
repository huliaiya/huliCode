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
        assertEquals(SuperIslandBrand.HUAWEI, superIslandBrand("HUAWEI", "HUAWEI"))
        assertEquals(SuperIslandBrand.HONOR, superIslandBrand("HONOR", "HONOR"))
        assertEquals(SuperIslandBrand.SAMSUNG, superIslandBrand("samsung", "samsung"))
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
    fun vivoAndHuaweiExtrasKeys() {
        assertEquals("notification.superx.operation", VivoSuperxKeys.OPERATION)
        assertEquals("notification.superx.baseInfos", VivoSuperxKeys.BASE_INFOS)
        assertEquals("notification.live.operation", HuaweiLiveKeys.OPERATION)
        assertEquals("notification.live.capsule", HuaweiLiveKeys.CAPSULE)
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
