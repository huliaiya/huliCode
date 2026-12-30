package com.hulicode.feature.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GIF/动画 WebP 像素封顶与 sent_files 淘汰保护（P1-7b / P2）回归。
 */
class MediaPreviewPolicyTest {

    @Test
    fun smallAnimated_keepsSize() {
        assertEquals(800 to 600, scaledAnimatedSize(800, 600, 4096, 4_000_000L))
    }

    @Test
    fun hugeAnimated_scaledWithinPixelCap() {
        val (w, h) = scaledAnimatedSize(8000, 8000, 4096, 4_000_000L)!!
        assertTrue(w <= 4096 && h <= 4096)
        assertTrue(w.toLong() * h <= 4_000_000L)
        assertEquals(w, h)
    }

    @Test
    fun wideAnimated_scaledWithinEdgeAndPixels() {
        val (w, h) = scaledAnimatedSize(20000, 1000, 4096, 4_000_000L)!!
        assertTrue(w <= 4096)
        assertTrue(w.toLong() * h <= 4_000_000L)
        assertTrue(h >= 1)
    }

    @Test
    fun invalidAnimatedSize_returnsNull() {
        assertNull(scaledAnimatedSize(0, 100, 4096, 4_000_000L))
        assertNull(scaledAnimatedSize(100, -1, 4096, 4_000_000L))
        assertNull(scaledAnimatedSize(100, 100, 0, 4_000_000L))
    }

    private fun entry(name: String, ageMs: Long, size: Long, now: Long) =
        SentFileEntry(name, now - ageMs, size)

    @Test
    fun sentFiles_protectedAndGrace_neverEvicted() {
        val now = 10_000_000_000L
        val day = 24L * 60 * 60 * 1000
        val entries = listOf(
            entry("just-shared", ageMs = 0, size = 600, now = now),
            entry("recent", ageMs = 30 * 60 * 1000L, size = 600, now = now),
            entry("old", ageMs = 8 * day, size = 600, now = now)
        )
        val evict = selectSentFilesEvictions(
            entries = entries,
            nowMs = now,
            protectedName = "just-shared",
            maxAgeMs = 7 * day,
            quotaBytes = 512,
            graceMs = 60 * 60 * 1000L
        )
        // 过期的 old 淘汰；刚分享与宽限期内的即使超配额也保留。
        assertEquals(setOf("old"), evict)
    }

    @Test
    fun sentFiles_overQuota_evictsOldestFirst() {
        val now = 10_000_000_000L
        val hour = 60L * 60 * 1000
        val entries = listOf(
            entry("a", ageMs = 5 * hour, size = 400, now = now),
            entry("b", ageMs = 4 * hour, size = 400, now = now),
            entry("c", ageMs = 3 * hour, size = 400, now = now)
        )
        val evict = selectSentFilesEvictions(
            entries = entries,
            nowMs = now,
            protectedName = "c",
            maxAgeMs = 7 * 24 * hour,
            quotaBytes = 512,
            graceMs = hour
        )
        assertEquals(setOf("a", "b"), evict)
    }

    @Test
    fun sentFiles_underQuotaAndFresh_evictsNothing() {
        val now = 10_000_000_000L
        val entries = listOf(entry("a", ageMs = 1000, size = 10, now = now))
        val evict = selectSentFilesEvictions(
            entries = entries,
            nowMs = now,
            protectedName = null,
            maxAgeMs = 7L * 24 * 60 * 60 * 1000,
            quotaBytes = 512,
            graceMs = 60L * 60 * 1000
        )
        assertTrue(evict.isEmpty())
    }
}
