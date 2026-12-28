package com.hulicode.feature.agent.presentation.notification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.hulicode.core.util.FileLogger

/**
 * Q 版矩阵小狐狸图标（512×512、透明背景）。
 *
 * 图片以 Base64 文本资产保存，首次使用时解码并缓存，供悬浮窗与通知大图标共用。
 * 通知每次 notify 都要把位图经 Binder 传递，512 位图约 1MB 反复传递浪费且
 * 可能逼近事务上限，通知侧统一用缓存的缩小版。
 */
internal object FoxIconBitmap {
    private const val TAG = "FoxIconBitmap"
    private const val ASSET_NAME = "fox_matrix.webp.b64"

    /** 通知大图标/岛图片边长（px）：系统岛与通知栏展示尺寸远小于 512。 */
    const val NOTIFICATION_ICON_SIZE_PX = 144

    @Volatile
    private var cached: Bitmap? = null

    @Volatile
    private var cachedNotification: Bitmap? = null

    fun load(context: Context): Bitmap? {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: runCatching {
                val encoded = context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
                val bytes = Base64.decode(encoded, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.onFailure { FileLogger.w(TAG, "小狐狸图标解码失败", it) }
                .getOrNull()
                .also { cached = it }
        }
    }

    /** 只取已缓存的通知图标，不解码：主线程同步构建（息屏脱敏）时用，避免资产读+解码阻塞。 */
    fun cachedForNotification(): Bitmap? = cachedNotification ?: cached

    /** 通知专用缩小版（缓存复用）；原图已不大于目标尺寸时直接返回原图。 */
    fun loadForNotification(context: Context): Bitmap? {
        cachedNotification?.let { return it }
        val full = load(context) ?: return null
        if (full.width <= NOTIFICATION_ICON_SIZE_PX && full.height <= NOTIFICATION_ICON_SIZE_PX) {
            return full
        }
        return synchronized(this) {
            cachedNotification ?: runCatching {
                Bitmap.createScaledBitmap(
                    full, NOTIFICATION_ICON_SIZE_PX, NOTIFICATION_ICON_SIZE_PX, true
                )
            }.onFailure { FileLogger.w(TAG, "小狐狸通知图标缩放失败", it) }
                .getOrNull()
                .also { cachedNotification = it } ?: full
        }
    }
}
