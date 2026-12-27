package com.hulicode.feature.settings.presentation.section

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckStateHolderTest {

    @Test
    fun operationGate_checkDownloadInstallAreMutuallyExclusive() {
        val gate = UpdateOperationGate()
        assertTrue(gate.tryBegin(UpdateOperation.CHECK))
        assertFalse(gate.tryBegin(UpdateOperation.DOWNLOAD))
        assertFalse(gate.tryBegin(UpdateOperation.INSTALL))
        gate.end(UpdateOperation.CHECK)
        assertNull(gate.active())
        assertTrue(gate.tryBegin(UpdateOperation.DOWNLOAD))
        assertFalse(gate.tryBegin(UpdateOperation.CHECK))
        gate.end(UpdateOperation.DOWNLOAD)
        assertTrue(gate.tryBegin(UpdateOperation.INSTALL))
    }

    @Test
    fun operationGate_transitionHandsOverAndOldEndDoesNotRelease() {
        val gate = UpdateOperationGate()
        assertTrue(gate.tryBegin(UpdateOperation.DOWNLOAD))
        // 下载顺势转安装：原子交接，检查仍不能插进来
        assertTrue(gate.transition(UpdateOperation.DOWNLOAD, UpdateOperation.INSTALL))
        assertEquals(UpdateOperation.INSTALL, gate.active())
        assertFalse(gate.tryBegin(UpdateOperation.CHECK))
        // 下载协程收尾 end(DOWNLOAD) 不能误放行安装
        gate.end(UpdateOperation.DOWNLOAD)
        assertEquals(UpdateOperation.INSTALL, gate.active())
        gate.end(UpdateOperation.INSTALL)
        assertNull(gate.active())
    }

    @Test
    fun operationGate_transitionFromWrongOperationFails() {
        val gate = UpdateOperationGate()
        assertTrue(gate.tryBegin(UpdateOperation.CHECK))
        assertFalse(gate.transition(UpdateOperation.DOWNLOAD, UpdateOperation.INSTALL))
        assertEquals(UpdateOperation.CHECK, gate.active())
    }
}
