package com.hulicode.feature.settings.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * appControl 覆盖守护：快照（list_settings 可读）键、set_setting 可写键、
 * 自带技能文档（hulicode-control/SKILL.md）与 action 枚举四方对账。
 *
 * 新增设置键时必须同时补快照、写入分支与技能文档，否则本测试失败；
 * 只读状态键（系统权限等）与旧拼写兼容别名在下方显式登记。
 */
class AppControlCoverageTest {

    /** 只读状态键：快照有、写入分支抛只读错误，AI 不得伪装系统权限已授予。 */
    private val readOnlyKeys = setOf(
        "superisland.notificationpermissiongranted",
        "superisland.liveupdatepermissiongranted",
        "superisland.devicemanufacturer",
        "floatingwindow.overlaypermissiongranted",
        "backup.autolastbackupat"
    )

    /** 旧拼写兼容别名：只有写入分支、快照用规范键。 */
    private val legacyWriteAliases = setOf(
        "general.firstbytetimesec",
        "general.streamidletimesec"
    )

    private fun readRepoFile(relativeFromApp: String): String {
        // Gradle 单测工作目录是模块根 app/，IDE 从仓库根运行时退回 app/ 前缀。
        val candidates = listOf(File(relativeFromApp), File("app/$relativeFromApp"))
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $relativeFromApp（工作目录 ${File(".").absolutePath}）")
        return file.readText()
    }

    private val toolSource: String by lazy {
        readRepoFile(
            "src/main/java/com/hulicode/feature/settings/runtime/AppControlTool.kt"
        )
    }

    private val skillDoc: String by lazy {
        readRepoFile("src/main/assets/skills/hulicode-control/SKILL.md")
    }

    /** 快照键（原文大小写）：put("a.b", ...) 与 result["a.b"] 两种写法。 */
    private fun snapshotKeysRaw(): Set<String> {
        val snapshotRegion = toolSource
            .substringAfter("private suspend fun settingsSnapshot()")
            .substringBefore("private suspend fun setSetting(")
        val putKeys = Regex("""put(?:NullableFloat)?\("([A-Za-z]+\.[A-Za-z0-9.]+)"""")
            .findAll(snapshotRegion).map { it.groupValues[1] }
        val resultKeys = Regex("""result\["([a-z]+\.[a-z0-9.]+)"]""")
            .findAll(snapshotRegion).map { it.groupValues[1] }
        return (putKeys + resultKeys).toSet()
    }

    /** set_setting 写入分支键（小写，含只读键的抛错分支与旧别名）。 */
    private fun setterKeys(): Set<String> {
        val setterRegion = toolSource
            .substringAfter("private suspend fun setSetting(")
            .substringBefore("private fun notificationsGranted()")
        return Regex(""""([a-z]+\.[a-z0-9.]+)"""")
            .findAll(setterRegion).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun snapshotKeys_allWritableOrDeclaredReadOnly() {
        val snapshot = snapshotKeysRaw().map { it.lowercase() }.toSet()
        val setters = setterKeys()
        // 子代理档位键在快照里是模板 models.subagent.${tier}.providerId/model，
        // 写入侧走 else 动态解析，单独核对模板存在。
        assertTrue(toolSource.contains("models.subagent.\${tier.apiValue}.providerId"))
        assertTrue(toolSource.contains("models.subagent.\${tier.apiValue}.model"))
        val missingSetter = snapshot - setters - readOnlyKeys
        assertEquals("快照有但 set_setting 写不了的键（补写入分支或登记只读）", emptySet<String>(), missingSetter)
        // "models.subagent." 是写入侧动态解析档位键的前缀字面量，不是完整键。
        val orphanSetter = setters - snapshot - legacyWriteAliases - readOnlyKeys - "models.subagent."
        assertEquals("set_setting 有但快照读不到的键（补快照或登记旧别名）", emptySet<String>(), orphanSetter)
    }

    @Test
    fun snapshotKeys_allDocumentedInSkill() {
        val undocumented = snapshotKeysRaw().filter { key -> key !in skillDoc }
        assertEquals("技能文档未列出的设置键", emptyList<String>(), undocumented)
        assertTrue("技能文档应说明子代理档位键", "models.subagent." in skillDoc)
    }

    @Test
    fun superIslandAndFloatingWindowKeys_present() {
        val snapshot = snapshotKeysRaw().map { it.lowercase() }.toSet()
        val expected = setOf(
            "superisland.enabled",
            "superisland.notificationpermissiongranted",
            "superisland.liveupdatepermissiongranted",
            "floatingwindow.enabled",
            "floatingwindow.sizedp",
            "floatingwindow.opacitypercent",
            "floatingwindow.onlyinbackground",
            "floatingwindow.edgedockenabled",
            "floatingwindow.showtext",
            "floatingwindow.showstatusdot",
            "floatingwindow.positionx",
            "floatingwindow.positiony",
            "floatingwindow.overlaypermissiongranted"
        )
        assertEquals(emptySet<String>(), expected - snapshot)
        // 除只读权限状态外都必须可写。
        assertEquals(emptySet<String>(), (expected - readOnlyKeys) - setterKeys())
    }

    @Test
    fun actionEnum_matchesExecuteDispatch() {
        val enumRegion = toolSource
            .substringAfter("enum = listOf(")
            .substringBefore(")\n        ),")
        val enumActions = Regex(""""([a-z_]+)"""")
            .findAll(enumRegion).map { it.groupValues[1] }.toSet()
        val executeRegion = toolSource
            .substringAfter("override suspend fun execute(")
            .substringBefore("private suspend fun listSkills()")
        val dispatched = Regex(""""([a-z_]+)" ->""")
            .findAll(executeRegion).map { it.groupValues[1] }.toSet()
        assertEquals("action 枚举与 execute 分发不一致", enumActions, dispatched)
        // 技能文档应提到每个 action，AI 才知道能调用。
        val undocumented = enumActions.filter { it !in skillDoc }
        assertEquals("技能文档未提到的 action", emptyList<String>(), undocumented)
    }

    @Test
    fun sensitiveSurfaces_requireStrongConfirmation() {
        // 敏感前缀/键必须留在强确认清单里：备份（含密钥）、插件源、悬浮窗开启等。
        listOf(
            "\"backup.\"", "\"plugins.\"",
            "\"floatingwindow.enabled\"", "\"superisland.enabled\"",
            "\"groupchat.defaultselection\""
        ).forEach { token ->
            assertTrue("敏感清单缺少 $token", token in toolSource)
        }
    }
}
