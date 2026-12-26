package com.hulicode.feature.credentials.domain

import com.hulicode.feature.credentials.data.repository.GenericCredentialCodec
import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GenericCredentialTest {

    @Test
    fun maskedSecret_onlyLastFour() {
        assertEquals("••••cret", GenericCredential("1", "n", secret = "topsecret").maskedSecret)
        assertEquals("••••", GenericCredential("1", "n", secret = "abc").maskedSecret)
        assertEquals("", GenericCredential("1", "n", secret = "").maskedSecret)
    }

    @Test
    fun envVarName_sanitized() {
        assertEquals("HULICODE_CRED_MY_SERVER_1", GenericCredential.envVarNameFor("my server-1", "x"))
        assertEquals("HULICODE_CRED_ABC123", GenericCredential.envVarNameFor("服务器", "abc123"))
    }

    @Test
    fun validate_nameAndSecretRequired() {
        assertEquals("name_required", GenericCredential.validate("", "s"))
        assertEquals("secret_required", GenericCredential.validate("n", ""))
        assertNull(GenericCredential.validate("n", "s"))
    }

    @Test
    fun codec_roundTrip() {
        val original = listOf(
            GenericCredential(
                id = "id1", name = "宝塔", server = "https://1.2.3.4:8888",
                username = "admin", secret = "p@ss'word", note = "备注",
                type = GenericCredentialType.API_KEY, createdAt = 42L
            )
        )
        assertEquals(original, GenericCredentialCodec.decode(GenericCredentialCodec.encode(original)))
        assertEquals(emptyList<GenericCredential>(), GenericCredentialCodec.decode(""))
    }

    @Test
    fun type_fromNameFallback() {
        assertEquals(GenericCredentialType.API_KEY, GenericCredentialType.fromName("api_key"))
        assertEquals(GenericCredentialType.PASSWORD, GenericCredentialType.fromName("unknown"))
    }
}
