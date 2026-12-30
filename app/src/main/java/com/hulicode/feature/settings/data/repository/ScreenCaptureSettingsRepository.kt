package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import javax.inject.Inject
import javax.inject.Singleton

private val Context.screenCaptureDataStore by preferencesDataStore(
    name = "screen_capture_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 持久化「禁止截屏录屏」开关。**默认开启**：未设置过时一律视为禁止，
 * 只有用户在设置里手动关闭后才允许截屏 / 录屏拍到 App 内容。
 *
 * 开启时各窗口持有者监听 [blockedFlow] 给窗口加
 * [android.view.WindowManager.LayoutParams.FLAG_SECURE]（主窗口、插件浮层、
 * 小狐狸悬浮窗），关闭时立即清除、不用重启 App 或重开浮层。Compose
 * Dialog/BottomSheet/Popup 是独立窗口、不继承主窗口标志，经主题层
 * LocalScreenCaptureBlocked + SecureOverlayWindowEffect 跟随同一开关
 * （中央入口 AdaptiveModalBottomSheet/AppDropdownMenu 已接；裸
 * AlertDialog 需在 text 槽首行自行调用该效应）。
 *
 * 另维护一份 SharedPreferences 同步镜像：冷启动首帧前、独立子进程的崩溃页
 * 都要在 DataStore 异步读出前就决定窗口标志，不能先露一帧再遮。
 * **镜像为准**：写入时先同步落镜像（commit）再写 DataStore；进程在两步
 * 之间被杀或 DataStore 损坏重置时，[blockedFlow] 以镜像值为准发出，
 * 并把镜像回写 DataStore 对账，不会出现启动按镜像、随后被旧 DataStore
 * 值翻转的分叉窗口。镜像缺失（旧版本升级/镜像被清）时以 DataStore 值
 * （缺失则默认 true）播种镜像。DataStore 用法与
 * [ScreenOnSettingsRepository] 一致。
 */
@Singleton
class ScreenCaptureSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {

    private fun mirrorValue(): Boolean? {
        val prefs = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(SYNC_KEY)) prefs.getBoolean(SYNC_KEY, true) else null
    }

    private fun writeMirror(blocked: Boolean) {
        // commit 同步落盘：镜像是启动权威值，不能只 apply 异步排队。
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(SYNC_KEY, blocked).commit()
    }

    /**
     * 当前开关流；未设置时回退到 true（默认禁止截屏录屏）。
     * 镜像存在时以镜像为准，并把分叉的 DataStore 值对账回写为镜像值；
     * 镜像缺失时以 DataStore 值播种镜像。两侧最终收敛到同一值。
     */
    val blockedFlow: Flow<Boolean> = context.screenCaptureDataStore.data
        .onEach { prefs ->
            val dataStoreValue = prefs[BLOCKED_KEY]
            val mirror = mirrorValue()
            when {
                mirror == null -> writeMirror(dataStoreValue ?: true)
                dataStoreValue != mirror -> {
                    context.screenCaptureDataStore.edit { it[BLOCKED_KEY] = mirror }
                }
            }
        }
        .map { prefs -> mirrorValue() ?: prefs[BLOCKED_KEY] ?: true }
        .distinctUntilChanged()

    /** 写入开关：先同步落镜像（冷启动 / 崩溃页立即可读且为准），再写 DataStore 触发各窗口即时增删标志。 */
    suspend fun setBlocked(blocked: Boolean) {
        writeMirror(blocked)
        context.screenCaptureDataStore.edit { it[BLOCKED_KEY] = blocked }
    }

    /** 备份快照：当前是否禁止截屏录屏。 */
    suspend fun snapshot(): Boolean = blockedFlow.first()

    /** 从备份还原禁止截屏录屏开关。 */
    suspend fun restore(blocked: Boolean) = setBlocked(blocked)

    companion object {
        private val BLOCKED_KEY = booleanPreferencesKey("screen_capture_blocked")
        private const val SYNC_PREFS = "screen_capture_prefs_sync"
        private const val SYNC_KEY = "screen_capture_blocked"

        /**
         * 同步读取当前是否禁止截屏录屏（默认 true），供首帧前与独立子进程使用；
         * 镜像为准，[blockedFlow] 会把 DataStore 对账到镜像值。
         */
        fun isBlockedSync(context: Context): Boolean =
            context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
                .getBoolean(SYNC_KEY, true)
    }
}
