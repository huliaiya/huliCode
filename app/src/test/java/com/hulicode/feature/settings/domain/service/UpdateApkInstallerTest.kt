package com.hulicode.feature.settings.domain.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateApkInstallerTest {

    @Test
    fun recognizesSuccessfulPmInstall() {
        assertTrue(isPmInstallSuccess(0, "Success"))
        assertTrue(isPmInstallSuccess(0, "Success\n"))
    }

    @Test
    fun rejectsFailureOutputEvenWhenExitCodeIsZero() {
        assertFalse(isPmInstallSuccess(0, "Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"))
        assertFalse(isPmInstallSuccess(0, "Error: package conflict"))
        assertFalse(isPmInstallSuccess(1, "Success"))
    }
}
