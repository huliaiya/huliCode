package com.hulicode.feature.editor.domain

import kotlin.math.floor
import kotlin.math.sqrt

/**
 * 媒体预览的纯逻辑策略：动画图降采样尺寸、sent_files 配额淘汰选择。
 * 抽成纯函数便于单测，UI/IO 层只负责执行。
 */

/**
 * GIF/动画 WebP 的解码目标尺寸：在最大边与总像素双上限内等比缩放。
 *
 * 此前 ImageDecoder 全尺寸解码绕过静态图的 4M 像素封顶，大 GIF 打开即
 * OOM 崩 App。现在先按此尺寸 setTargetSize 降采样播放；尺寸非法返回 null，
 * 调用方回退静态首帧采样解码。
 */
fun scaledAnimatedSize(
    width: Int,
    height: Int,
    maxEdge: Int,
    maxPixels: Long
): Pair<Int, Int>? {
    if (width <= 0 || height <= 0 || maxEdge <= 0 || maxPixels <= 0) return null
    var scale = 1.0
    val longest = maxOf(width, height)
    if (longest > maxEdge) scale = minOf(scale, maxEdge.toDouble() / longest)
    val pixels = width.toLong() * height.toLong()
    if (pixels > maxPixels) scale = minOf(scale, sqrt(maxPixels.toDouble() / pixels.toDouble()))
    if (scale >= 1.0) return width to height
    val targetWidth = floor(width * scale).toInt().coerceAtLeast(1)
    val targetHeight = floor(height * scale).toInt().coerceAtLeast(1)
    return targetWidth to targetHeight
}

/** sent_files 里一个分享副本目录的淘汰判定输入。 */
data class SentFileEntry(
    val name: String,
    val lastModifiedMs: Long,
    val sizeBytes: Long
)

/**
 * sent_files 淘汰选择：过期（超过 [maxAgeMs]）与超配额（总量超过
 * [quotaBytes] 时按旧到新）两类，返回应删除的目录名集合。
 *
 * 保护规则（P2）：[protectedName]（本次刚拷贝/刚分享的目标）永不淘汰；
 * [graceMs] 内刚写入/刚分享的目录不淘汰——外部应用可能还没读完。此前
 * 淘汰在拷贝前按 mtime 执行，刚分享的文件会被下一次分享删掉。调用方
 * 应在拷贝完成后调用本函数并传入本次目标名。
 */
fun selectSentFilesEvictions(
    entries: List<SentFileEntry>,
    nowMs: Long,
    protectedName: String?,
    maxAgeMs: Long,
    quotaBytes: Long,
    graceMs: Long
): Set<String> {
    fun isProtected(entry: SentFileEntry): Boolean =
        entry.name == protectedName || nowMs - entry.lastModifiedMs < graceMs

    val evict = LinkedHashSet<String>()
    var total = entries.sumOf { it.sizeBytes }
    // 过期淘汰（受保护/宽限期内除外）。
    for (entry in entries) {
        if (!isProtected(entry) && nowMs - entry.lastModifiedMs > maxAgeMs) {
            evict += entry.name
            total -= entry.sizeBytes
        }
    }
    // 超配额按旧到新淘汰，直到回到配额内或只剩受保护项。
    if (total > quotaBytes) {
        for (entry in entries.sortedBy { it.lastModifiedMs }) {
            if (total <= quotaBytes) break
            if (entry.name in evict || isProtected(entry)) continue
            evict += entry.name
            total -= entry.sizeBytes
        }
    }
    return evict
}
