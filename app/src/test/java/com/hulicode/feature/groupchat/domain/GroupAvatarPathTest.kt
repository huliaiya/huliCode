package com.hulicode.feature.groupchat.domain

import com.hulicode.feature.backup.data.rewriteGroupChatAvatarPathsInText
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 群聊头像路径逃逸：containment 校验 + 备份还原重写全形态覆盖。 */
class GroupAvatarPathTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun sanitize_onlyInsideGroupChatDir() {
        val filesDir = temp.newFolder("files")
        val groupDir = File(filesDir, "group_chat").apply { mkdirs() }
        val avatars = File(groupDir, "avatars").apply { mkdirs() }
        val inside = File(avatars, "avatar_1.jpg").apply { writeText("img") }
        val outside = File(temp.root, "secret.jpg").apply { writeText("secret") }

        assertEquals(
            inside.canonicalPath,
            sanitizeGroupAvatarPath(inside.absolutePath, groupDir)
        )
        // 目录外绝对路径、相对逃逸、空值、控制字符一律清空。
        assertNull(sanitizeGroupAvatarPath(outside.absolutePath, groupDir))
        assertNull(sanitizeGroupAvatarPath("/etc/passwd", groupDir))
        assertNull(
            sanitizeGroupAvatarPath(
                File(groupDir, "../secret.jpg").path, groupDir
            )
        )
        assertNull(sanitizeGroupAvatarPath("", groupDir))
        assertNull(sanitizeGroupAvatarPath(null, groupDir))
        assertNull(sanitizeGroupAvatarPath("a\u0000b", groupDir))
        // 符号链接指向目录外同样拒绝。
        val link = File(avatars, "link.jpg")
        if (runCatching {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
            }.isSuccess
        ) {
            assertNull(sanitizeGroupAvatarPath(link.absolutePath, groupDir))
        }
    }

    @Test
    fun backupRewrite_coversSenderFieldAndEscapeForms() {
        val filesDir = temp.newFolder("files2")
        val base = File(filesDir, "group_chat").apply { mkdirs() }
        val text = """
            {"avatarImagePath":"/old/device/files/group_chat/avatars/a.jpg",
             "senderAvatarImagePath":"/etc/passwd",
             "avatarImagePath":"../../secret.jpg",
             "senderAvatarImagePath":"/old/group_chat/avatars/../../secret.jpg",
             "avatarImagePath":null}
        """.trimIndent()
        val rewritten = rewriteGroupChatAvatarPathsInText(text, base)
        // 合法头像重写到本机 group_chat 内。
        assertTrue(rewritten.contains(File(base, "avatars/a.jpg").canonicalPath))
        // sender 字段任意路径、相对逃逸、../ 逃逸全部清空，不原样保留。
        assertFalse(rewritten.contains("/etc/passwd"))
        assertFalse(rewritten.contains("secret.jpg"))
        assertTrue(rewritten.contains("\"senderAvatarImagePath\":\"\""))
        // null 不动。
        assertTrue(rewritten.contains("\"avatarImagePath\":null"))
    }

    @Test
    fun backupRewrite_jsonUnicodeEscapesDecodedBeforeCheck() {
        val filesDir = temp.newFolder("files3")
        val base = File(filesDir, "group_chat").apply { mkdirs() }
        // 解析后是 /old/group_chat/../../secret.jpg 的转义形态。
        val text =
            """{"avatarImagePath":"/old/group_chat/..\\u002f..\\u002fsecret.jpg"}"""
        val rewritten = rewriteGroupChatAvatarPathsInText(text, base)
        assertFalse(rewritten.contains("secret"))
        assertTrue(rewritten.contains("\"avatarImagePath\":\"\""))
        // 转义的合法路径仍可重写。
        val ok =
            """{"avatarImagePath":"/old/group_chat\\u002favatars\\u002fb.jpg"}"""
        val rewrittenOk = rewriteGroupChatAvatarPathsInText(ok, base)
        assertTrue(rewrittenOk.contains(File(base, "avatars/b.jpg").canonicalPath))
    }
}
