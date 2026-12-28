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
        // jsDelivr 与源站两运营方一致可落盘，优先选源站那票。
        assertEquals(2 to true, choice)
    }

    @Test
    fun corroboration_sameOperatorSubdomainsDoNotPersist() {
        // fastly/cdn/gcore 同属 jsDelivr 一个运营方：三子域一致也只算
        // 一票，未经源站/异运营方互证只用不落盘。
        assertEquals(
            0 to false,
            RepoDataFetcher.corroborationChoice(
                listOf(
                    "fastly.jsdelivr.net" to "x",
                    "cdn.jsdelivr.net" to "x",
                    "gcore.jsdelivr.net" to "x"
                )
            )
        )
        // 用户镜像（异运营方）与 jsDelivr 一致则可落盘。
        assertEquals(
            0 to true,
            RepoDataFetcher.corroborationChoice(
                listOf("mirror.example.com" to "x", "cdn.jsdelivr.net" to "x")
            )
        )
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
