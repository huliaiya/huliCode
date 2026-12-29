package com.hulicode.feature.settings.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * appControl 覆盖守护：快照（list_settings 可读）键、set_setting 可写键、
 * 自带技能文档（hulicode-control/SKILL.md）与 action 枚举四方对账，
 * 外加只读 action 白名单与掩码口径的防漂移检查。
 *
 * 解析口径刻意收紧，避免假覆盖：
 * - 写入键只认 setSetting 的 when 分支标签（行首引号键 + `->`/`,`），
 *   错误文案里提到的键名不算已实现；
 * - 技能文档只认反引号内的完整 token，散文里顺带提及不算已记录；
 * - 只读键必须同时出现在快照与只读抛错分支，且不得算作可写。
 */
class AppControlCoverageTest {

    /** 只读状态键：快照有、写入分支抛只读错误，AI 不得伪装系统权限已授予。 */
    private val readOnlyKeys = setOf(
        "superisland.notificationpermissiongranted",
        "superisland.liveupdatepermissiongranted",
        "superisland.devicemanufacturer",
        "floatingwindow.overlaypermissiongranted",
        "backup.autolastbackupat",
        // 自动备份口令/明文确认是用户专属决定，只读展示、写入抛错。
        "backup.autoencrypted",
        "backup.autoplaintextacknowledged",
        // 群聊默认模型成对生效：单键只读展示，写入走 groupChat.defaultSelection。
        "groupchat.defaultproviderid",
        "groupchat.defaultmodel"
    )

    /** 只有写入分支、快照用规范键或已下线的键：旧拼写别名 + 明确拒绝的死设置。 */
    private val writeOnlyKeys = setOf(
        "general.firstbytetimesec",
        "general.streamidletimesec",
        // 自动备份固定剥离密钥，该键只保留拒绝分支给出说明，不得回到快照。
        "backup.autoincludesecrets"
    )

    private fun readRepoFile(relativeFromApp: String): String {
        // Gradle 单测工作目录是模块根 app/，IDE 从仓库根运行时退回 app/ 前缀。
        val candidates = listOf(File(relativeFromApp), File("app/$relativeFromApp"))
        val file = candidates.firstOrNull { it.isFile }
            ?: error("找不到 $relativeFromApp（工作目录 ${File(".").absolutePath}）")
        return file.readText()
    }

    private val toolSource: String by lazy {
        readRepoFile("src/main/java/com/hulicode/feature/settings/runtime/AppControlTool.kt")
    }

    private val skillDoc: String by lazy {
        readRepoFile("src/main/assets/skills/hulicode-control/SKILL.md")
    }

    private val agentToolSource: String by lazy {
        readRepoFile("src/main/java/com/hulicode/feature/agent/domain/tool/AgentTool.kt")
    }

    private val engineSource: String by lazy {
        readRepoFile(
            "src/main/java/com/hulicode/feature/agent/domain/permission/ToolPermissionPolicyEngine.kt"
        )
    }

