package com.hulicode.core.db

import com.hulicode.core.util.FileLogger
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 数据库打开/迁移失败的防崩溃循环守卫（审查 P0-12 + 二轮审查）。
 *
 * 策略：
 * 1. 升级前把现有库复制一份版本化备份，迁移出问题可人工找回。备份必须原子：
 *    先写临时文件并 fsync、全部就绪后才 rename 到正式名并落完成标记；
 *    中途崩溃留下的半成品不会被误认成完整备份而跳过重备。`-shm` 是可重建的
 *    共享内存索引，复制旧 `-shm` 反而可能与 `-wal` 不一致，一律不复制。
 * 2. 打开失败先分类：磁盘满/锁/IO 等**瞬时错误绝不隔离重建**（那会把好端端
 *    的数据变成空库），只有限重试后上抛，等环境恢复下次启动自愈；
 *    只有损坏/迁移路径缺失/schema 不匹配等确定性错误才隔离原库（改名保留，
 *    不删除）后以空库重建，至少能进 App。
 * 3. 重建本身再失败时清理本次新建的半成品空库并上抛，不让每次启动都多
 *    隔离一份、也不在坏文件上反复崩循环；隔离文件保留上限，超限删最旧。
 */
object DatabaseOpenGuard {
    private const val TAG = "DatabaseOpenGuard"
    private val SIDECARS = listOf("", "-wal", "-journal")
    private const val MAX_QUARANTINED = 3

    /** 打开失败分类：瞬时错误只重试/上抛，确定性损坏才允许隔离重建。 */
    enum class OpenFailure { TRANSIENT, DETERMINISTIC }

    /**
     * 按异常类型与文案分类。瞬时类（磁盘满、数据库锁、IO、只读、内存不足、
     * 中断）换个时机可能自愈，隔离重建等于主动丢数据；其余（损坏、迁移
     * 路径缺失、schema 校验失败等）每次启动都会以同样方式失败，才隔离。
     */
    fun classify(t: Throwable): OpenFailure {
        // 先扫整条因果链找确定性信号：迁移缺失/schema 不匹配/损坏即使内层
        // 包着 IOException（迁移读文件失败等），重试也不会自愈，按瞬时处理
        // 只会每启动崩一轮；反之取消/内存不足绝不能触发隔离丢数据。
        var current: Throwable? = t
        var depth = 0
        var sawTransient = false
        while (current != null && depth < 6) {
            val name = current.javaClass.name
            val message = current.message?.lowercase().orEmpty()
            if (name.endsWith("OutOfMemoryError") ||
                current is InterruptedException ||
                name.contains("CancellationException")
            ) {
                return OpenFailure.TRANSIENT
            }
            if (DETERMINISTIC_MESSAGES.any { message.contains(it) } ||
                (name.contains("SQLiteDatabaseCorruptException") &&
                    TRANSIENT_MESSAGES.none { message.contains(it) })
            ) {
                return OpenFailure.DETERMINISTIC
            }
            if (name.contains("SQLiteFullException") ||
                name.contains("SQLiteDatabaseLockedException") ||
                name.contains("SQLiteTableLockedException") ||
                name.contains("SQLiteCantOpenDatabaseException") ||
                name.contains("SQLiteDiskIOException") ||
                name.contains("SQLiteReadOnlyDatabaseException") ||
                current is java.io.IOException ||
                TRANSIENT_MESSAGES.any { message.contains(it) }
            ) {
                sawTransient = true
            }
            current = current.cause
            depth++
        }
        return if (sawTransient) OpenFailure.TRANSIENT else OpenFailure.DETERMINISTIC
    }

    private val DETERMINISTIC_MESSAGES = listOf(
        "migration from", "was required but not found", "no migration",
        "database disk image is malformed", "file is not a database",
        "file is encrypted or is not a database", "schema", "no such table",
        "no such column", "has no column", "integrity check failed",
        "database is corrupted", "corrupt database"
    )

    private val TRANSIENT_MESSAGES = listOf(
        "database is locked", "database table is locked", "disk i/o error",
        "database or disk is full", "no space left", "unable to open database file",
        "readonly database", "read-only database"
    )

    private fun completeMarker(backup: File) = File(backup.path + ".complete")

    /** 备份是否完整：正式文件与完成标记都在（标记最后落盘）。 */
    fun isBackupComplete(backup: File): Boolean = backup.isFile && completeMarker(backup).isFile

    /**
     * 升级/降级前备份；同一版本对只备一次。先复制到临时名并 fsync，
     * 主文件与 -wal 都就绪后逐个 rename，最后写完成标记——任何一步崩溃
     * 都不会留下「看起来完整」的半成品，下次启动会重备。
     * 调用方应先对库做 wal_checkpoint，使 -wal 内容并入主文件，减小
     * 主文件/-wal 两份拷贝之间的不一致窗口。
     */
    fun backupBeforeVersionChange(dbFile: File, fromVersion: Int, toVersion: Int) {
        if (!dbFile.isFile || fromVersion == toVersion || fromVersion <= 0) return
        val backup = File(dbFile.parentFile, "${dbFile.name}.bak-v$fromVersion-to-v$toVersion")
        if (isBackupComplete(backup)) return
        runCatching {
            val suffixes = SIDECARS.filter { File(dbFile.path + it).isFile }
            val temps = suffixes.map { suffix ->
                val source = File(dbFile.path + suffix)
                val temp = File(backup.path + suffix + ".tmp")
                copyAndSync(source, temp)
                suffix to temp
            }
            // 全部临时文件就绪后才发布：先 sidecar、后主文件、最后完成标记。
            temps.sortedByDescending { it.first.length }.forEach { (suffix, temp) ->
                moveAtomically(temp, File(backup.path + suffix))
            }
            // 清掉上次半成品备份遗留、本次不存在的 sidecar：旧 -wal 若留着，
            // 恢复时就会与本次新备份的主文件配对（旧 WAL 配新库）。
            SIDECARS.filter { it !in suffixes }.forEach { suffix ->
                runCatching { File(backup.path + suffix).delete() }
            }
            val markerTemp = File(completeMarker(backup).path + ".tmp")
            FileOutputStream(markerTemp).use { out ->
                out.write("v$fromVersion-to-v$toVersion".toByteArray())
                out.fd.sync()
            }
            moveAtomically(markerTemp, completeMarker(backup))
            FileLogger.i(TAG, "数据库版本 $fromVersion → $toVersion，已备份到 ${backup.name}")
        }.onFailure { FileLogger.w(TAG, "数据库升级前备份失败", it) }
    }

