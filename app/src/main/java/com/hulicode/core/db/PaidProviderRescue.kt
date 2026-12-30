package com.hulicode.core.db

import android.database.sqlite.SQLiteDatabase
import com.hulicode.core.util.FileLogger
import java.io.File

/**
 * 已发布迁移 73/74 的付费 Key 抢救快照。
 *
 * 73/74 已随 v1.22.3-rc.24/rc.25 发布、内容冻结（scripts/check_migrations.py
 * 已发布冻结校验，改文件会被 CI 拦下），但其第二条 UPDATE 会把 aiapi
 * 同址双通道里选中 huli-free 且填了付费 Key 的条目当免费条目驻留秘密
 * 清掉 Key/代理/脚本参数，75 号修正跑在它们之后也救不回已清掉的 Key。
 *
 * 补丁只能靠新增迁移：Room 打开数据库、73/74 执行之前，先把会被误清的
 * 付费行快照进 [RESCUE_TABLE]，76 号迁移在 73/74/75 之后按快照恢复并
 * 删表。已在 74/75 上的设备不快照（误清已发生、Key 无法找回，76 号
 * 对它们是空操作）；73 上的设备若已重新填 Key，快照同样保住它不被
 * 74 再清一次。旧登录 id（huli-gateway）与多 Key 覆盖地址指向旧网关
 * 的行是存量账号令牌清理对象，不抢救。
 */
object PaidProviderRescue {

    const val RESCUE_TABLE = "paid_provider_rescue"

    /** 快照列：73/74 第二条 UPDATE 会清掉或改写的付费行字段。 */
    private val textColumns = listOf(
        "apiKey", "apiKeys", "baseUrl", "balanceScriptPath", "scriptParams",
        "proxyHost", "proxyUsername", "proxyPassword"
    )
    private val intColumns = listOf("multiKeyEnabled", "proxyEnabled", "proxyPort")

    /**
     * 在 Room 触发迁移前调用。仅当库版本已知且不超过 73（73/74 尚未
     * 全部执行）时快照；失败只记日志不阻断打开——阻断会让升级整体
     * 无法进行，失败时退化为 75 号修正的原有口径。
     *
     * @return 快照到的付费行数，跳过或失败返回 0。
     */
    fun snapshotBeforeFrozenCleanup(dbFile: File, currentVersion: Int): Int {
        if (currentVersion !in 1..73 || !dbFile.isFile) return 0
        return runCatching {
            SQLiteDatabase.openDatabase(
                dbFile.path, null, SQLiteDatabase.OPEN_READWRITE
            ).use { db ->
                val columns = mutableSetOf<String>()
                db.rawQuery("PRAGMA table_info(`ai_providers`)", null).use { cursor ->
                    while (cursor.moveToNext()) columns += cursor.getString(1)
                }
                if ("id" !in columns) return@use 0

                // 老版本库可能还没有后加的列（apiKeys 46、scriptParams 53、
                // proxy 44 等），缺列用默认值字面量代替，不让快照整体失败。
                fun textExpr(column: String): String =
                    if (column in columns) "`$column`" else "''"
                fun intExpr(column: String): String =
                    if (column in columns) "`$column`" else "0"

                val selectColumns = buildList {
                    add("`id`")
                    textColumns.forEach { add(textExpr(it)) }
                    intColumns.forEach { add(intExpr(it)) }
                }.joinToString(", ")

                val apiKeys = textExpr("apiKeys")
                db.beginTransaction()
                try {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `$RESCUE_TABLE` (" +
                            "`id` TEXT PRIMARY KEY, " +
                            textColumns.joinToString(", ") { "`$it` TEXT NOT NULL DEFAULT ''" } +
                            ", " +
                            intColumns.joinToString(", ") { "`$it` INTEGER NOT NULL DEFAULT 0" } +
                            ")"
                    )
                    // 上次启动若在迁移前崩溃会留下旧快照，以本次为准整体刷新。
                    db.execSQL("DELETE FROM `$RESCUE_TABLE`")
                    db.execSQL(
                        "INSERT OR REPLACE INTO `$RESCUE_TABLE` " +
                            "(`id`, ${textColumns.joinToString(", ") { "`$it`" }}, " +
                            "${intColumns.joinToString(", ") { "`$it`" }}) " +
                            "SELECT $selectColumns FROM `ai_providers` WHERE " +
                            "`id` <> 'huli-gateway' " +
                            "AND (${textExpr("apiKey")} <> '' OR $apiKeys <> '') " +
                            "AND (${textExpr("defaultModel")} = 'huli-free' " +
                            "OR ${textExpr("selectedModel")} = 'huli-free') " +
                            "AND (" +
                            "lower(${textExpr("baseUrl")}) = 'https://aiapi.huliaiya.icu' " +
                            "OR lower(${textExpr("baseUrl")}) LIKE 'https://aiapi.huliaiya.icu/%' " +
                            "OR lower(${textExpr("baseUrl")}) LIKE 'https://aiapi.huliaiya.icu:%' " +
                            "OR lower(${textExpr("baseUrl")}) LIKE 'https://aiapi.huliaiya.icu?%' " +
                            "OR lower(${textExpr("baseUrl")}) LIKE 'https://aiapi.huliaiya.icu#%' " +
                            "OR lower(${textExpr("baseUrl")}) LIKE 'https://%@aiapi.huliaiya.icu%'" +
                            ") " +
                            // 多 Key 覆盖地址指向旧网关的是存量账号令牌，73/74 第一条
                            // UPDATE 的改写对象，不抢救。
                            "AND lower($apiKeys) NOT LIKE '%|https://gateway.huliaiya.icu%' " +
                            "AND lower($apiKeys) NOT LIKE '%|http://gateway.huliaiya.icu%' " +
                            "AND lower($apiKeys) NOT LIKE '%|https://%@gateway.huliaiya.icu%' " +
                            "AND lower($apiKeys) NOT LIKE '%|https://huli-gateway.huli-1ec.workers.dev%' " +
                            "AND lower($apiKeys) NOT LIKE '%|http://huli-gateway.huli-1ec.workers.dev%' " +
                            "AND lower($apiKeys) NOT LIKE '%|https://%@huli-gateway.huli-1ec.workers.dev%'"
                    )
                    val count = db.rawQuery(
                        "SELECT COUNT(*) FROM `$RESCUE_TABLE`", null
                    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
                    db.setTransactionSuccessful()
                    count
                } finally {
                    db.endTransaction()
                }
            }
        }.onSuccess { count ->
            if (count > 0) {
                FileLogger.i(
                    "PaidProviderRescue",
                    "迁移 73/74 前已快照 $count 条 aiapi 付费供应商，76 号迁移恢复"
                )
            }
        }.onFailure {
            FileLogger.w("PaidProviderRescue", "付费供应商快照失败，按 75 号口径继续迁移", it)
        }.getOrDefault(0)
    }
}
