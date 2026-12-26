package com.hulicode.feature.groupchat.domain

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupChatSettingsTest {

    @Test
    fun effectiveModel_unsetAgent_followsGroupDefault() {
        val settings = GroupChatSettings(defaultProviderId = "p1", defaultModel = "m1")
        val agent = GroupAgentProfile(id = "a", name = "A")
        val effective = agent.effectiveModel(settings)
        assertEquals("p1", effective.providerId)
        assertEquals("m1", effective.model)
    }

    @Test
    fun effectiveModel_agentOverride_winsOverGroupDefault() {
        val settings = GroupChatSettings(defaultProviderId = "p1", defaultModel = "m1")
        val agent = GroupAgentProfile(id = "a", name = "A", providerId = "p2", model = "m2")
        val effective = agent.effectiveModel(settings)
        assertEquals("p2", effective.providerId)
        assertEquals("m2", effective.model)
    }

    @Test
    fun effectiveModel_nothingSet_followsGlobalDefault() {
        val agent = GroupAgentProfile(id = "a", name = "A")
        val effective = agent.effectiveModel(GroupChatSettings())
        assertNull(effective.providerId)
        assertNull(effective.model)
    }

    @Test
    fun normalized_clampsRoundsAndConcurrency() {
        val settings = GroupChatSettings(maxRounds = 99, maxConcurrent = 0).normalized()
        assertEquals(20, settings.maxRounds)
        assertEquals(1, settings.maxConcurrent)
    }

    @Test
    fun oldSnapshotJson_withoutNewFields_stillParses() {
        val oldJson = """
            {"agents":[{"id":"a","name":"旧智能体"}],
             "groups":[{"id":"g","name":"旧群","memberIds":["a"]}],
             "messages":{"g":[{"id":"m","groupId":"g","role":"USER","content":"hi"}]}}
        """.trimIndent()
        val snapshot = Json { ignoreUnknownKeys = true }
            .decodeFromString(GroupChatSnapshot.serializer(), oldJson)
        assertEquals(1, snapshot.agents.size)
        assertTrue(snapshot.agents.first().enabled)
        assertEquals(GroupReplyMode.COMMANDER, snapshot.settings.replyMode)
        assertEquals("hi", snapshot.messages.getValue("g").first().content)
    }
}
