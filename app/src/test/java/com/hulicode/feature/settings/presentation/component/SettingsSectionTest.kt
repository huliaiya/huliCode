package com.hulicode.feature.settings.presentation.component

import com.hulicode.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsSectionTest {

    @Test
    fun `super island is its own section right after memory management`() {
        val sections = SettingsSection.entries
        assertEquals(
            sections.indexOf(SettingsSection.MemoryManagement) + 1,
            sections.indexOf(SettingsSection.SuperIsland)
        )
        assertEquals(R.string.settings_super_island, SettingsSection.SuperIsland.titleRes)
        assertEquals(1, SettingsSection.SuperIsland.depth())
    }

    @Test
    fun `every menu section is registered in settings search catalog`() {
        // 设置搜索与菜单共用目录：菜单新增分区却忘了登记 section(...) 时
        // 该分区在搜索里搜不到，此守卫按源码扫描拦住不同步。
        fun source(name: String): String {
            val relative =
                "com/hulicode/feature/settings/presentation/component/$name"
            val candidates = listOf(
                File("src/main/java/$relative"),
                File("app/src/main/java/$relative")
            )
            return candidates.first { it.isFile }.readText()
        }
        val menuSections = Regex("""onOpen\(SettingsSection\.(\w+)\)""")
            .findAll(source("SettingsMenu.kt")).map { it.groupValues[1] }.toSet()
        val catalogSections = Regex("""section\(R\.string\.\w+, SettingsSection\.(\w+)""")
            .findAll(source("SettingsCatalog.kt")).map { it.groupValues[1] }.toSet()
        val missing = menuSections - catalogSections
        assertTrue("菜单分区未登记进设置搜索目录: $missing", missing.isEmpty())
    }

    private fun item(
        title: String,
        subtitle: String = "",
        keywords: String = "",
        isSection: Boolean = false
    ) = SettingsSearchItem(title, subtitle, keywords, isSection = isSection) {}

    @Test
    fun `search tokenizes multi word queries with AND semantics`() {
        val island = item("超级岛", keywords = "悬浮窗 小狐狸 super island floating")
        assertTrue(island.matches("超级岛 悬浮"))
        assertTrue(island.matches("超级岛\u3000悬浮")) // 全角空格分隔
        assertFalse(island.matches("超级岛 备份")) // 任一词不命中整体不命中
        assertTrue(item("运行中发送", keywords = "排队 插入").matches("运行中 发送"))
    }

    @Test
    fun `search normalizes full width and punctuation`() {
        val mcp = item("MCP 服务器", keywords = "工具 server")
        assertTrue(mcp.matches("ＭＣＰ")) // 全角转半角 + 大小写
        assertTrue(mcp.matches("mcp，服务器")) // 标点作分隔符
        assertTrue(item("API Key", keywords = "密钥").matches("api-key"))
        assertFalse(mcp.matches(""))
        assertFalse(mcp.matches("   "))
    }

    @Test
    fun `ascii tokens require word start but keep abbreviations`() {
        val login = item("登录账号", keywords = "sign in login account")
        assertFalse(login.matches("log")) // log 不误报 login
        assertFalse(item("Login").matches("log"))
        assertTrue(login.matches("login"))
        assertTrue(item("MCP", keywords = "mcp 工具").matches("mcp"))
        assertTrue(item("GitHub 镜像", keywords = "github mirror").matches("github"))
        assertTrue(item("添加MCP服务器").matches("mcp")) // 前为中文也算词首
    }

    @Test
    fun `score ranks exact prefix contains keywords subtitle and sections`() {
        val exact = item("备份", subtitle = "数据与诊断")
        val prefix = item("备份与恢复", subtitle = "数据与诊断")
        val contains = item("自动备份设置", subtitle = "数据与诊断")
        val keyword = item("导出", keywords = "备份 backup")
        val subtitleOnly = item("导出", subtitle = "备份")
        val ranked = listOf(subtitleOnly, keyword, contains, prefix, exact)
            .sortedByDescending { it.score("备份") }
        assertEquals(listOf(exact, prefix, contains, keyword, subtitleOnly), ranked)
        // 分区条目同名时加权靠前
        val section = item("备份", subtitle = "数据与诊断", isSection = true)
        assertTrue(section.score("备份") > exact.score("备份"))
        assertEquals(0, exact.score("不存在的词"))
    }

    @Test
    fun `every menu section has in-page search entries and catalog stays large`() {
        fun source(name: String): String {
            val relative =
                "com/hulicode/feature/settings/presentation/component/$name"
            val candidates = listOf(
                File("src/main/java/$relative"),
                File("app/src/main/java/$relative")
            )
            return candidates.first { it.isFile }.readText()
        }
        val menuSections = Regex("""onOpen\(SettingsSection\.(\w+)\)""")
            .findAll(source("SettingsMenu.kt")).map { it.groupValues[1] }.toSet()
        val catalog = source("SettingsCatalog.kt")
        val entrySections = Regex("""entry\(R\.string\.\w+,[^)]*?SettingsSection\.(\w+)""")
            .findAll(catalog).map { it.groupValues[1] }.toSet()
        val zeroEntry = menuSections - entrySections
        assertTrue("菜单分区在搜索里只有分区入口、没有页内条目: $zeroEntry", zeroEntry.isEmpty())
        val entryCount = Regex("""entry\(R\.string\.""").findAll(catalog).count()
        assertTrue("设置搜索页内条目过少: $entryCount", entryCount >= 490)
    }

    @Test
    fun `catalog keywords cover pinyin initials and option values`() {
        fun source(name: String): String {
            val relative =
                "com/hulicode/feature/settings/presentation/component/$name"
            val candidates = listOf(
                File("src/main/java/$relative"),
                File("app/src/main/java/$relative")
            )
            return candidates.first { it.isFile }.readText()
        }
        val catalog = source("SettingsCatalog.kt")
        // 拼音全拼与首字母样例：超级岛/备份/供应商/容器/代理
        listOf("chaojidao", "cjd", "beifen", "gongyingshang", "gys", "rongqi", "daili")
            .forEach { assertTrue("目录缺少拼音关键词: $it", catalog.contains(it)) }
        // 选项值入 keywords 样例
        listOf("socks5", "stable latest", "繁體中文", "beta 测试版", "username password",
            "最大并发 concurrent", "自动备份口令", "频率惩罚", "frequency presence penalty",
            "隐藏个人背景图", "默认模型 default model")
            .forEach { assertTrue("目录缺少选项值关键词: $it", catalog.contains(it)) }
        // 首字母缩写作为独立词可命中，短 ASCII 词不误报长词
        assertTrue(item("超级岛", keywords = "chaojidao cjd").matches("cjd"))
        assertTrue(item("超级岛", keywords = "chaojidao cjd").matches("chaojidao"))
        assertTrue(item("代理", keywords = "socks5 http https").matches("socks5"))
        // 结果封顶已从 60 提高，总数在结果头显示
        val menu = source("SettingsMenu.kt")
        assertFalse(menu.contains("MAX_SEARCH_RESULTS = 60"))
        assertTrue(menu.contains("MAX_SEARCH_RESULTS = 500"))
        assertTrue(menu.contains("rankedResults.size"))
    }
}
