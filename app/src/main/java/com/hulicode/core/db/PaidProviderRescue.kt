package com.hulicode.core.db

import android.database.sqlite.SQLiteDatabase
import com.hulicode.core.util.FileLogger
import java.io.File

/**
 * 已发布迁移 73/74 的付费 Key 抢救快照（fail-closed）。
 *
 * 73/74 已随 v1.22.3-rc.24/rc.25 发布、内容冻结（scripts/check_migrations.py
 * 已发布冻结校验，改文件会被 CI 拦下），但其第二条 UPDATE 会把 aiapi
 * 同址双通道里选中 huli-free 且填了付费 Key 的条目当免费条目驻留秘密
 * 清掉 Key/代理/脚本参数，75 号修正跑在它们之后也救不回已清掉的 Key。
 *
 * 补丁只能靠新增迁移：Room 打开数据库、73/74 执行之前，先把会被误清的
 * 付费行快照进 [RESCUE_TABLE]，76 号迁移在 73/74/75 之后按快照恢复并
 * 删表。无 Key 但带附带字段（脚本参数/代理/鉴权头等）的同址免费行
 * 同样会被 73/74/77 清掉附带字段，快照进 [EDGE_RESCUE_TABLE]，由
 * 78 号迁移恢复（76 号已发布冻结、且会把档案转自定义，不适合恢复
 * 无 Key 行）。已在 74/75 上的设备不快照（误清已发生、Key 无法找回，
 * 76/78 号对它们是空操作）；73 上的设备若已重新填 Key，快照同样
 * 保住它不被 74 再清一次。旧登录 id（huli-gateway）与多 Key 覆盖
 * 地址指向旧网关的行是存量账号令牌清理对象，不抢救。
 *
 * fail-closed：快照失败或库版本读不出（=0）时绝不直接放行迁移——
 * 无快照跑 73/74 等于眼睁睁清掉付费 Key。调用方必须看
 * [SnapshotResult] 并按 [decide] 处理。但 fail-closed 不能变成永久
 * 卡死：库已确定性损坏（malformed/表缺失等）时迁移本就跑不了，
 * 隔离原库（改名保留）后空库重建，数据在隔离文件与升级前备份里；
 * 其他失败（锁/磁盘/未知）先阻断重试，连续失败达
 * [MAX_SNAPSHOT_ATTEMPTS] 次后降级——升级前备份完整时跳过救援
 * 继续迁移（付费 Key 仍在备份文件里可人工找回），备份不完整时
 * 同样隔离保留原库重建。任何路径都不删原库、不无备份清 Key。
 */
object PaidProviderRescue {

    const val RESCUE_TABLE = "paid_provider_rescue"
    const val EDGE_RESCUE_TABLE = "paid_provider_rescue_edge"

    enum class SnapshotOutcome { NOT_NEEDED, SNAPSHOT_OK, FAILED }

    /** 快照失败分类：确定性损坏与可重试的其他失败走不同降级路径。 */
    enum class FailureKind { NONE, CORRUPT, OTHER }

    data class SnapshotResult(
        val outcome: SnapshotOutcome,
        val paidRows: Int = 0,
        val edgeRows: Int = 0,
        val failureKind: FailureKind = FailureKind.NONE
    )

    /** 调用方对快照结果的处置。 */
    enum class Decision {
        /** 正常打开（快照成功/不需要/已越过误清窗口）。 */
        PROCEED,

        /** 阻断本次打开、原库未动，下次启动重试快照。 */
        BLOCK_RETRY,

        /** 库已损坏或降级无备份：隔离原库保留后空库重建，不跑迁移。 */
        QUARANTINE_REBUILD,

        /** 重试达上限且升级前备份完整：跳过救援继续迁移，Key 在备份里。 */
        SKIP_RESCUE_DEGRADED
    }

    /** 非损坏类快照失败的阻断重试上限，达上限后降级不再永久卡死。 */
    const val MAX_SNAPSHOT_ATTEMPTS = 5

