package com.hulicode.feature.agent.domain.selfadb

import com.hulicode.core.util.AppCoroutineExceptionHandler

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 无线调试配对前台服务：mDNS 搜索配对服务 + 常驻通知输入 6 位配对码。
 *
 * 系统配对弹窗一离开配对码就失效，所以在通知栏 RemoteInput 输入
 * （Shizuku 同款做法），不用切回应用。配对成功后自动连接本机 adbd
 * 并给自己授予 WRITE_SECURE_SETTINGS，随后停止服务；失败通知里
 * 说明原因。服务只在配对流程期间运行，不常驻。
 */
@AndroidEntryPoint
class WirelessAdbPairingService : Service() {

    @Inject
    lateinit var selfAdbManager: SelfAdbManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + AppCoroutineExceptionHandler())

    @Volatile
    private var pairingPort: Int? = null

    /** 防重复 start 多开 mDNS 发现、防重复 submit 并发配对。 */
    private val discovering = java.util.concurrent.atomic.AtomicBoolean(false)
    private val submitting = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SUBMIT_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_PAIRING_CODE)?.toString()?.trim().orEmpty()
                submitCode(code)
            }
            ACTION_STOP -> {
                selfAdbManager.onPairingCancelled()
                stopSelf()
            }
            else -> startPairing()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startPairing() {
        if (!startForegroundSafely()) return
        if (!discovering.compareAndSet(false, true)) return
        scope.launch {
            try {
                val port = selfAdbManager.discoverPairingPort()
                pairingPort = port
                notify(buildNotification(searching = port == null))
            } finally {
                discovering.set(false)
            }
        }
    }

    private fun submitCode(code: String) {
        if (!code.matches(Regex("\\d{6}"))) {
            notify(buildNotification(searching = pairingPort == null, error = true))
            return
        }
        if (!submitting.compareAndSet(false, true)) return
        scope.launch {
          try {
            // 配对端口可能还没发现完，等发现结果（弹窗打开期间才有服务）。
            val port = pairingPort ?: selfAdbManager.discoverPairingPort(30_000L)
            if (port == null) {
                notifyResult(
                    getString(R.string.self_adb_pair_not_found_title),
                    getString(R.string.self_adb_pair_not_found_desc)
                )
                selfAdbManager.onPairingCancelled()
                stopSelf()
                return@launch
            }
            val paired = selfAdbManager.pair(port, code)
            if (paired) {
                // 配对后顺手连接并授权，授权完成即可关无线调试。
                selfAdbManager.connectAndGrantWriteSecureSettings()
                notifyResult(
                    getString(R.string.self_adb_pair_success_title),
                    getString(R.string.self_adb_pair_success_desc)
                )
            } else {
                notifyResult(
                    getString(R.string.self_adb_pair_failed_title),
                    selfAdbManager.state.value.message
                        ?: getString(R.string.self_adb_pair_failed_desc)
                )
            }
            stopSelf()
          } finally {
            submitting.set(false)
          }
        }
    }

    private fun buildNotification(
        searching: Boolean,
        error: Boolean = false
    ): Notification {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel(getString(R.string.self_adb_pair_input_label))
            .build()
        val submitIntent = PendingIntent.getService(
            this,
            REQUEST_SUBMIT,
            Intent(this, WirelessAdbPairingService::class.java)
                .setAction(ACTION_SUBMIT_CODE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            REQUEST_STOP,
            Intent(this, WirelessAdbPairingService::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = when {
            error -> getString(R.string.self_adb_pair_input_error)
            searching -> getString(R.string.self_adb_pair_searching_desc)
            else -> getString(R.string.self_adb_pair_found_desc)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.self_adb_pair_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                NotificationCompat.Action.Builder(
                    android.R.drawable.ic_menu_send,
                    getString(R.string.self_adb_pair_submit),
                    submitIntent
                ).addRemoteInput(remoteInput).build()
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.self_adb_pair_cancel),
                stopIntent
            )
            .build()
    }

    private fun notifyResult(title: String, text: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        notify(notification)
    }

    private fun notify(notification: Notification) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, notification)
        }
    }

    /**
     * 进入前台；失败立即退出服务，不让进程崩。
     *
     * 本服务经 startForegroundService 拉起：Android 12+ 后台启动限制抛
     * ForegroundServiceStartNotAllowedException，类型/权限不匹配抛
     * SecurityException / InvalidForegroundServiceTypeException，通知或
     * 渠道异常也可能抛错——此前裸调用，任一失败都直接崩进程。且系统对
     * startForegroundService 的计时器不会因捕获异常而取消，服务继续活着
     * 到点会被 ForegroundServiceDidNotStartInTimeException 杀进程，
     * 故失败必须立刻 stopSelf，并把配对状态复位（否则界面永远停在
     * 「配对中」且 startPairing 的防重复判断挡住重试）。
     */
    private fun startForegroundSafely(): Boolean = try {
        createChannel()
        val notification = buildNotification(searching = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (e: Exception) {
        FileLogger.e(TAG, "startForeground failed, stopping pairing service", e)
        runCatching { selfAdbManager.onPairingCancelled() }
        stopSelf()
        false
    }

    private fun createChannel() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.self_adb_channel_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { setSound(null, null) }
            )
        }.onFailure { FileLogger.w(TAG, "createChannel failed", it) }
    }

    companion object {
        private const val TAG = "WirelessAdbPairingService"
        const val ACTION_START = "com.hulicode.selfadb.START_PAIRING"
        const val ACTION_SUBMIT_CODE = "com.hulicode.selfadb.SUBMIT_CODE"
        const val ACTION_STOP = "com.hulicode.selfadb.STOP_PAIRING"
        private const val KEY_PAIRING_CODE = "pairing_code"
        private const val CHANNEL_ID = "self_adb_pairing"
        private const val NOTIFICATION_ID = 0x5ADB
        private const val REQUEST_SUBMIT = 0x5ADB01
        private const val REQUEST_STOP = 0x5ADB02
    }
}
