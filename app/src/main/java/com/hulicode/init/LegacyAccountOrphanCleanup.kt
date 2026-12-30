package com.hulicode.init

import android.content.Context
import com.hulicode.core.util.FileLogger
import java.io.File

/**
 * 账号体系删除后的孤儿存储一次性清理（启动时调用，幂等）。
 *
 * 现有代码已无账号/头像/排程的读写方，但旧版本落盘的 PII（账号 id/
 * 邮箱/昵称/头像/排程）可能仍留在 SharedPreferences、DataStore 文件与
 * filesDir 里。保守白名单：只删下列旧账号专属的精确名称，绝不按
 * avatar/schedule 等通用子串扫删，避免误伤群聊头像、背景图等现有功能
 * 数据。general_prefs 里的孤儿键由
 * GeneralSettingsRepository.purgeLegacyAccountKeys 同步清理；DB 孤儿表由迁移 74 的
 * DROP TABLE IF EXISTS 清理。
 */
object LegacyAccountOrphanCleanup {

    private const val TAG = "LegacyAccountCleanup"

    /** 旧账号体系专属存储名（SharedPreferences 名与 DataStore 名共用）。 */
    private val ORPHAN_STORE_NAMES = listOf(
        "huli_account",
        "huli_gateway_account",
        "huli_gateway",
        "gateway_account",
        "huli_user",
        "user_account",
        "account_prefs",
        "huli_schedule",
        "account_schedule"
    )

    /** filesDir 下旧账号专属文件/目录精确名（头像缓存、排程文件）。 */
    private val ORPHAN_FILE_NAMES = listOf(
        "huli_account",
        "huli_gateway_account",
        "account_avatar",
        "huli_account_avatar",
        "huli_avatar",
        "huli_schedule",
        "account_schedule"
    )

    fun purge(context: Context) {
        runCatching {
            for (name in ORPHAN_STORE_NAMES) {
                // deleteSharedPreferences 删 xml 与 .bak；低版本/异常时兜底删文件。
                val deleted = runCatching { context.deleteSharedPreferences(name) }
                    .getOrDefault(false)
                if (!deleted) {
                    val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
                    File(prefsDir, "$name.xml").delete()
                    File(prefsDir, "$name.xml.bak").delete()
                }
                // DataStore preferences 文件：filesDir/datastore/<name>.preferences_pb
                val dataStoreDir = File(context.filesDir, "datastore")
                File(dataStoreDir, "$name.preferences_pb").delete()
                File(dataStoreDir, "$name.preferences_pb.tmp").delete()
            }
            for (name in ORPHAN_FILE_NAMES) {
                val target = File(context.filesDir, name)
                if (target.isDirectory) target.deleteRecursively() else target.delete()
                // 头像常见扩展名变体（精确基名 + 图片扩展名，不扫目录）。
                for (ext in listOf("jpg", "jpeg", "png", "webp")) {
                    File(context.filesDir, "$name.$ext").delete()
                }
            }
        }.onFailure { FileLogger.w(TAG, "旧账号孤儿存储清理失败（下次启动重试）", it) }
    }
}
