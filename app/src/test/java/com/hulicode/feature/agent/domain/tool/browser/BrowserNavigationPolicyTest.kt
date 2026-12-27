package com.hulicode.feature.agent.domain.tool.browser

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserNavigationPolicyTest {

    @Test
    fun navigationWhitelist_onlyHttpHttpsAndBlank() {
        assertTrue(isAllowedBrowserNavigation("https", "example.com", "https://example.com", false))
        // 明文只放行局域网/私有地址，公网 http 拦截。
        assertFalse(isAllowedBrowserNavigation("http", "example.com", "http://example.com", false))
        assertTrue(isAllowedBrowserNavigation("http", "192.168.1.24", "http://192.168.1.24:3000", false))
        assertTrue(isAllowedBrowserNavigation("about", "", "about:blank", false))
        assertFalse(isAllowedBrowserNavigation("file", "", "file:///data/data/secret", false))
        assertFalse(isAllowedBrowserNavigation("content", "com.example", "content://com.example/x", false))
        assertFalse(isAllowedBrowserNavigation("intent", "", "intent://x", false))
        assertFalse(isAllowedBrowserNavigation("javascript", "", "javascript:alert(1)", false))
        assertFalse(isAllowedBrowserNavigation("data", "", "data:text/html,hi", false))
        assertFalse(isAllowedBrowserNavigation("about", "", "about:config", false))
    }

    @Test
    fun localVirtualHost_onlyWhenLocalRootBound() {
        assertFalse(
            isAllowedBrowserNavigation("https", LOCAL_BROWSER_HOST, "https://$LOCAL_BROWSER_HOST/a.html", false)
        )
        assertTrue(
            isAllowedBrowserNavigation("https", LOCAL_BROWSER_HOST, "https://$LOCAL_BROWSER_HOST/a.html", true)
        )
        assertFalse(
            isAllowedBrowserNavigation("http", LOCAL_BROWSER_HOST, "http://$LOCAL_BROWSER_HOST/a.html", true)
        )
    }

    @Test
    fun resolveLocalFile_staysInsideRoot() {
        val root = Files.createTempDirectory("browser-local").toFile()
        try {
            val page = File(root, "index.html").apply { writeText("<html></html>") }
            File(root, "style.css").writeText("body{}")
            assertEquals(page.canonicalFile, resolveLocalBrowserFile(root, "/index.html"))
            assertEquals(page.canonicalFile, resolveLocalBrowserFile(root, "/"))
            assertNull(resolveLocalBrowserFile(root, "/../secret.txt"))
            assertNull(resolveLocalBrowserFile(root, "/%2e%2e/secret.txt"))
            assertNull(resolveLocalBrowserFile(root, "/sub/../../secret.txt"))
        } finally {
            root.deleteRecursively()
        }
    }
}
