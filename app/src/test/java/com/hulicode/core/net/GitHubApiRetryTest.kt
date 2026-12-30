package com.hulicode.core.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubApiRetryTest {
    @Test
    fun `401 only retries without token`() {
        assertTrue(githubApiShouldContinue(401, sameClient = true, nextWithToken = false))
        assertTrue(githubApiShouldContinue(401, sameClient = false, nextWithToken = false))
        assertFalse(githubApiShouldContinue(401, sameClient = false, nextWithToken = true))
    }

    @Test
    fun `network and proxy failures only retry on another route`() {
        assertTrue(githubApiShouldContinue(null, sameClient = false, nextWithToken = true))
        assertFalse(githubApiShouldContinue(null, sameClient = true, nextWithToken = false))
        assertTrue(githubApiShouldContinue(407, sameClient = false, nextWithToken = false))
        assertFalse(githubApiShouldContinue(403, sameClient = true, nextWithToken = false))
    }

    @Test
    fun `other http errors do not retry`() {
        assertFalse(githubApiShouldContinue(404, sameClient = false, nextWithToken = false))
        assertFalse(githubApiShouldContinue(422, sameClient = false, nextWithToken = false))
    }
}
