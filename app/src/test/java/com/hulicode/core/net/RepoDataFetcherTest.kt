package com.hulicode.core.net

import org.junit.Assert.assertFalse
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
}
