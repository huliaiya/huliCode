package com.hulicode.feature.credentials.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** serverKey 必须全长哈希：32 位截断碰撞会把自动注入开关串到另一台服务器。 */
class CredentialInjectSettingsRepositoryTest {

    @Test
    fun serverKey_fullSha256LengthAndNormalized() {
        val key = CredentialInjectSettingsRepository.serverKeyFor("Example.COM.", 22)
        assertEquals(64, key.length)
        assertEquals(key, CredentialInjectSettingsRepository.serverKeyFor("example.com", 22))
        assertNotEquals(key, CredentialInjectSettingsRepository.serverKeyFor("example.com", 2222))
        assertNotEquals(key, CredentialInjectSettingsRepository.serverKeyFor("other.example.com", 22))
    }
}