    /**
     * 快照结果处置：版本不超过 73（73/74 尚未全部执行）或版本未知
     * （<=0，读不出就不能假设已越过误清窗口）且快照失败时才需要
     * 处置；已在 74+ 的设备误清已发生、快照与否都救不回，正常打开。
     * [failedAttempts] 为含本次在内的连续失败次数（持久化计数），
     * [preUpgradeBackupComplete] 为升级前备份是否完整落盘。
     */
    fun decide(
        currentVersion: Int,
        result: SnapshotResult,
        failedAttempts: Int = 0,
        preUpgradeBackupComplete: Boolean = false
    ): Decision {
        if (result.outcome != SnapshotOutcome.FAILED || currentVersion >= 74) {
            return Decision.PROCEED
        }
        // 确定性损坏：迁移 UPDATE 同样会撞上损坏，跑迁移只会失败；
        // 隔离保留原库重建，绝不让损坏库每启动都卡在救援阻断上。
        if (result.failureKind == FailureKind.CORRUPT) {
            return Decision.QUARANTINE_REBUILD
        }
        if (failedAttempts >= MAX_SNAPSHOT_ATTEMPTS) {
            return if (preUpgradeBackupComplete) {
                Decision.SKIP_RESCUE_DEGRADED
            } else {
                Decision.QUARANTINE_REBUILD
            }
        }
        return Decision.BLOCK_RETRY
    }

    /** 是否阻断本次打开等待重试（[decide] 的 BLOCK_RETRY 分支）。 */
    fun shouldBlockMigration(
        currentVersion: Int,
        result: SnapshotResult,
        failedAttempts: Int = 0,
        preUpgradeBackupComplete: Boolean = false
    ): Boolean = decide(
        currentVersion, result, failedAttempts, preUpgradeBackupComplete
    ) == Decision.BLOCK_RETRY

