package com.hulicode.core.ui

import android.content.Intent
import android.net.Uri

// 用隐式 Intent 打开浏览器；只放行 http/https，避免插件 manifest、远程数据等
// 不可信 URL 用 intent://、tel:、自定义 scheme 深链拉起其他 App。
internal fun openUrl(context: android.content.Context, url: String) {
    val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return
    if (uri.host.isNullOrBlank()) return
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
    }
}
