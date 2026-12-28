package com.hulicode.feature.settings.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SponsorCatalogTest {

    @Test
    fun parseSponsorCatalog_parsesMethodsAndUsers() {
        val raw = """
            {
              "methods": [
                {
                  "id": "afdian",
                  "name": { "zh": "爱发电", "en": "Afdian" },
                  "url": "https://afdian.com/a/hulihulihuli",
                  "icon": "heart",
                  "unknownField": true
                }
              ],
              "users": [
                {
                  "name": "arsnyeon",
                  "avatar": "https://example.com/a.png",
                  "url": "https://example.com/u/arsnyeon"
                },
                {
                  "name": "   "
                }
              ]
            }
        """.trimIndent()

        val parsed = SponsorCatalog.parseSponsorCatalog(raw)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.methods.size)
        assertEquals("afdian", parsed.methods[0].id)
        assertEquals("https://afdian.com/a/hulihulihuli", parsed.methods[0].url)
        assertEquals(1, parsed.users.size)
        assertEquals("arsnyeon", parsed.users[0].name)
        // 白名单外链接/头像被剥掉，不进 UI 点击与图片加载。
        assertNull(parsed.users[0].url)
        assertNull(parsed.users[0].avatar)
    }

    @Test
    fun parseSponsorCatalog_invalidOrEmptyReturnsNull() {
        assertNull(SponsorCatalog.parseSponsorCatalog(null))
        assertNull(SponsorCatalog.parseSponsorCatalog("   "))
        assertNull(SponsorCatalog.parseSponsorCatalog("{not-json"))
        assertNull(SponsorCatalog.parseSponsorCatalog("""{"methods":[],"users":[]}"""))
    }

    @Test
    fun parseSponsorCatalog_fallsBackToDefaultMethodWhenOnlyUsersProvided() {
        val parsed = SponsorCatalog.parseSponsorCatalog("""{"users":[{"name":"alice"}]}""")
        assertNotNull(parsed)
        assertEquals(SponsorCatalog.DEFAULT_METHODS, parsed!!.methods)
        assertEquals(1, parsed.users.size)
        assertEquals("alice", parsed.users[0].name)
    }

    @Test
    fun parseSponsorCatalog_stripsNonWhitelistedMethodUrlsAndCapsCounts() {
        val raw = """{"methods":[
          {"id":"afdian","name":{"zh":"爱发电"},"url":"https://evil.example/phish","qrImageUrl":"http://afdian.com/q.png"},
          {"id":"BAD ID!","name":{"zh":"x"},"url":"https://afdian.com/a/x"}
        ],"users":[{"name":"bob","avatar":"https://pic1.afdiancdn.com/a.png","url":"https://afdian.com/u/bob"}]}"""
        val parsed = SponsorCatalog.parseSponsorCatalog(raw)!!
        assertEquals(1, parsed.methods.size)
        assertNull(parsed.methods[0].url)
        assertNull(parsed.methods[0].qrImageUrl)
        assertEquals("https://pic1.afdiancdn.com/a.png", parsed.users[0].avatar)
        assertEquals("https://afdian.com/u/bob", parsed.users[0].url)
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://afdian.com@evil.example/"))
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://sub.afdian.com/a/x"))
    }

    @Test
    fun repoSponsorsJson_isValidAndContainsInitialEntries() {
        val candidates = listOf(
            File("data/sponsors.json"),
            File("../data/sponsors.json")
        )
        val file = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected data/sponsors.json to exist", file)
        val parsed = SponsorCatalog.parseSponsorCatalog(file!!.readText())
        assertNotNull(parsed)
        assertTrue(parsed!!.methods.any { it.url == SponsorCatalog.DEFAULT_AFDIAN_URL })
        // 发电月榜改为运行时从爱发电接口拉取，仓库配置只保留赞助方式，不再维护静态用户名单。
        assertTrue(parsed.users.isEmpty())
    }

    @Test
    fun sanitizeSponsorUrl_pinsPathSubdomainPortAndImageExtension() {
        // 合法形态放行。
        assertEquals(
            "https://afdian.com/a/hulihulihuli",
            SponsorCatalog.sanitizeSponsorUrl("https://afdian.com/a/hulihulihuli")
        )
        assertEquals(
            "https://pic1.afdiancdn.com/avatar/a.png",
            SponsorCatalog.sanitizeSponsorUrl("https://pic1.afdiancdn.com/avatar/a.png", image = true)
        )
        // 任意路径/子域/query/非默认端口/非图片扩展名一律剥掉。
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://afdian.com/login"))
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://afdian.com/a/x?next=https://evil.example"))
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://afdian.com:8443/a/x"))
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://sub.afdian.com/a/x"))
        assertNull(
            SponsorCatalog.sanitizeSponsorUrl("https://a.b.afdiancdn.com/a.png", image = true)
        )
        assertNull(
            SponsorCatalog.sanitizeSponsorUrl("https://pic1.afdiancdn.com/track", image = true)
        )
        assertNull(
            SponsorCatalog.sanitizeSponsorUrl("https://pic1.afdiancdn.com/a.png?u=1", image = true)
        )
        assertNull(SponsorCatalog.sanitizeSponsorUrl("https://afdian.com/a/x", image = true))
    }
}
