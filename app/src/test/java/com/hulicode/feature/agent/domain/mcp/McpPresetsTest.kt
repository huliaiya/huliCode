package com.hulicode.feature.agent.domain.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpPresetsTest {
    @Test
    fun githubPresetIsOfficialRemoteEndpointWithOAuth() {
        val preset = McpPresets.github
        assertEquals("github", preset.name)
        assertTrue(McpServerConfig.isValidName(preset.name))
        assertEquals("https://api.githubcopilot.com/mcp/", preset.url)
        assertEquals(McpTransportType.STREAMABLE_HTTP, preset.type)
        assertFalse(preset.isStdio)
        assertEquals(McpAuthConfig.TYPE_OAUTH, preset.auth?.type)
        assertTrue(preset.headers.isEmpty())
    }
}
