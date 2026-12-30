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
 * fail-closed：快照失败或库版本读不出（=0）时绝不放行迁移——无快照
 * 跑 73/74 等于眼睁睁清掉付费 Key。调用方必须看 [SnapshotResult]，
 * [shouldBlockMigration] 为真时阻断打开（原库未动），下次启动重试
 * 快照；宁可暂时进不去，也不无快照清 Key。
 */
object PaidProviderRescue {

    const val RESCUE_TABLE = "paid_provider_rescue"
    const val EDGE_RESCUE_TABLE = "paid_provider_rescue_edge"

    enum class SnapshotOutcome { NOT_NEEDED, SNAPSHOT_OK, FAILED }

    data class SnapshotResult(
        val outcome: SnapshotOutcome,
        val paidRows: Int = 0,
        val edgeRows: Int = 0
    )

    /**
     * 是否必须阻断迁移：版本不超过 73（73/74 尚未全部执行）或版本
     * 未知（<=0，读不出就不能假设已越过误清窗口）且快照失败时阻断。
     * 已在 74+ 的设备误清已发生、快照与否都救不回，不阻断正常打开。
     */
    fun shouldBlockMigration(currentVersion: Int, result: SnapshotResult): Boolean =
        result.outcome == SnapshotOutcome.FAILED && currentVersion <= 73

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
     * 快照；版本 <=73 或未知（<=0）时必须快照成功才可放行迁移，
     * 失败返回 [SnapshotOutcome.FAILED] 由调用方阻断打开、下次启动
     * 重试，绝不无快照清付费 Key。
     */
    fun snapshotBeforeFrozenCleanup(dbFile: File, currentVersion: Int): SnapshotResult {
        if (currentVersion >= 74) return SnapshotResult(SnapshotOutcome.NOT_NEEDED)
        if (!dbFile.isFile) {
            // 版本已知却没有库文件是状态不一致，按失败阻断；版本未知且
            // 无文件是全新安装，没有存量 Key 可清，放行建库。
            return if (currentVersion in 1..73) {
                SnapshotResult(SnapshotOutcome.FAILED)
            } else {
                SnapshotResult(SnapshotOutcome.NOT_NEEDED)
            }
        }
        return runCatching {
            SQLiteDatabase.openDatabase(
                dbFile.path, null, SQLiteDatabase.OPEN_READWRITE
            ).use { db ->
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
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `$RESCUE_TABLE` (" +
                            "`id` TEXT PRIMARY KEY, " +
                            textColumns.joinToString(", ") { "`$it` TEXT NOT NULL DEFAULT ''" } +
                            ", " +
                            intColumns.joinToString(", ") { "`$it` INTEGER NOT NULL DEFAULT 0" } +
                            ")"
                    )
                    db.execSQL(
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
            FileLogger.w("PaidProviderRescue", "付费供应商快照失败，阻断迁移下次启动重试", it)
        }.getOrDefault(SnapshotResult(SnapshotOutcome.FAILED))
    }
}
