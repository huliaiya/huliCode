package com.hulicode.feature.workspace.domain.remote

import com.hulicode.feature.workspace.domain.remote.ftp.isPrivateOrLoopbackHost
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePathSafetyTest {

    @Test
    fun safeChildNames() {
        assertTrue(isSafeRemoteChildName("file.txt"))
        assertTrue(isSafeRemoteChildName("中文 目录"))
        assertTrue(isSafeRemoteChildName(".hidden"))
    }

    @Test
    fun traversalChildNamesRejected() {
        assertFalse(isSafeRemoteChildName("../etc"))
        assertFalse(isSafeRemoteChildName(".."))
        assertFalse(isSafeRemoteChildName("."))
        assertFalse(isSafeRemoteChildName("/etc/passwd"))
        assertFalse(isSafeRemoteChildName("a/b"))
        assertFalse(isSafeRemoteChildName("a\\b"))
        assertFalse(isSafeRemoteChildName(""))
    }

    @Test
    fun privateHostClassification() {
        assertTrue(isPrivateOrLoopbackHost("127.0.0.1"))
        assertTrue(isPrivateOrLoopbackHost("192.168.1.10"))
        assertTrue(isPrivateOrLoopbackHost("10.0.0.5"))
        assertTrue(isPrivateOrLoopbackHost("172.16.0.1"))
        assertTrue(isPrivateOrLoopbackHost("172.31.255.1"))
        assertTrue(isPrivateOrLoopbackHost("localhost"))
        assertTrue(isPrivateOrLoopbackHost("nas.local"))
        assertFalse(isPrivateOrLoopbackHost("172.32.0.1"))
        assertFalse(isPrivateOrLoopbackHost("8.8.8.8"))
        assertFalse(isPrivateOrLoopbackHost("example.com"))
        assertFalse(isPrivateOrLoopbackHost("192.168.1.999"))
    }
}
