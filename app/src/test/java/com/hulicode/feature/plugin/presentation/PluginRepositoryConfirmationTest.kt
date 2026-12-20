package com.hulicode.feature.plugin.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PluginRepositoryConfirmationTest {

    @Test
    fun shortGitHubRepositoryMatchesFullAddress() {
        assertEquals(
            normalizeRepositoryInput("https://github.com/wxichen/hulicode-plugins"),
            normalizeRepositoryInput("wxichen/hulicode-plugins")
        )
    }

    @Test
    fun differentRepositoryDoesNotMatch() {
        assertNotEquals(
            normalizeRepositoryInput("wxichen/hulicode-plugins"),
            normalizeRepositoryInput("wxichen/other-plugin")
        )
    }
}