    /**
     * 按异常链分类快照失败：malformed/不是数据库/表列缺失/完整性
     * 失败等确定性损坏归 [FailureKind.CORRUPT]；锁、磁盘满、IO、
     * 行数不一致等归 [FailureKind.OTHER] 先重试。
     */
    fun classifyFailure(t: Throwable): FailureKind {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 6) {
            val name = current.javaClass.name
            val message = current.message?.lowercase().orEmpty()
            if (name.contains("SQLiteDatabaseCorruptException") ||
                CORRUPT_MESSAGES.any { message.contains(it) }
            ) {
                return FailureKind.CORRUPT
            }
            current = current.cause
            depth++
        }
        return FailureKind.OTHER
    }

    private val CORRUPT_MESSAGES = listOf(
        "database disk image is malformed", "file is not a database",
        "file is encrypted or is not a database", "no such table",
        "no such column", "has no column", "integrity check failed",
        "database is corrupted", "corrupt database",
        "ai_providers 表或 id 列缺失"
    )

    private fun attemptsFile(dbFile: File): File =
        File(dbFile.parentFile, dbFile.name + ".rescue-attempts")

    /**
     * 记录一次快照失败并返回含本次的连续失败次数（跨启动持久化，
     * 按库版本计：版本变化或成功后清零）。计数文件写不进去时仍
     * 返回本次计数，阻断路径不因此放行。
     */
    fun recordFailedAttempt(dbFile: File, currentVersion: Int): Int {
        val file = attemptsFile(dbFile)
        val prior = runCatching {
            val parts = file.readText().trim().split(":")
            if (parts.getOrNull(1)?.toIntOrNull() == currentVersion) {
                parts.getOrNull(0)?.toIntOrNull() ?: 0
            } else {
                0
            }
        }.getOrDefault(0)
        val count = prior + 1
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText("$count:$currentVersion")
        }
        return count
    }

    /** 快照成功/不需要/已降级处置后清除失败计数。 */
    fun clearFailedAttempts(dbFile: File) {
        runCatching { attemptsFile(dbFile).delete() }
    }

    /** 快照列：73/74 第二条 UPDATE 会清掉或改写的付费行字段。 */
    private val textColumns = listOf(
        "apiKey", "apiKeys", "baseUrl", "balanceScriptPath", "scriptParams",
        "proxyHost", "proxyUsername", "proxyPassword"
    )
    private val intColumns = listOf("multiKeyEnabled", "proxyEnabled", "proxyPort")

    /** 无 Key 行附带字段：73/74 清脚本/代理/地址，77 清鉴权头/UA，档案会被改写。 */
    private val edgeTextColumns = listOf(
        "baseUrl", "balanceScriptPath", "scriptParams",
        "proxyHost", "proxyUsername", "proxyPassword",
        "customHeaders", "userAgent"
    )
    private val edgeIntColumns = listOf("multiKeyEnabled", "proxyEnabled", "proxyPort")

    /**
     * 在 Room 触发迁移前调用。版本已知且已越过 73（>=74）时不需要
     * 快照；版本 <=73 或未知（<=0）时先快照，失败返回
     * [SnapshotOutcome.FAILED] 并带 [FailureKind]，调用方按 [decide]
     * 阻断重试/隔离重建/降级跳过，绝不无备份无快照清付费 Key，
     * 也不因救援失败永久卡死启动。版本未知时以库内实际
     * user_version 为准：实际已 >=74 的库不写救援表、不阻断。
     */
    fun snapshotBeforeFrozenCleanup(dbFile: File, currentVersion: Int): SnapshotResult {
        if (currentVersion >= 74) return SnapshotResult(SnapshotOutcome.NOT_NEEDED)
        if (!dbFile.isFile) {
            // 版本已知却没有库文件是状态不一致，按失败阻断；版本未知且
            // 无文件是全新安装，没有存量 Key 可清，放行建库。
            return if (currentVersion in 1..73) {
                SnapshotResult(SnapshotOutcome.FAILED, failureKind = FailureKind.OTHER)
            } else {
                SnapshotResult(SnapshotOutcome.NOT_NEEDED)
            }
        }
        var failureKind = FailureKind.OTHER
        return runCatching {
            SQLiteDatabase.openDatabase(
                dbFile.path, null, SQLiteDatabase.OPEN_READWRITE
            ).use { db ->
                // 版本未知（调用方只读打开失败读成 0）时以库内实际
                // 版本为准：实际已越过误清窗口的库不需要快照，
                // 更不能因救援表写入失败阻断一个新版库的正常打开。
                val actualVersion = runCatching { db.version }.getOrDefault(0)
                if (actualVersion >= 74) {
                    return@use SnapshotResult(SnapshotOutcome.NOT_NEEDED)
                }
                val columns = mutableSetOf<String>()
                db.rawQuery("PRAGMA table_info(`ai_providers`)", null).use { cursor ->
                    while (cursor.moveToNext()) columns += cursor.getString(1)
                }
                // ai_providers 自初版即存在；表/主键列缺失说明库状态异常，
                // 不能假设没有付费行，按失败 fail-closed 阻断迁移。
                check("id" in columns) { "ai_providers 表或 id 列缺失，无法确认付费行" }

                // 老版本库可能还没有后加的列（apiKeys 46、scriptParams 53、
                // proxy 44 等），缺列用默认值字面量代替，不让快照整体失败。
                fun textExpr(column: String): String =
                    if (column in columns) "`$column`" else "''"
                fun intExpr(column: String): String =
                    if (column in columns) "`$column`" else "0"

                val apiKey = textExpr("apiKey")
                val apiKeys = textExpr("apiKeys")
                val baseUrl = textExpr("baseUrl")
                val aiapiHost = "(" +
                    "lower($baseUrl) = 'https://aiapi.huliaiya.icu' " +
                    "OR lower($baseUrl) LIKE 'https://aiapi.huliaiya.icu/%' " +
                    "OR lower($baseUrl) LIKE 'https://aiapi.huliaiya.icu:%' " +
                    "OR lower($baseUrl) LIKE 'https://aiapi.huliaiya.icu?%' " +
                    "OR lower($baseUrl) LIKE 'https://aiapi.huliaiya.icu#%' " +
                    "OR lower($baseUrl) LIKE 'https://%@aiapi.huliaiya.icu%'" +
                    ")"
                val freeModel = "(${textExpr("defaultModel")} = 'huli-free' " +
                    "OR ${textExpr("selectedModel")} = 'huli-free')"
                // 多 Key 覆盖地址指向旧网关的是存量账号令牌，73/74 第一条
                // UPDATE 的改写对象，不抢救。
                val notLegacyGateway = "lower($apiKeys) NOT LIKE '%|https://gateway.huliaiya.icu%' " +
                    "AND lower($apiKeys) NOT LIKE '%|http://gateway.huliaiya.icu%' " +
                    "AND lower($apiKeys) NOT LIKE '%|https://%@gateway.huliaiya.icu%' " +
                    "AND lower($apiKeys) NOT LIKE '%|https://huli-gateway.huli-1ec.workers.dev%' " +
                    "AND lower($apiKeys) NOT LIKE '%|http://huli-gateway.huli-1ec.workers.dev%' " +
                    "AND lower($apiKeys) NOT LIKE '%|https://%@huli-gateway.huli-1ec.workers.dev%'"
                val paidWhere = "`id` <> 'huli-gateway' " +
                    "AND ($apiKey <> '' OR $apiKeys <> '') " +
                    "AND $freeModel AND $aiapiHost AND $notLegacyGateway"
                // 无 Key 边角行：附带字段任一非默认就会被 73/74/77 清掉。
                val edgeWhere = "`id` <> 'huli-gateway' " +
                    "AND $apiKey = '' AND $apiKeys = '' " +
                    "AND $freeModel AND $aiapiHost AND (" +
                    "${textExpr("scriptParams")} <> '' " +
                    "OR ${textExpr("balanceScriptPath")} <> '' " +
                    "OR ${intExpr("multiKeyEnabled")} <> 0 " +
                    "OR ${intExpr("proxyEnabled")} <> 0 " +
                    "OR ${textExpr("proxyHost")} <> '' " +
                    "OR ${intExpr("proxyPort")} <> 0 " +
                    "OR ${textExpr("proxyUsername")} <> '' " +
                    "OR ${textExpr("proxyPassword")} <> '' " +
                    "OR ${textExpr("customHeaders")} <> '' " +
                    "OR ${textExpr("userAgent")} <> '' " +
                    "OR lower($baseUrl) <> 'https://aiapi.huliaiya.icu'" +
                    ")"

                fun countWhere(where: String): Int = db.rawQuery(
                    "SELECT COUNT(*) FROM `ai_providers` WHERE $where", null
                ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

                fun selectColumns(
                    texts: List<String>,
                    ints: List<String>,
                    vendor: Boolean
                ): String = buildList {
                    add("`id`")
                    texts.forEach { add(textExpr(it)) }
                    ints.forEach { add(intExpr(it)) }
                    if (vendor) {
                        add(if ("vendor_profile_id" in columns) "`vendor_profile_id`" else "NULL")
                    }
                }.joinToString(", ")

                db.beginTransaction()
                try {
                    val paidExpected = countWhere(paidWhere)
                    val edgeExpected = countWhere(edgeWhere)
                    // 救援表是本机制的暂存表：上次崩溃/旧版残留的同名表
                    // 若列结构不符，CREATE IF NOT EXISTS 会留着坏表让
                    // 后续 INSERT 每启动都失败、永久阻断。结构不符直接
                    // 丢弃重建（表内只是上次未完成的快照副本，原行还在
                    // ai_providers 里，本次重新快照）。
                    fun ensureRescueTable(
                        name: String,
                        expectedColumns: List<String>,
                        createSql: String
                    ) {
                        val existing = mutableListOf<String>()
                        db.rawQuery("PRAGMA table_info(`$name`)", null).use { cursor ->
                            while (cursor.moveToNext()) existing += cursor.getString(1)
                        }
                        if (existing.isNotEmpty() && existing != expectedColumns) {
                            db.execSQL("DROP TABLE IF EXISTS `$name`")
                        }
                        db.execSQL(createSql)
                    }
                    ensureRescueTable(
                        RESCUE_TABLE,
                        listOf("id") + textColumns + intColumns,
                        "CREATE TABLE IF NOT EXISTS `$RESCUE_TABLE` (" +
                            "`id` TEXT PRIMARY KEY, " +
                            textColumns.joinToString(", ") { "`$it` TEXT NOT NULL DEFAULT ''" } +
                            ", " +
                            intColumns.joinToString(", ") { "`$it` INTEGER NOT NULL DEFAULT 0" } +
                            ")"
                    )
                    ensureRescueTable(
                        EDGE_RESCUE_TABLE,
                        listOf("id") + edgeTextColumns + edgeIntColumns +
                            listOf("vendor_profile_id"),
                        "CREATE TABLE IF NOT EXISTS `$EDGE_RESCUE_TABLE` (" +
                            "`id` TEXT PRIMARY KEY, " +
                            edgeTextColumns.joinToString(", ") { "`$it` TEXT NOT NULL DEFAULT ''" } +
                            ", " +
                            edgeIntColumns.joinToString(", ") { "`$it` INTEGER NOT NULL DEFAULT 0" } +
                            ", `vendor_profile_id` TEXT" +
                            ")"
                    )
                    // 上次启动若在迁移前崩溃会留下旧快照，以本次为准整体刷新。
                    db.execSQL("DELETE FROM `$RESCUE_TABLE`")
                    db.execSQL("DELETE FROM `$EDGE_RESCUE_TABLE`")
                    db.execSQL(
                        "INSERT OR REPLACE INTO `$RESCUE_TABLE` " +
                            "(`id`, ${textColumns.joinToString(", ") { "`$it`" }}, " +
                            "${intColumns.joinToString(", ") { "`$it`" }}) " +
                            "SELECT ${selectColumns(textColumns, intColumns, vendor = false)} " +
                            "FROM `ai_providers` WHERE $paidWhere"
                    )
                    db.execSQL(
                        "INSERT OR REPLACE INTO `$EDGE_RESCUE_TABLE` " +
                            "(`id`, ${edgeTextColumns.joinToString(", ") { "`$it`" }}, " +
                            "${edgeIntColumns.joinToString(", ") { "`$it`" }}, `vendor_profile_id`) " +
                            "SELECT ${selectColumns(edgeTextColumns, edgeIntColumns, vendor = true)} " +
                            "FROM `ai_providers` WHERE $edgeWhere"
                    )
                    val paidCount = db.rawQuery(
                        "SELECT COUNT(*) FROM `$RESCUE_TABLE`", null
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
                    val edgeCount = db.rawQuery(
                        "SELECT COUNT(*) FROM `$EDGE_RESCUE_TABLE`", null
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
                    // 快照行数与候选行数对不上即视为快照不可信：回滚并
                    // fail-closed 阻断迁移，不放行无完整快照的误清。
                    check(paidCount == paidExpected && edgeCount == edgeExpected) {
                        "付费快照行数不一致 paid=$paidCount/$paidExpected edge=$edgeCount/$edgeExpected"
                    }
                    db.setTransactionSuccessful()
                    SnapshotResult(SnapshotOutcome.SNAPSHOT_OK, paidCount, edgeCount)
                } finally {
                    db.endTransaction()
                }
            }
        }.onSuccess { result ->
            if (result.paidRows > 0 || result.edgeRows > 0) {
                FileLogger.i(
                    "PaidProviderRescue",
                    "迁移 73/74 前已快照 ${result.paidRows} 条 aiapi 付费供应商、" +
                        "${result.edgeRows} 条无 Key 附带字段行，76/78 号迁移恢复"
                )
            }
        }.onFailure {
            failureKind = classifyFailure(it)
            FileLogger.w(
                "PaidProviderRescue",
                "付费供应商快照失败（$failureKind），按 decide 处置", it
            )
        }.getOrDefault(
            SnapshotResult(SnapshotOutcome.FAILED, failureKind = failureKind)
        )
    }
}