    /** 快照键（原文大小写）：put("a.b", ...) 与 result["a.b"] 两种写法。 */
    private fun snapshotKeysRaw(): Set<String> {
        val snapshotRegion = toolSource
            .substringAfter("private suspend fun settingsSnapshot()")
            .substringBefore("private suspend fun setSetting(")
        assertTrue("快照区段定位失败", snapshotRegion.isNotBlank())
        val putKeys = Regex("""put(?:NullableFloat)?\("([A-Za-z]+\.[A-Za-z0-9.]+)"""")
            .findAll(snapshotRegion).map { it.groupValues[1] }
        val resultKeys = Regex("""result\["([a-z]+\.[a-z0-9.]+)"]""")
            .findAll(snapshotRegion).map { it.groupValues[1] }
        return (putKeys + resultKeys).toSet()
    }

    /**
     * set_setting 的 when 分支标签键（小写）：只认行首的 `"a.b" ->` / `"a.b",`，
     * 函数体里其它位置出现的键名字符串（错误文案、比较）不算实现。
     */
    private fun setterBranchKeys(): Set<String> {
        val setterRegion = toolSource
            .substringAfter("private suspend fun setSetting(")
            .substringBefore("private fun notificationsGranted()")
        assertTrue("setSetting 区段定位失败", setterRegion.isNotBlank())
        return setterRegion.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("\"") }
            .flatMap { line ->
                Regex(""""([a-z]+\.[a-z0-9.]+)"""").findAll(line).map { it.groupValues[1] }
            }
            .filter { key ->
                // 分支标签行必须带 -> 或以逗号续接多标签；纯字符串行不算。
                setterRegion.lineSequence().any { raw ->
                    val line = raw.trim()
                    line.startsWith("\"") && "\"$key\"" in line &&
                        (line.contains("->") || line.endsWith(","))
                }
            }
            .toSet()
    }

    /** 技能文档反引号内的完整 token 集合。 */
    private fun skillDocTokens(): Set<String> =
        Regex("""`([^`]+)`""").findAll(skillDoc).map { it.groupValues[1].trim() }.toSet()

    @Test
    fun snapshotKeys_allWritableOrDeclaredReadOnly() {
        val snapshot = snapshotKeysRaw().map { it.lowercase() }.toSet()
        val setters = setterBranchKeys()
        // 子代理档位键在快照里是模板 models.subagent.${tier}.providerId/model，
        // 写入侧走 else 动态解析，单独核对模板与解析入口存在。
        assertTrue(toolSource.contains("models.subagent.\${tier.apiValue}.providerId"))
        assertTrue(toolSource.contains("models.subagent.\${tier.apiValue}.model"))
        assertTrue(toolSource.contains("key.startsWith(\"models.subagent.\")"))
        val missingSetter = snapshot - setters - readOnlyKeys
        assertEquals("快照有但 set_setting 写不了的键（补写入分支或登记只读）", emptySet<String>(), missingSetter)
        val orphanSetter = setters - snapshot - writeOnlyKeys - readOnlyKeys
        assertEquals("set_setting 有分支但快照读不到的键（补快照或登记别名/拒绝键）", emptySet<String>(), orphanSetter)
        // 只读键必须真在快照里、且有抛错分支，不能只登记不实现。
        assertEquals("登记的只读键不在快照中", emptySet<String>(), readOnlyKeys - snapshot)
        assertEquals("登记的只读键没有写入抛错分支", emptySet<String>(), readOnlyKeys - setters)
        // 死设置不得回到快照冒充可写。
        assertFalse("backup.autoIncludeSecrets 不得出现在快照", "backup.autoincludesecrets" in snapshot)
    }

    @Test
    fun snapshotKeys_allDocumentedInSkill() {
        val tokens = skillDocTokens()
        val undocumented = snapshotKeysRaw().filter { key -> key !in tokens }
        assertEquals("技能文档未以完整键名记录的设置键", emptyList<String>(), undocumented)
        assertTrue(
            "技能文档应说明子代理档位键",
            tokens.any { it.startsWith("models.subagent.") }
        )
        assertFalse(
            "技能文档不得再宣传已下线的 backup.autoIncludeSecrets",
            "backup.autoIncludeSecrets" in tokens
        )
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
        assertEquals(emptySet<String>(), (expected - readOnlyKeys) - setterBranchKeys())
    }

    private fun actionEnum(): Set<String> {
        val enumRegion = toolSource
            .substringAfter("\"action\" to ToolParameter(")
            .substringAfter("enum = listOf(")
            .substringBefore(")\n        ),")
        assertTrue("action 枚举区段定位失败", enumRegion.isNotBlank())
        return Regex(""""([a-z_]+)"""").findAll(enumRegion).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun actionEnum_matchesExecuteDispatch() {
        val enumActions = actionEnum()
        val executeRegion = toolSource
            .substringAfter("override suspend fun execute(")
            .substringBefore("private fun parseScopeArg(")
        val dispatched = Regex(""""([a-z_]+)" ->""")
            .findAll(executeRegion).map { it.groupValues[1] }.toSet()
        assertEquals("action 枚举与 execute 分发不一致", enumActions, dispatched)
        // 技能文档应以 action=<name> 或完整 token 提到每个 action，AI 才知道能调用。
        val tokens = skillDocTokens()
        val undocumented = enumActions.filter { action ->
            action !in tokens && tokens.none { it.startsWith("action=$action") }
        }
        assertEquals("技能文档未提到的 action", emptyList<String>(), undocumented)
    }

    @Test
    fun readOnlyActions_singleSourceOfTruth() {
        fun parseSet(name: String): Set<String> {
            val region = agentToolSource
                .substringAfter("val $name = setOf(")
                .substringBefore(")")
            assertTrue("$name 区段定位失败", region.isNotBlank())
            return Regex(""""([a-z_]+)"""").findAll(region).map { it.groupValues[1] }.toSet()
        }
        val localRead = parseSet("LOCAL_READ")
        val networkRead = parseSet("NETWORK_READ")
        assertTrue("本地/联网只读清单不得重叠", localRead.intersect(networkRead).isEmpty())
        assertEquals(
            "只读 action 必须是枚举子集",
            emptySet<String>(),
            (localRead + networkRead) - actionEnum()
        )
        assertTrue(
            "新只读 action 必须登记 LOCAL_READ",
            localRead.containsAll(setOf("list_theme_packs", "list_prompts", "list_group_agents"))
        )
        // 工具能力判定与权限引擎 AUTO 白名单必须共用同一份清单。
        assertTrue(toolSource.contains("in AppControlActions.LOCAL_READ"))
        assertTrue(toolSource.contains("in AppControlActions.NETWORK_READ"))
        assertTrue(engineSource.contains("\"appControl\" to AppControlActions.READ_ONLY"))
        // 本地只读不得混入 NETWORK_READ，否则引擎的精确能力放行永不命中。
        val capabilitiesRegion = toolSource
            .substringAfter("override fun effectiveCapabilities")
            .substringBefore("override val parameters")
        val localBranch = capabilitiesRegion
            .substringAfter("in AppControlActions.LOCAL_READ")
            .substringBefore("in AppControlActions.NETWORK_READ")
        assertFalse("本地只读分支混入了 NETWORK_READ", "NETWORK_READ" in localBranch)
    }

    @Test
    fun maskedKeys_exactListAndSnapshotRedacted() {
        val maskedRegion = toolSource
            .substringAfter("val MASKED_SETTING_KEYS = setOf(")
            .substringBefore(")")
        val masked = Regex(""""([a-z]+\.[a-z]+)"""")
            .findAll(maskedRegion).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "proxy.password", "push.webhookurl", "push.smtppassword",
                "plugins.customindexurls", "ftp.password"
            ),
            masked
        )
        // 快照里的插件源必须脱敏回读，不得明文 joinToString。
        val snapshotRegion = toolSource
            .substringAfter("private suspend fun settingsSnapshot()")
            .substringBefore("private suspend fun setSetting(")
        val customIndexLine = snapshotRegion.lineSequence()
            .firstOrNull { it.contains("customIndexUrls.first()") }
            ?: error("快照缺少 plugins.customIndexUrls")
        val following = snapshotRegion.substringAfter("customIndexUrls.first()").take(200)
        assertTrue(
            "plugins.customIndexUrls 快照未脱敏：$customIndexLine",
            "displaySafeValue" in following
        )
        // 掩码占位写回必须被拒绝。
        assertTrue(toolSource.contains("掩码/脱敏值，不能原样写回"))
    }

    @Test
    fun penaltyParsing_rejectsNonFinite() {
        val region = toolSource
            .substringAfter("private fun parsePenalty")
            .substringBefore("private suspend fun saveAutoBackup")
        assertTrue("parsePenalty 必须拒绝 NaN/Infinity", "isFinite()" in region)
    }

    @Test
    fun sensitiveSurfaces_requireStrongConfirmation() {
        listOf(
            "\"backup.\"", "\"plugins.\"",
            "\"floatingwindow.enabled\"", "\"superisland.enabled\"",
            "\"groupchat.defaultselection\"",
            // 第七轮补漏：超级岛/小狐狸非开关、实时通知、goal 预算。
            "\"floatingwindow.\"", "\"superisland.\"", "\"notifications.live\"",
            "\"general.goalmaxturns\"", "\"general.goalmaxtokens\"",
            // 方向敏感：关审批通知、开 goalProMode。
            "\"notifications.approval\"", "\"push.notifyonapproval\"",
            "\"general.goalpromode\"",
            // 开技能/开提供商强确认详情入口。
            "\"set_skill_enabled\"", "\"set_provider_enabled\"",
            // 执行后端/FTP/浏览器 UA/主题包槽位与结构化 CRUD 强确认。
            "\"execution.\"", "\"ftp.\"", "\"browser.\"", "\"themepack.\"",
            "\"save_prompt\"", "\"delete_prompt\"",
            "\"save_group_agent\"", "\"delete_group_agent\"",
            // 会话仓库绑定/删会话/切会话模型强确认。
            "\"set_session_repo\"", "\"delete_session\"", "\"set_session_model\"",
            // 实体类写操作强确认详情委托各 handler（IM/远程/容器/备份/
            // 记忆/技能与子代理定义/群聊/缓存/日志），不得降级普通确认。
            "\"save_im_bridge\"", "\"delete_im_bridge\"",
            "\"set_im_bridge_enabled\"", "\"save_remote_connection\"",
            "\"delete_remote_connection\"", "\"test_remote_connection\"",
            "\"save_container_profile\"", "\"delete_container_profile\"",
            "\"save_backup_target\"", "\"delete_backup_target\"",
            "\"save_memory\"", "\"delete_memory\"",
            "\"save_skill_definition\"", "\"delete_skill_definition\"",
            "\"save_subagent_definition\"", "\"delete_subagent_definition\"",
            "\"save_group_chat\"", "\"delete_group_chat\"",
            "\"clear_storage_cache\"", "\"clear_logs\"",
            "imRemoteActions.sensitiveDetail",
            "containerBackupActions.sensitiveDetail",
            "memoryDefinitionActions.sensitiveDetail",
            "groupStorageActions.sensitiveDetail"
        ).forEach { token ->
            assertTrue("敏感清单缺少 $token", token in toolSource)
        }
    }

    @Test
    fun strongConfirmation_inAppOnlyAndInstallPreview() {
        // 强确认只能 App 内批：详情生成失败不得降级普通确认。
        assertTrue(toolSource.contains("requiresInAppConfirmation = true"))
        assertTrue(toolSource.contains("敏感变更详情读取失败"))
        // install 审批先预览权限/来源，执行只消费暂存包。
        assertTrue(toolSource.contains("prepareInstallPreview"))
        assertTrue(toolSource.contains("approvedInstalls.remove"))
        // skill_scope 拼写错误不得静默按 global。
        assertTrue(toolSource.contains("skill_scope 不合法"))
        // 只读回显脱敏：list_providers baseUrl、快照 PII 掩码键。
        assertTrue(toolSource.contains("put(\"baseUrl\", displaySafeValue(provider.baseUrl"))
        assertTrue(toolSource.contains("val SNAPSHOT_MASKED_KEYS"))
        // 提供商并发负值与状态码静默丢弃已封堵。
        assertTrue(toolSource.contains("maxConcurrentRequests 必须在 0..256"))
        assertTrue(toolSource.contains("keySwitchStatusCodes 元素必须是"))
    }
}
