package com.hulicode.feature.agent.domain.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class MemoryParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun parseText(fileName: String, text: String): Memory? {
        val file = File(tempFolder.root, fileName)
        file.writeText(text)
        return MemoryParser.parse(file, MemoryScope.PROJECT)
    }

    @Test
    fun format_and_parse_roundtrip() {
        val content = "# User Preferences\n- Dark mode: true\n- Conciseness: high"
        val formatted = MemoryParser.format(
            "user_preference", "User prefers dark mode and concise answers", content
        )
        val file = tempFolder.newFile("user_preference.md")
        file.writeText(formatted)

        val memory = MemoryParser.parse(file, MemoryScope.GLOBAL)
        assertNotNull(memory)
        assertEquals("user_preference", memory?.name)
        assertEquals("User prefers dark mode and concise answers", memory?.description)
        assertEquals(MemoryScope.GLOBAL, memory?.scope)
        assertEquals(content, memory?.content)
        assertTrue(memory!!.revision.isNotBlank())
    }

    @Test
    fun bodyWhitespace_isPreserved_notTrimmed() {
        val memory = parseText(
            "note.md",
            MemoryParser.format("note", "d", "\n\n  indented\n\n")
        )
        // format 保证文末一个换行、parse 去掉一个：正文往返稳定，不 trim。
        assertEquals("\n\n  indented\n", memory?.content)
    }

    @Test
    fun longDescription_isNotTruncatedOnParse() {
        val description = "长".repeat(2_000)
        val memory = parseText("long.md", MemoryParser.format("long", description, "body"))
        assertEquals(description, memory?.description)
    }

    @Test
    fun extraFrontmatterFields_surviveRoundtrip() {
        val original = """
            ---
            name: conventions
            description: 代码规范
            tags:
              - kotlin
              - style
            created: 2026-01-01
            ---
            正文
        """.trimIndent() + "\n"
        val memory = parseText("conventions.md", original)
        assertNotNull(memory)
        assertTrue(memory!!.extraFrontmatter.contains("tags:"))
        assertTrue(memory.extraFrontmatter.contains("- kotlin"))
        assertTrue(memory.extraFrontmatter.contains("created: 2026-01-01"))

        val rewritten = MemoryParser.format(
            memory.name, "新描述", memory.content, memory.extraFrontmatter
        )
        val again = parseText("conventions2.md", rewritten)
        assertEquals("新描述", again?.description)
        assertTrue(again!!.extraFrontmatter.contains("tags:"))
        assertTrue(again.extraFrontmatter.contains("created: 2026-01-01"))
        assertEquals("正文", again.content)
    }

    @Test
    fun format_stripsNameDescriptionFromExtra() {
        val formatted = MemoryParser.format(
            "n", "d", "body",
            extraFrontmatter = "name: evil\ndescription: evil2\nowner: me"
        )
        val memory = parseText("n.md", formatted)
        assertEquals("n", memory?.name)
        assertEquals("d", memory?.description)
        assertTrue(memory!!.extraFrontmatter.contains("owner: me"))
    }

    @Test
    fun specialScalars_roundtripExactly() {
        val cases = listOf(
            "yes", "null", "123", "1.5", "a: b", "#comment", "- dash",
            "[bracket]", "{brace}", "*alias", "&anchor", "!tag", "|pipe",
            ">fold", "%percent", "@at", "`tick", "quote\"x", "back\\slash",
            "line1\nline2", "tab\there", "ctrl\u0001x", "trailing space ",
            " leading space", "冒号：中文 # 井号"
        )
        for ((index, description) in cases.withIndex()) {
            val memory = parseText(
                "case$index.md",
                MemoryParser.format("case$index", description, "body")
            )
            assertEquals("case $index", description, memory?.description)
        }
    }

    @Test
    fun yamlCustomTag_isRejectedAsInvalidFrontmatter() {
        val memory = parseText(
            "tag.md",
            "---\nname: !!java.lang.String hacked\ndescription: d\n---\nbody\n"
        )
        assertEquals(MemoryIssue.INVALID_FRONTMATTER, memory?.issue)
        assertEquals("body", memory?.content)
    }

    @Test
    fun yamlDuplicateKeys_areRejected() {
        val memory = parseText(
            "dup.md",
            "---\nname: a\nname: b\ndescription: d\n---\nbody\n"
        )
        assertEquals(MemoryIssue.INVALID_FRONTMATTER, memory?.issue)
    }

    @Test
    fun yamlAliasBomb_isRejected() {
        val aliases = (1..20).joinToString(", ") { "*a" }
        val memory = parseText(
            "bomb.md",
            "---\nname: bomb\ndescription: d\nx: &a [\"0123456789\"]\ny: [$aliases]\n---\nbody\n"
        )
        assertEquals(MemoryIssue.INVALID_FRONTMATTER, memory?.issue)
    }

    @Test
    fun invalidUtf8_isPlaceholderNotLossyDecoded() {
        val file = File(tempFolder.root, "bad.md")
        file.writeBytes(byteArrayOf(0x2D, 0x2D, 0x2D, 0x0A) + byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        val memory = MemoryParser.parse(file, MemoryScope.PROJECT)
        assertEquals(MemoryIssue.INVALID_ENCODING, memory?.issue)
        assertTrue(memory!!.isContentBlocked)
    }

    @Test
    fun oversizedFile_isPlaceholder() {
        val file = File(tempFolder.root, "big.md")
        file.writeText("x".repeat((MemoryParser.MAX_FILE_BYTES + 1).toInt()))
        val memory = MemoryParser.parse(file, MemoryScope.PROJECT)
        assertEquals(MemoryIssue.OVERSIZED, memory?.issue)
        assertTrue(memory!!.isContentBlocked)
    }

    @Test
    fun symlinkFile_isNotFollowed() {
        val target = File(tempFolder.root, "outside.md")
        target.writeText(MemoryParser.format("outside", "secret", "body"))
        val link = File(tempFolder.root, "link.md")
        val created = runCatching {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        }.isSuccess
        assumeTrue(created)
        val memory = MemoryParser.parse(link, MemoryScope.PROJECT)
        assertEquals(MemoryIssue.SYMLINK, memory?.issue)
        assertEquals("", memory?.description)
    }

    @Test
    fun unclosedFrontmatter_keepsWholeTextAsBody() {
        val memory = parseText("open.md", "---\nname: x\n这行是正文\n")
        assertEquals(MemoryIssue.INVALID_FRONTMATTER, memory?.issue)
        assertTrue(memory!!.content.contains("这行是正文"))
        assertTrue(memory.content.contains("name: x"))
    }

    @Test
    fun summaryMode_doesNotLoadContentOrRevision() {
        val file = File(tempFolder.root, "sum.md")
        file.writeText(MemoryParser.format("sum", "desc", "body text"))
        val memory = MemoryParser.parse(
            file, MemoryScope.PROJECT, includeContent = false
        )
        assertEquals("sum", memory?.name)
        assertEquals("desc", memory?.description)
        assertEquals("", memory?.content)
        assertEquals("", memory?.revision)
    }

    @Test
    fun bomAndTrailingSpacesOnFences_areAccepted() {
        val memory = parseText(
            "bom.md",
            "\uFEFF---  \nname: bom\ndescription: d\n--- \nbody\n"
        )
        assertEquals("bom", memory?.name)
        assertEquals("body", memory?.content)
    }
}
