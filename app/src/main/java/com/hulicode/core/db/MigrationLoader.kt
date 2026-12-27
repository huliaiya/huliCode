package com.hulicode.core.db

import android.content.Context
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hulicode.core.util.FileLogger

class FileMigration(
    val version: Int,
    val scriptName: String,
    val sqlStatements: List<String>
) : Migration(version - 1, version) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 整段迁移包在事务里：任一条语句失败整体回滚，避免留半迁移状态。
        // Room 的 onUpgrade 本身已在事务中时不重复 begin/end，避免嵌套事务
        // 的 setTransactionSuccessful 语义互相干扰。
        val ownTransaction = !db.inTransaction()
        if (ownTransaction) db.beginTransaction()
        try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS migration_history (" +
                        "version INTEGER PRIMARY KEY, " +
                        "script_name TEXT, " +
                        "executed_at INTEGER)"
            )
            for (sql in sqlStatements) {
                db.execSQL(sql)
            }
            db.execSQL(
                // OR REPLACE：非正常降级（旧版 fallbackToDestructiveMigration 只 DROP Room 实体表、
                // 按旧 schema 重建并把 user_version 置回旧值，migration_history 不是实体表因而留存）
                // 会让同一版本被重放，普通 INSERT 撞 version 主键。记录以最后一次执行为准。
                "INSERT OR REPLACE INTO migration_history (version, script_name, executed_at) VALUES (?, ?, ?)",
                arrayOf<Any>(version, scriptName, System.currentTimeMillis())
            )
            if (ownTransaction) db.setTransactionSuccessful()
        } catch (t: Throwable) {
            FileLogger.e("MigrationLoader", "Migration failed: $scriptName", t)
            throw t
        } finally {
            if (ownTransaction) db.endTransaction()
        }
        FileLogger.i("MigrationLoader", "Applied migration: $scriptName")
    }
}

object MigrationLoader {
    fun loadMigrations(context: Context): Array<Migration> {
        val assetManager = context.assets
        val migrationsDir = "migrations"
        val files = runCatching { assetManager.list(migrationsDir) }.getOrNull() ?: emptyArray()
        
        val migrations = mutableListOf<FileMigration>()
        val seenVersions = mutableSetOf<Int>()

        // File format: {version}_{description}.sql, e.g., "7_add_workspace_path.sql"
        for (fileName in files) {
            if (!fileName.endsWith(".sql")) continue
            
            val versionStr = fileName.substringBefore('_')
            val version = versionStr.toIntOrNull() ?: continue
            if (version < 2) {
                FileLogger.w("MigrationLoader", "忽略非法迁移版本: $fileName")
                continue
            }
            if (!seenVersions.add(version)) {
                // 同版本重复文件会让 Room 迁移路径不确定，直接跳过后者并告警。
                FileLogger.w("MigrationLoader", "忽略重复迁移版本 $version: $fileName")
                continue
            }

            val sqlContent = runCatching {
                assetManager.open("$migrationsDir/$fileName").bufferedReader().use { it.readText() }
            }.getOrNull() ?: continue
            
            val statements = SqlScriptSplitter.split(sqlContent)
                .map { it.trim() }.filter { it.isNotEmpty() }
            if (statements.isEmpty()) {
                FileLogger.w("MigrationLoader", "迁移文件无有效语句: $fileName")
            }
            migrations.add(FileMigration(version, fileName, statements))
        }
        migrations.sortBy { it.version }
        // 编号缺口意味着 Room 找不到迁移路径会在启动时抛错；提前告警便于定位，
        // 真正兜底由 DatabaseOpenGuard 的隔离重建承担。
        val versions = migrations.map { it.version }
        if (versions.isNotEmpty()) {
            val missing = (versions.first()..versions.last()).filter { it !in seenVersions }
            if (missing.isNotEmpty()) {
                FileLogger.w("MigrationLoader", "迁移编号缺口: $missing")
            }
        }
        return migrations.toTypedArray()
    }
}
