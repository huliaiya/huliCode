package com.hulicode.feature.backup.data

import com.hulicode.feature.backup.data.remote.decodeHrefSegment
import org.junit.Assert.assertEquals
import org.junit.Test

class WebDavHrefDecodeTest {

    @Test
    fun decodeHrefSegment_percentDecodesUtf8KeepsPlus() {
        assertEquals(
            "hulicode-backup-2026 01.tar.gz",
            decodeHrefSegment("hulicode-backup-2026%2001.tar.gz")
        )
        assertEquals("备份.tar.gz", decodeHrefSegment("%E5%A4%87%E4%BB%BD.tar.gz"))
        // + 是字面加号，不是空格。
        assertEquals("a+b.tar.gz", decodeHrefSegment("a+b.tar.gz"))
        // 非法 % 序列原样保留。
        assertEquals("a%zz.tar.gz", decodeHrefSegment("a%zz.tar.gz"))
        assertEquals("plain.tar.gz", decodeHrefSegment("plain.tar.gz"))
    }
}
