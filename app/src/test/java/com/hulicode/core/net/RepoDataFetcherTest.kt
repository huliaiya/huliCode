package com.hulicode.core.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepoDataFetcherTest {
    @Test
    fun safeRepoPath_rejectsTraversalAndAbsolute() {
        assertTrue(RepoDataFetcher.isSafeRepoPath("data/providers.json"))
        assertFalse(RepoDataFetcher.isSafeRepoPath("../data/providers.json"))
        assertFalse(RepoDataFetcher.isSafeRepoPath("data/../secret"))
        assertFalse(RepoDataFetcher.isSafeRepoPath("/etc/passwd"))
        assertFalse(RepoDataFetcher.isSafeRepoPath("data\\providers.json"))
        assertFalse(RepoDataFetcher.isSafeRepoPath(""))
        assertFalse(RepoDataFetcher.isSafeRepoPath("data//providers.json"))
    }

    @Test
    fun corroboration_twoAgreeingNodesPersist() {
        val choice = RepoDataFetcher.corroborationChoice(
            listOf(
                "fastly.jsdelivr.net" to "poisoned",
                "cdn.jsdelivr.net" to "good",
                "raw.githubusercontent.com" to "good"
            )
        )
        assertEquals(1 to true, choice)
    }

    @Test
    fun corroboration_singleMirrorNotPersistedRawPersisted() {
        // 首成功单镜像：可用但不落盘，毒化不了 12h 缓存。
        assertEquals(
            0 to false,
            RepoDataFetcher.corroborationChoice(listOf("fastly.jsdelivr.net" to "x"))
        )
        assertEquals(
            1 to true,
            RepoDataFetcher.corroborationChoice(
                listOf("fastly.jsdelivr.net" to "poisoned", "raw.githubusercontent.com" to "good")
            )
        )
        // 同一主机两次成功不算互证。
        assertEquals(
            0 to false,
            RepoDataFetcher.corroborationChoice(
                listOf("fastly.jsdelivr.net" to "x", "fastly.jsdelivr.net" to "x")
            )
        )
        assertNull(RepoDataFetcher.corroborationChoice(emptyList()))
    }
}
