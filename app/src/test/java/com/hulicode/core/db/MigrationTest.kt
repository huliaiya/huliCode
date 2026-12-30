package com.hulicode.core.db

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Room 官方迁移测试（Robolectric，JVM 上跑真实的 Android SQLite）。
 *
 * 本容器（Android 宿主上的 PRoot）JVM 加载不了 Robolectric 的 conscrypt native 库
 * （UnsatisfiedLinkError，java.library.path 指向 /data/app、/system 等 Android 路径），
 * 故用 [guardEnvironment] 在非标准 Linux 环境跳过——跳过不算失败；
 * CI（ubuntu x86_64）与普通开发机上真实执行。
 *
 * 历史版本（8~49、51、52）的 schema json 当年未导出（51/52 的 entity
 * 状态与迁移并不同步、无法事后如实重构，见 check_migrations.py 的
 * KNOWN_MISSING_SCHEMA_VERSIONS），[MigrationTestHelper] 覆盖不了
 * 以它们为起点的路径；历史路径的连续/无重复由 [MigrationFilesParseTest] 与
 * scripts/check_migrations.py 双向兜底。
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {

    private val dbName = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AgentDatabase::class.java
    )

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    companion object {
        @JvmStatic
        @BeforeClass
        fun guardEnvironment() {
            val androidContainer = File("/system").exists() ||
                System.getProperty("java.library.path")?.contains("/data/app") == true
            assumeTrue("Robolectric 仅支持标准 Linux/CI 环境（当前为 Android PRoot 容器，会 UnsatisfiedLinkError）", !androidContainer)
        }
    }

    @Test
    fun open_current_schema_passes_identity_check() {
        helper.createDatabase(dbName, AgentDatabase.SCHEMA_VERSION).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        // 打开即触发 Room 的 identity/schema 校验，entity 与迁移产物不符会抛异常
        db.openHelper.writableDatabase
        db.close()
    }

    /**
     * 非正常降级会留下「user_version 落后于 migration_history」的库：旧版的
     * fallbackToDestructiveMigration 只 DROP Room 实体表再按旧 schema 重建（migration_history
     * 不在实体表之列因而保留），并把 user_version 置回旧值。升级时 Room 会把整条迁移链重放，
     * 历史表写入必须幂等，否则抛 SQLiteConstraintException:
     * UNIQUE constraint failed: migration_history.version。
     */
    @Test
    fun replaying_migrations_with_prerecorded_history_rows() {
        helper.createDatabase(dbName, 50).apply {
            execSQL(
                "CREATE TABLE IF NOT EXISTS migration_history (" +
                        "version INTEGER PRIMARY KEY, script_name TEXT, executed_at INTEGER)"
            )
            for (version in 51..AgentDatabase.SCHEMA_VERSION) {
                execSQL(
                    "INSERT INTO migration_history (version, script_name, executed_at) " +
                            "VALUES ($version, 'prerecorded', 0)"
                )
            }
        }.close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        val columns = mutableSetOf<String>()
        db.openHelper.writableDatabase
            .query("PRAGMA table_info(`ai_providers`)")
            .use { cursor -> while (cursor.moveToNext()) columns += cursor.getString(1) }
        db.close()

        assertTrue(
            "重放迁移应补回 53/54 加入的两列，实际列：$columns",
            columns.containsAll(listOf("scriptParams", "customHeaders"))
        )
    }

    /**
     * 未来新增迁移（51+）时把 @AutoMigration/新迁移加进来后在此补升级用例：
     * createDatabase(50) → 跑迁移数组 → 断言新列/新表存在。
     */
    @Test
    fun migrate_66_to_67_addsFastModeDefaultingOff() {
        helper.createDatabase(dbName, 66).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        var fastModeDefault: String? = null
        db.openHelper.writableDatabase
            .query("PRAGMA table_info(`chat_sessions`)")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == "fastMode") fastModeDefault = cursor.getString(4)
                }
            }
        db.close()

        assertEquals("迁移 67 应新增默认关闭的 fastMode 列", "0", fastModeDefault)
    }

    @Test
    fun migrate_58_to_59_adds_backup_targets() {
        helper.createDatabase(dbName, 58).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        val tables = mutableSetOf<String>()
        db.openHelper.writableDatabase
            .query("SELECT name FROM sqlite_master WHERE type='table'")
            .use { cursor -> while (cursor.moveToNext()) tables += cursor.getString(0) }
        db.close()

        assertTrue(
            "迁移 59 应新增 backup_targets 表，实际表：$tables",
            tables.contains("backup_targets")
        )
    }

    @Test
    fun migrate_70_to_71_addsSessionRepoColumnsDefaultNull() {
        helper.createDatabase(dbName, 70).close()

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        val columns = mutableMapOf<String, String?>()
        db.openHelper.writableDatabase
            .query("PRAGMA table_info(`chat_sessions`)")
            .use { cursor ->
                while (cursor.moveToNext()) columns[cursor.getString(1)] = cursor.getString(4)
            }
        // 旧版会话（无 repoPath）迁移后保持 NULL（未绑定），由用户重新选择；不会让所有会话共享一个全局仓库。
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO chat_sessions (id, title, createdAt, updatedAt, workspacePath, mode, reasoningEffort, fastMode, totalInputTokens, totalOutputTokens, lastInputTokens, isPinned, goalTurnCount, goalStartInputTokens, goalStartOutputTokens) " +
                "VALUES ('legacy-1', 'legacy', 1, 1, '/tmp/ws', 'BUILD', 'MEDIUM', 0, 0, 0, 0, 0, 0, 0, 0)"
        )
        var repoPath: String? = "sentinel"
        db.openHelper.writableDatabase
            .query("SELECT repoPath FROM chat_sessions WHERE id = 'legacy-1'")
            .use { cursor -> if (cursor.moveToFirst()) repoPath = cursor.getString(0) }
        db.close()

        assertTrue("迁移 71 应新增 repoPath 列", columns.containsKey("repoPath"))
        assertTrue("迁移 71 应新增 repoOwnerSessionId 列", columns.containsKey("repoOwnerSessionId"))
        assertEquals(null, repoPath)
    }

    private fun insertProvider(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        id: String,
        baseUrl: String,
        apiKey: String,
        vendorProfileId: String?,
        customHeaders: String = "",
        model: String = "old-model"
    ) {
        db.execSQL(
            "INSERT INTO ai_providers (id, name, type, apiKey, multiKeyEnabled, apiKeys, " +
                "keyRotationStrategy, keyFailoverThreshold, keyCooldownMinutes, " +
                "keySwitchStatusCodes, maxConcurrentRequests, baseUrl, defaultModel, " +
                "models, selectedModel, isEnabled, useFullUrl, useResponseApi, " +
                "useResponseWebSocket, anthropicCacheBreakpoints, openaiChatCacheKey, " +
                "balanceScriptPath, balanceRefreshInterval, userAgent, customHeaders, " +
                "sortOrder, proxyEnabled, proxyType, proxyHost, proxyPort, " +
                "proxyUsername, proxyPassword, scriptParams, vendor_profile_id) VALUES (" +
                "'$id', 'old', 'OPENAI', '$apiKey', 0, '', 'SEQUENTIAL', 2, 5, '', 0, " +
                "'$baseUrl', '$model', '[\"$model\"]', '$model', 1, 0, 0, 0, 1, 0, " +
                "'', 5, '', '$customHeaders', 0, 0, 'HTTP', '', 0, '', '', '', " +
                (vendorProfileId?.let { "'$it'" } ?: "NULL") + ")"
        )
    }

    /**
     * 迁移 73：存量账号供应商（旧 id/旧网关主机且带令牌）改写为免费预设
     * 并清令牌；无令牌同名条目、已钉扎免费条目（用户后填的 Key）、
     * 仿冒主机一律不动。73/74 已发布冻结、第二条 UPDATE 会误清 aiapi
     * 付费条目，靠打开前 [PaidProviderRescue] 快照 + 76 号迁移恢复，
     * 本用例按 AgentModule 的真实顺序先快照再打开。
     */
    @Test
    fun migrate_72_to_73_rewritesLegacyGatewayProvidersWithTokenOnly() {
        helper.createDatabase(dbName, 72).apply {
            // 旧 id + 令牌：改写。
            insertProvider(this, "huli-gateway", "https://example.com", "enc-token", null)
            // 旧网关主机 + 鉴权头令牌：改写。
            insertProvider(
                this, "legacy-host", "https://gateway.huliaiya.icu/v1", "", null,
                customHeaders = "enc-headers"
            )
            // 旧 id 无令牌：不动。
            insertProvider(this, "huli-gateway-notoken", "https://gateway.huliaiya.icu", "", null)
            // 已钉扎免费条目 + 用户后填 Key：不动（不是旧账号令牌）。
            insertProvider(
                this, "pinned-free", "https://aiapi.huliaiya.icu", "enc-user-key", "hulicode"
            )
            // aiapi 同址付费条目选中 huli-free + 付费 Key：冻结的 73/74
            // 会误清，靠打开前快照 + 76 号恢复，否则更新后必须重新填。
            insertProvider(
                this, "paid-aiapi", "https://aiapi.huliaiya.icu", "enc-paid-key", "hulicode",
                model = "huli-free"
            )
            execSQL(
                "UPDATE ai_providers SET scriptParams = 'enc-script', proxyEnabled = 1, " +
                    "proxyHost = '127.0.0.1', proxyPort = 7890, " +
                    "proxyPassword = 'enc-proxy' WHERE id = 'paid-aiapi'"
            )
            // 无 Key 边角行：同址选中 huli-free、带脚本/代理/鉴权头，
            // 73/74/77 会清附带字段，靠边角快照 + 78 号恢复。
            insertProvider(
                this, "edge-no-key", "https://aiapi.huliaiya.icu", "", null,
                customHeaders = "enc-edge-headers", model = "huli-free"
            )
            execSQL(
                "UPDATE ai_providers SET scriptParams = 'enc-edge-script', proxyEnabled = 1, " +
                    "proxyHost = '127.0.0.1', proxyPort = 7891, userAgent = 'edge-ua', " +
                    "proxyPassword = 'enc-edge-proxy' WHERE id = 'edge-no-key'"
            )
            // 仿冒主机 + 令牌：不动。
            insertProvider(
                this, "lookalike", "https://gateway.huliaiya.icu.evil.com", "enc-token", null
            )
        }.close()

        // AgentModule 真实顺序：Room 打开（触发 73/74/75/76）前先快照付费行。
        val rescued = PaidProviderRescue.snapshotBeforeFrozenCleanup(
            context.getDatabasePath(dbName), currentVersion = 72
        )
        assertEquals("应快照到 1 条 aiapi 付费供应商", 1, rescued.paidRows)
        assertEquals("应快照到 1 条无 Key 边角行", 1, rescued.edgeRows)

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        val rows = mutableMapOf<String, Map<String, String?>>()
        db.openHelper.writableDatabase.query(
            "SELECT id, name, apiKey, baseUrl, defaultModel, models, selectedModel, " +
                "customHeaders, vendor_profile_id, maxConcurrentRequests, scriptParams, " +
                "proxyEnabled, proxyHost, proxyPort, proxyPassword, userAgent FROM ai_providers"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows[cursor.getString(0)] = mapOf(
                    "name" to cursor.getString(1),
                    "apiKey" to cursor.getString(2),
                    "baseUrl" to cursor.getString(3),
                    "defaultModel" to cursor.getString(4),
                    "models" to cursor.getString(5),
                    "selectedModel" to cursor.getString(6),
                    "customHeaders" to cursor.getString(7),
                    "vendor" to cursor.getString(8),
                    "maxConcurrent" to cursor.getInt(9).toString(),
                    "scriptParams" to cursor.getString(10),
                    "proxyEnabled" to cursor.getInt(11).toString(),
                    "proxyHost" to cursor.getString(12),
                    "proxyPort" to cursor.getInt(13).toString(),
                    "proxyPassword" to cursor.getString(14),
                    "userAgent" to cursor.getString(15)
                )
            }
        }
        val rescueTableLeft = db.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf<Any>(PaidProviderRescue.RESCUE_TABLE)
        ).use { cursor -> cursor.moveToFirst() }
        db.close()
        assertTrue("76 号迁移恢复后应删掉快照表", !rescueTableLeft)

        for (id in listOf("huli-gateway", "legacy-host")) {
            val row = rows.getValue(id)
            assertEquals("迁移 73 应改写 $id 为免费预设", "免费模型", row["name"])
            assertEquals("", row["apiKey"])
            assertEquals("https://aiapi.huliaiya.icu", row["baseUrl"])
            assertEquals("huli-free", row["defaultModel"])
            assertEquals("[\"huli-free\"]", row["models"])
            assertEquals("huli-free", row["selectedModel"])
            assertEquals("", row["customHeaders"])
            assertEquals("hulicode", row["vendor"])
            assertEquals("2", row["maxConcurrent"])
        }
        assertEquals("old", rows.getValue("huli-gateway-notoken")["name"])
        assertEquals("enc-user-key", rows.getValue("pinned-free")["apiKey"])
        // 付费行被冻结的 73/74 误清后由 76 号按快照恢复，档案转自定义。
        assertEquals("enc-paid-key", rows.getValue("paid-aiapi")["apiKey"])
        assertEquals("huli-free", rows.getValue("paid-aiapi")["selectedModel"])
        assertEquals("enc-script", rows.getValue("paid-aiapi")["scriptParams"])
        assertEquals("1", rows.getValue("paid-aiapi")["proxyEnabled"])
        assertEquals("127.0.0.1", rows.getValue("paid-aiapi")["proxyHost"])
        assertEquals("7890", rows.getValue("paid-aiapi")["proxyPort"])
        assertEquals("enc-proxy", rows.getValue("paid-aiapi")["proxyPassword"])
        assertEquals(null, rows.getValue("paid-aiapi")["vendor"])
        // 边角行附带字段由 78 号按快照恢复，档案保持原样（不转自定义/不钉扎）。
        assertEquals("", rows.getValue("edge-no-key")["apiKey"])
        assertEquals("enc-edge-script", rows.getValue("edge-no-key")["scriptParams"])
        assertEquals("enc-edge-headers", rows.getValue("edge-no-key")["customHeaders"])
        assertEquals("edge-ua", rows.getValue("edge-no-key")["userAgent"])
        assertEquals("1", rows.getValue("edge-no-key")["proxyEnabled"])
        assertEquals("7891", rows.getValue("edge-no-key")["proxyPort"])
        assertEquals("enc-edge-proxy", rows.getValue("edge-no-key")["proxyPassword"])
        assertEquals(null, rows.getValue("edge-no-key")["vendor"])
        assertEquals("old-model", rows.getValue("pinned-free")["defaultModel"])
        assertEquals("enc-token", rows.getValue("lookalike")["apiKey"])
        assertEquals(
            "https://gateway.huliaiya.icu.evil.com",
            rows.getValue("lookalike")["baseUrl"]
        )
    }

    /**
     * 起点在 73（73 已执行、74 未跑）：用户在 73 上重新填的付费 Key
     * 会被冻结的 74 第二条 UPDATE 再清一次，快照窗口含 73 必须保住。
     * 此前只有 72 起点用例，73 起点是真机未验的盲区。
     */
    @Test
    fun migrate_73_start_snapshotRescuesRefilledPaidKeyFromFrozen74() {
        helper.createDatabase(dbName, 73).apply {
            insertProvider(
                this, "paid-aiapi", "https://aiapi.huliaiya.icu", "enc-refilled-key",
                "hulicode", model = "huli-free"
            )
        }.close()

        val rescued = PaidProviderRescue.snapshotBeforeFrozenCleanup(
            context.getDatabasePath(dbName), currentVersion = 73
        )
        assertEquals("73 起点应快照到重新填的付费供应商", 1, rescued.paidRows)

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        var apiKey: String? = null
        var vendor: String? = "sentinel"
        db.openHelper.writableDatabase.query(
            "SELECT apiKey, vendor_profile_id FROM ai_providers WHERE id = 'paid-aiapi'"
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                apiKey = cursor.getString(0)
                vendor = cursor.getString(1)
            }
        }
        db.close()
        assertEquals("76 号应恢复 73 起点快照的付费 Key", "enc-refilled-key", apiKey)
        assertEquals(null, vendor)
    }

    /**
     * 起点在 74（误清已发生）：不快照、76 号空操作，被清的 Key
     * 救不回——本用例把这一不可逆后果钉死，防止误以为 76 能救
     * 已在 74/75 的设备。恢复只能靠升级前备份文件人工找回。
     */
    @Test
    fun migrate_74_start_alreadyClearedKeyIsNotRescued() {
        helper.createDatabase(dbName, 74).apply {
            insertProvider(
                this, "paid-aiapi", "https://aiapi.huliaiya.icu", "",
                "hulicode", model = "huli-free"
            )
        }.close()

        val rescued = PaidProviderRescue.snapshotBeforeFrozenCleanup(
            context.getDatabasePath(dbName), currentVersion = 74
        )
        assertEquals(
            "74 起点误清已发生，不应快照",
            PaidProviderRescue.SnapshotOutcome.NOT_NEEDED, rescued.outcome
        )

        val db = Room.databaseBuilder(context, AgentDatabase::class.java, dbName)
            .addMigrations(*MigrationLoader.loadMigrations(context))
            .build()
        var apiKey: String? = "sentinel"
        db.openHelper.writableDatabase.query(
            "SELECT apiKey FROM ai_providers WHERE id = 'paid-aiapi'"
        ).use { cursor -> if (cursor.moveToFirst()) apiKey = cursor.getString(0) }
        val rescueTableLeft = db.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf<Any>(PaidProviderRescue.RESCUE_TABLE)
        ).use { cursor -> cursor.moveToFirst() }
        db.close()
        assertEquals("", apiKey)
        assertTrue("76 号空操作后不应留快照表", !rescueTableLeft)
    }

    /** fail-closed 判定：快照失败/版本未知阻断迁移，已越过 73 不阻断。 */
    @Test
    fun paidRescueSnapshotFailureBlocksMigrationFailClosed() {
        val failed = PaidProviderRescue.SnapshotResult(
            PaidProviderRescue.SnapshotOutcome.FAILED
        )
        val ok = PaidProviderRescue.SnapshotResult(
            PaidProviderRescue.SnapshotOutcome.SNAPSHOT_OK, paidRows = 1
        )
        assertTrue(PaidProviderRescue.shouldBlockMigration(72, failed))
        assertTrue(PaidProviderRescue.shouldBlockMigration(73, failed))
        // 版本读不出（=0）不能假设已越过误清窗口，同样阻断。
        assertTrue(PaidProviderRescue.shouldBlockMigration(0, failed))
        assertTrue(!PaidProviderRescue.shouldBlockMigration(72, ok))
        // 已在 74+ 误清已发生、救不回，不阻断正常打开。
        assertTrue(!PaidProviderRescue.shouldBlockMigration(74, failed))
        assertTrue(!PaidProviderRescue.shouldBlockMigration(75, failed))
    }
}
