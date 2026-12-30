package com.hulicode.feature.editor.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaFileKindTest {

    @Test
    fun extensionDetectionCoversImageVideoAudioPdf() {
        assertEquals(MediaFileKind.IMAGE, mediaKindForPath("/w/a.PNG"))
        assertEquals(MediaFileKind.IMAGE, mediaKindForPath("/w/photo.heic"))
        assertEquals(MediaFileKind.VIDEO, mediaKindForPath("/w/clip.mp4"))
        assertEquals(MediaFileKind.VIDEO, mediaKindForPath("/w/clip.mkv"))
        assertEquals(MediaFileKind.AUDIO, mediaKindForPath("/w/song.flac"))
        assertEquals(MediaFileKind.AUDIO, mediaKindForPath("/w/voice.m4a"))
        assertEquals(MediaFileKind.PDF, mediaKindForPath("/w/doc.pdf"))
        // SVG 是文本，仍进编辑器；普通代码/无扩展名不算媒体。
        assertNull(mediaKindForPath("/w/icon.svg"))
        assertNull(mediaKindForPath("/w/Main.kt"))
        assertNull(mediaKindForPath("/w/no-extension"))
    }

    @Test
    fun magicDetectionCoversImageVideoAudioPdf() {
        assertEquals(
            MediaFileKind.PDF,
            mediaKindForMagic("%PDF-1.7".toByteArray())
        )
        assertEquals(
            MediaFileKind.IMAGE,
            mediaKindForMagic(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        )
        assertEquals(
            MediaFileKind.IMAGE,
            mediaKindForMagic("RIFFxxxxWEBP".toByteArray())
        )
        assertEquals(
            MediaFileKind.AUDIO,
            mediaKindForMagic("RIFFxxxxWAVE".toByteArray())
        )
        assertEquals(
            MediaFileKind.VIDEO,
            mediaKindForMagic(byteArrayOf(0, 0, 0, 0x18) + "ftypmp42".toByteArray())
        )
        assertEquals(
            MediaFileKind.AUDIO,
            mediaKindForMagic(byteArrayOf(0, 0, 0, 0x18) + "ftypM4A ".toByteArray())
        )
        assertEquals(
            MediaFileKind.IMAGE,
            mediaKindForMagic(byteArrayOf(0, 0, 0, 0x18) + "ftypheic".toByteArray())
        )
        assertEquals(MediaFileKind.AUDIO, mediaKindForMagic("ID3".toByteArray()))
        assertEquals(MediaFileKind.AUDIO, mediaKindForMagic("fLaC".toByteArray()))
        assertNull(mediaKindForMagic("hello world".toByteArray()))
    }

    @Test
    fun magicWinsOverWrongExtension() {
        assertEquals(
            MediaFileKind.PDF,
            detectMediaKind("/w/renamed.png", "%PDF-1.4".toByteArray())
        )
        assertEquals(
            MediaFileKind.IMAGE,
            detectMediaKind("/w/no-extension", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        )
        assertEquals(MediaFileKind.VIDEO, detectMediaKind("/w/clip.webm", null))
        assertNull(detectMediaKind("/w/Main.kt", "package x".toByteArray()))
    }
}
