package com.hulicode.feature.settings.data.remote

import javax.net.ssl.SNIHostName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmtpMailClientTest {

    @Test
    fun sslParameters_enableHostnameVerificationAndSni() {
        val params = smtpSslParameters("smtp.example.com")
        assertEquals("HTTPS", params.endpointIdentificationAlgorithm)
        val sni = params.serverNames.filterIsInstance<SNIHostName>()
        assertEquals(listOf("smtp.example.com"), sni.map { it.asciiName })
    }

    @Test
    fun sslParameters_ipLiteralHasNoSniButStillVerifies() {
        val params = smtpSslParameters("192.168.1.10")
        assertEquals("HTTPS", params.endpointIdentificationAlgorithm)
        assertTrue(params.serverNames.isNullOrEmpty())
    }

    @Test
    fun localOrPrivateHost_onlyLiteralLocalAddresses() {
        assertTrue(isLocalOrPrivateHost("localhost"))
        assertTrue(isLocalOrPrivateHost("127.0.0.1"))
        assertTrue(isLocalOrPrivateHost("10.0.0.5"))
        assertTrue(isLocalOrPrivateHost("172.16.3.4"))
        assertTrue(isLocalOrPrivateHost("192.168.0.9"))
        assertTrue(isLocalOrPrivateHost("::1"))
        assertFalse(isLocalOrPrivateHost("smtp.example.com"))
        assertFalse(isLocalOrPrivateHost("8.8.8.8"))
        assertFalse(isLocalOrPrivateHost("172.32.0.1"))
        assertFalse(isLocalOrPrivateHost("evil.local"))
    }
}
