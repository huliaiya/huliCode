package com.hulicode.init

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import com.hulicode.core.util.FileLogger
import java.io.File

/**
 * 账号体系删除后的孤儿存储一次性清理（启动时调用，幂等）。
 *
 * 现有代码已无账号/头像/排程的读写方，但旧版本落盘的 PII（账号 id/
 * 邮箱/昵称/头像/排程）可能仍留在 SharedPreferences、DataStore 文件与
 * filesDir 里。真实落盘名（据删除账号体系前的代码核对）：
 * SharedPreferences `huli_account_profile`（账号 id/邮箱/昵称/头像 URL/
 * 令牌哈希/额度）、`huli_quota_reset_notify`（额度重置排程）、
 * filesDir 下 `account-avatar/` 头像目录；另有额度重置的 WorkManager
 * 唯一任务、精确闹钟与通知渠道一并取消/删除。保守白名单：只删下列
 * 旧账号专属的精确名称，绝不按
 * avatar/schedule 等通用子串扫删，避免误伤群聊头像、背景图等现有功能
 * 数据。general_prefs 里的孤儿键由
 * GeneralSettingsRepository.purgeLegacyAccountKeys 同步清理；DB 孤儿表由迁移 74 的
 * DROP TABLE IF EXISTS 清理。
 */
object LegacyAccountOrphanCleanup {

    private const val TAG = "LegacyAccountCleanup"

    /** 旧账号体系专属存储名（SharedPreferences 名与 DataStore 名共用）。 */
    private val ORPHAN_STORE_NAMES = listOf(
        // 真实落盘名（旧 HuliAccountProfileStore / QuotaResetNotifier）。
        "huli_account_profile",
        "huli_quota_reset_notify",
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
        // 真实落盘名：filesDir/account-avatar/（旧本地头像目录）。
        "account-avatar",
        "huli_account",
        "huli_gateway_account",
        "account_avatar",
        "huli_account_avatar",
        "huli_avatar",
        "huli_schedule",
        "account_schedule"
    )

    /** 旧额度重置排程的 WorkManager 唯一任务名（真实落盘/排程名）。 */
    private val ORPHAN_WORK_NAMES = listOf(
        "huli-quota-reset-notify",
        "huli-quota-reset-due"
    )

    /** 旧额度重置通知渠道 id。 */
    private const val ORPHAN_NOTIFICATION_CHANNEL = "huli_quota_reset"

    /** 旧额度重置精确闹钟接收器类名与 PendingIntent 请求码（类已删除，按名重构取消）。 */
    private const val ORPHAN_ALARM_RECEIVER =
        "com.hulicode.feature.settings.data.notification.QuotaResetAlarmReceiver"
    private const val ORPHAN_ALARM_REQUEST_CODE = 1004

    fun purge(context: Context) {
        // 逐项兜底：一项失败不阻断其余清理，下次启动幂等重试。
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
        // 旧额度重置排程：取消 WorkManager 唯一任务与精确闹钟、删通知渠道，
        // 避免已删账号体系的排程在系统里残留（闹钟接收器类已不存在）。
        for (workName in ORPHAN_WORK_NAMES) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(workName) }
                .onFailure { FileLogger.w(TAG, "旧额度重置任务取消失败：$workName", it) }
        }
        runCatching {
            val intent = Intent().setComponent(
                ComponentName(context.packageName, ORPHAN_ALARM_RECEIVER)
            )
            val pending = PendingIntent.getBroadcast(
                context,
                ORPHAN_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pending != null) {
                context.getSystemService(AlarmManager::class.java)?.cancel(pending)
                pending.cancel()
            }
        }.onFailure { FileLogger.w(TAG, "旧额度重置闹钟取消失败", it) }
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.deleteNotificationChannel(ORPHAN_NOTIFICATION_CHANNEL)
        }.onFailure { FileLogger.w(TAG, "旧额度重置通知渠道删除失败", it) }
    }
}