    private fun copyAndSync(source: File, target: File) {
        source.inputStream().use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output)
                output.flush()
                output.fd.sync()
            }
        }
        check(target.length() == source.length()) { "备份拷贝长度不一致: ${source.name}" }
    }

    private fun moveAtomically(temp: File, target: File) {
        runCatching {
            Files.move(
                temp.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
        }.getOrElse {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * 把打开失败的库文件隔离改名（保留数据），返回隔离后的主文件；无文件可隔离
     * 或主文件没能移走返回 null（此时调用方不得在原文件上重建）。
     * 时间戳后缀保证多次失败不互相覆盖；`-shm` 直接删除（可重建，留着与
     * 隔离的 `-wal` 配对反而可能不一致）。隔离份数封顶，超限删最旧。
     */
    fun quarantine(dbFile: File, timestampMs: Long = System.currentTimeMillis()): File? {
        val present = SIDECARS.filter { File(dbFile.path + it).exists() }
        val shm = File(dbFile.path + "-shm")
        if (present.isEmpty() && !shm.exists()) return null
        // 同毫秒多次隔离不得互相覆盖：目标名已占用时追加序号。
        var quarantined = File(dbFile.parentFile, "${dbFile.name}.corrupt-$timestampMs")
        var seq = 1
        while (quarantined.exists() || File(quarantined.path + "-wal").exists()) {
            quarantined = File(dbFile.parentFile, "${dbFile.name}.corrupt-$timestampMs-${seq++}")
        }
        // 先移 sidecar、后移主文件：任何一步失败都返回 null 阻止重建——
        // 旧 -wal/-journal 若留在原路径，会与重建的新库配对回放旧事务，
        // 把已隔离的坏数据「复活」进新库甚至再次损坏。主文件缺失但
        // -wal 还在（上次隔离/删除只移走主文件）同样必须先移走 -wal。
        var movedMain: File? = null
        for (suffix in listOf("-wal", "-journal", "")) {
            val source = File(dbFile.path + suffix)
            if (!source.exists()) continue
            val target = File(quarantined.path + suffix)
            val ok = runCatching { source.renameTo(target) }.getOrDefault(false) ||
                runCatching {
                    copyAndSync(source, target)
                    source.delete()
                }.getOrDefault(false)
            if (!ok || source.exists()) {
                FileLogger.w(TAG, "隔离数据库文件失败，阻止在旧 sidecar 上重建: ${source.name}")
                return null
            }
            if (suffix.isEmpty()) movedMain = target
        }
        if (shm.exists() && !runCatching { shm.delete() }.getOrDefault(false) && shm.exists()) {
            FileLogger.w(TAG, "隔离后旧 -shm 未能删除，阻止重建: ${shm.name}")
            return null
        }
        FileLogger.e(TAG, "数据库打开/迁移失败，原库已隔离到 ${quarantined.name}，将以空库重建")
        pruneQuarantined(dbFile)
        // 主文件本就缺失时返回隔离基名（非 null）：sidecar 已移走，可安全重建。
        return movedMain ?: quarantined
    }

    /** 隔离文件只留最近 [MAX_QUARANTINED] 份，避免崩循环把存储写满。 */
    private fun pruneQuarantined(dbFile: File) {
        runCatching {
            val dir = dbFile.parentFile ?: return
            val mains = dir.listFiles { f ->
                f.name.startsWith(dbFile.name + ".corrupt-") &&
                    !f.name.endsWith("-wal") && !f.name.endsWith("-shm") &&
                    !f.name.endsWith("-journal")
            }?.sortedByDescending { it.lastModified() } ?: return
            // 孤儿 sidecar（主文件已被人工删除/上次清理只删了一半）一并清掉，
            // 否则永远占空间且可能被误认成某份隔离库的 wal。
            dir.listFiles { f ->
                f.name.startsWith(dbFile.name + ".corrupt-") &&
                    (f.name.endsWith("-wal") || f.name.endsWith("-shm") || f.name.endsWith("-journal"))
            }?.forEach { sidecar ->
                val main = File(
                    sidecar.path.removeSuffix("-wal").removeSuffix("-shm").removeSuffix("-journal")
                )
                if (!main.exists()) runCatching { sidecar.delete() }
            }
            mains.drop(MAX_QUARANTINED).forEach { old ->
                SIDECARS.forEach { suffix -> runCatching { File(old.path + suffix).delete() } }
                runCatching { File(old.path + "-shm").delete() }
            }
        }
    }

    /**
     * 重建失败时清理本次新建的半成品空库（主文件 + sidecar），避免下次启动
     * 在半成品上再崩一轮。只应在确认原库已隔离、当前文件是本次重建产物时调用。
     */
    fun discardPartialRebuild(dbFile: File) {
        (SIDECARS + "-shm").forEach { suffix ->
            runCatching { File(dbFile.path + suffix).delete() }
        }
    }
}
