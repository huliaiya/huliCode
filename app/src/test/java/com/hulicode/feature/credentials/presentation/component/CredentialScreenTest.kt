package com.hulicode.feature.credentials.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialScreenTest {

    @Test
    fun credentialsOnly_singlePage() {
        assertEquals(1, credentialPageCount(credentialsOnly = true))
    }

    @Test
    fun dualTab_twoPages() {
        assertEquals(2, credentialPageCount(credentialsOnly = false))
    }
}
