package com.hulicode.feature.credentials.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** GitHub App 安装体检：授权成功后当场判明建仓/push 会不会被安装配置挡住。 */
class GitHubInstallationStatusTest {

    private val fullPermissions = mapOf(
        "contents" to "write",
        "workflows" to "write",
        "repository_creation" to "write"
    )

    @Test
    fun `all repositories with full write permissions is healthy`() {
        val status = GitHubInstallationStatus(
            installed = true,
            repositorySelection = "all",
            permissions = fullPermissions
        )
        assertTrue(status.isHealthy)
        assertFalse(status.limitedSelection)
        assertEquals(emptyList<String>(), status.missingWritePermissions())
    }

    @Test
    fun `selected repositories is limited even with full permissions`() {
        val status = GitHubInstallationStatus(
            installed = true,
            repositorySelection = "selected",
            permissions = fullPermissions
        )
        assertTrue(status.limitedSelection)
        assertFalse(status.isHealthy)
    }

    @Test
    fun `administration write satisfies repository creation`() {
        val status = GitHubInstallationStatus(
            installed = true,
            repositorySelection = "all",
            permissions = mapOf(
                "contents" to "write",
                "workflows" to "write",
                "administration" to "write"
            )
        )
        assertTrue(status.isHealthy)
    }

    @Test
    fun `read only permissions are reported as missing`() {
        val status = GitHubInstallationStatus(
            installed = true,
            repositorySelection = "all",
            permissions = mapOf("contents" to "read", "metadata" to "read")
        )
        assertEquals(
            listOf("Contents", "Workflows", "Repository creation"),
            status.missingWritePermissions()
        )
        assertFalse(status.isHealthy)
    }

    @Test
    fun `not installed reports no missing permissions`() {
        val status = GitHubInstallationStatus(installed = false)
        assertEquals(emptyList<String>(), status.missingWritePermissions())
        assertFalse(status.limitedSelection)
        assertFalse(status.isHealthy)
    }
}
