package com.hulicode.feature.settings.presentation.component

import com.hulicode.R
import org.junit.Assert.assertEquals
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
}
