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
 */
internal object FoxIconBitmap {
    private const val TAG = "FoxIconBitmap"
    private const val ASSET_NAME = "fox_matrix.webp.b64"

    @Volatile
    private var cached: Bitmap? = null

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
}
