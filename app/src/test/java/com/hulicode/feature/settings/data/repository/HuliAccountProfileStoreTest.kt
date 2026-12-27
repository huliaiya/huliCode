package com.hulicode.feature.settings.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HuliAccountProfileStoreTest {

    @Test
    fun avatarFileName_isStablePerAccountAndDoesNotLeakEmail() {
        val a = HuliAccountProfileStore.avatarFileName("acc-1", "a@example.com")
        assertEquals(a, HuliAccountProfileStore.avatarFileName("acc-1", "other@example.com"))
        assertNotEquals(a, HuliAccountProfileStore.avatarFileName("acc-2", "a@example.com"))
        assertTrue(a.startsWith("avatar-") && a.endsWith(".img"))
        assertTrue(!a.contains("example"))
    }

    @Test
    fun profileLabel_prefersDisplayNameThenEmail() {
        assertEquals("huli", HuliAccountProfile(displayName = "huli", email = "a@example.com").label)
        assertEquals("a@example.com", HuliAccountProfile(email = "a@example.com").label)
        assertTrue(HuliAccountProfile(provider = "github").isGitHub)
    }
}
