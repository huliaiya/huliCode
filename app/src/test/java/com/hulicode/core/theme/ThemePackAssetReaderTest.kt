package com.hulicode.core.theme

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemePackAssetReaderTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun acceptsAnIconOnlyTheme() {
        val root = temporary.newFolder()
        val spec = read(root, """"icons":{"chat.menu":{"lightColor":"#010203"}}""")
        assertEquals("Example", spec.name)
        assertTrue(spec.supplies(ThemePackSlot.ICONS))
        assertFalse(spec.supplies(ThemePackSlot.APP))
    }

    @Test
    fun rejectsUnknownFieldsAndEmptyOrInvalidColors() {
        val root = temporary.newFolder()
        val invalid = listOf(
            """"runtime":"run.js"""",
            """"iconColors":{}""",
            """"icons":{"bad/key":{"lightColor":"#010203"}}""",
            """"icons":{"chat.menu":{"lightColor":"#12010203"}}""",
            """"icons":{"chat.menu":{}}"""
        )
        invalid.forEach { entry -> assertThrows(IOException::class.java) { read(root, entry) } }
    }

    @Test
    fun rejectsUnsafeOrOutOfTreeImageReferences() {
        val root = temporary.newFolder()
        val outside = temporary.newFile("outside.png").apply { writeBytes(byteArrayOf(1)) }
        Files.createSymbolicLink(File(root, "link.png").toPath(), outside.toPath())
        for (path in listOf("../outside.png", "/outside.png", "https://example.invalid/p.png", "link.png")) {
            assertThrows(IOException::class.java) {
                read(root, """"icons":{"chat.menu":{"file":"$path"}}""")
            }
        }
    }

    @Test
    fun requiresSixteenAnsiColorsAndLimitsWallpaperOpacity() {
        val root = temporary.newFolder()
        File(root, "background.png").writeBytes(byteArrayOf(1))
        assertThrows(IOException::class.java) { read(root, """"background":{"file":"background.png","opacity":0.21}""" ) }
        assertThrows(IOException::class.java) {
            read(root, """"terminal":{"background":"#000000","foreground":"#FFFFFF","cursor":"#FFFFFF","ansi":[]}""" )
        }
    }

    @Test
    fun validatesEditorPaletteAndBackgroundBrightness() {
        val root = temporary.newFolder()
        val spec = read(root, editorBody("#FFFFFF"))
        assertTrue(spec.supplies(ThemePackSlot.EDITOR))
        assertThrows(IOException::class.java) { read(root, editorBody("#000000")) }
    }


    @Test
    fun acceptsPersonalizationOnlyThemeV2() {
        val root = temporary.newFolder()
        File(root, "theme.json").writeText(
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{" +
                "\"cardAlpha\":0.6,\"navBarAlpha\":0.8,\"backgroundBlurDp\":8," +
                "\"cardCornerRadiusDp\":20,\"liquidGlassGlobal\":true," +
                "\"navBarStyle\":\"LIQUID_GLASS\",\"popupMenuMaterial\":\"GLASS\",\"themeMode\":\"DARK\"," +
                "\"presetId\":\"custom\",\"customPrimary\":\"#2563EB\"," +
                "\"backgroundAlpha\":0.1,\"fontMode\":\"SERIF\"," +
                "\"fontScale\":1.1,\"lineHeightScale\":1.2}}"
        )
        val spec = ThemePackAssetReader.read(root, "theme.json")
        assertTrue(spec.supplies(ThemePackSlot.PERSONALIZATION))
        assertFalse(spec.supplies(ThemePackSlot.APP))
        assertEquals(0.6f, spec.personalization?.cardAlpha ?: -1f, 0.001f)
        assertEquals("LIQUID_GLASS", spec.personalization?.navBarStyle)
        assertEquals("GLASS", spec.personalization?.popupMenuMaterial)
        assertEquals(null, spec.forSlot(ThemePackSlot.APP).personalization)
        assertTrue(spec.forSlot(ThemePackSlot.PERSONALIZATION).personalization != null)
    }

    @Test
    fun rejectsInvalidPersonalizationAndV1Personalization() {
        val root = temporary.newFolder()
        val invalid = listOf(
            "{\"schemaVersion\":1,\"name\":\"Example\",\"personalization\":{\"cardAlpha\":0.6}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{\"cardAlpha\":0.1}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{\"navBarStyle\":\"IOS\"}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{\"popupMenuMaterial\":\"FROSTED\"}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{\"presetId\":\"pink\"}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{\"customPrimary\":\"#FFF\"}}",
            "{\"schemaVersion\":2,\"name\":\"Example\",\"personalization\":{\"fontMode\":\"CUSTOM\"}}",
            "{\"schemaVersion\":3,\"name\":\"Example\",\"icons\":{\"chat.menu\":{\"lightColor\":\"#010203\"}}}",
        )
        invalid.forEach { body ->
            File(root, "theme.json").writeText(body)
            assertThrows(IOException::class.java) { ThemePackAssetReader.read(root, "theme.json") }
        }
    }

    @Test
    fun rejectsUnreadableContrast() {
        val root = temporary.newFolder()
        // 正文与底色同色、终端前景与背景同色：导入即拒绝，防看不见字。
        val seed = { bg: String, on: String ->
            "{\"primary\":\"#2563EB\",\"secondary\":\"#0284C7\",\"tertiary\":\"#16A34A\"," +
                "\"background\":\"$bg\",\"surface\":\"$bg\",\"surfaceVariant\":\"$bg\"," +
                "\"onSurface\":\"$on\",\"onSurfaceVariant\":\"$on\",\"outline\":\"$on\",\"outlineVariant\":\"$on\"}"
        }
        assertThrows(IOException::class.java) {
            read(root, """"app":{"light":${seed("#FFFFFF", "#FFFFFF")},"dark":${seed("#000000", "#FFFFFF")}}""")
        }
        val ansi = (1..16).joinToString(",") { "\"#FFFFFF\"" }
        assertThrows(IOException::class.java) {
            read(root, """"terminal":{"background":"#FFFFFF","foreground":"#FFFFFF","cursor":"#FFFFFF","ansi":[$ansi]}""")
        }
        // 对比度达标的 App 配色照常接受。
        val spec = read(root, """"app":{"light":${seed("#FFFFFF", "#111111")},"dark":${seed("#000000", "#FFFFFF")}}""")
        assertTrue(spec.supplies(ThemePackSlot.APP))
    }

    @Test
    fun rejectsUnreadableContrastInPreviouslyUncheckedSlots() {
        val root = temporary.newFolder()
        val seed = { secondary: String ->
            "{\"primary\":\"#2563EB\",\"secondary\":\"$secondary\",\"tertiary\":\"#16A34A\"," +
                "\"background\":\"#FFFFFF\",\"surface\":\"#FFFFFF\",\"surfaceVariant\":\"#FFFFFF\"," +
                "\"onSurface\":\"#111111\",\"onSurfaceVariant\":\"#333333\",\"outline\":\"#999999\",\"outlineVariant\":\"#CCCCCC\"}"
        }
        val darkSeed = "{\"primary\":\"#60A5FA\",\"secondary\":\"#7DD3FC\",\"tertiary\":\"#22C55E\"," +
            "\"background\":\"#000000\",\"surface\":\"#000000\",\"surfaceVariant\":\"#000000\"," +
            "\"onSurface\":\"#FFFFFF\",\"onSurfaceVariant\":\"#DDDDDD\",\"outline\":\"#666666\",\"outlineVariant\":\"#444444\"}"
        // secondary 与底色同色：此前只查 primary/onSurface 会漏放。
        assertThrows(IOException::class.java) {
            read(root, "\"app\":{\"light\":${seed("#FFFFFF")},\"dark\":$darkSeed}")
        }
        // 单图标色与 App 浅色底同色：此前只查 iconColors 会漏放。
        assertThrows(IOException::class.java) {
            read(
                root,
                "\"app\":{\"light\":${seed("#0284C7")},\"dark\":$darkSeed}," +
                    "\"icons\":{\"chat.menu\":{\"lightColor\":\"#FFFFFF\"}}"
            )
        }
        // 编辑器语法色与底色同色：此前只查 foreground/comment 会漏放。
        assertThrows(IOException::class.java) {
            read(
                root,
                "\"editor\":{\"light\":{\"background\":\"#FFFFFF\",\"foreground\":\"#111111\"," +
                    "\"comment\":\"#666666\",\"string\":\"#008000\",\"keyword\":\"#FFFFFF\"," +
                    "\"number\":\"#A31515\",\"function\":\"#795E26\",\"type\":\"#267F99\"," +
                    "\"variable\":\"#001080\",\"constant\":\"#0070C1\",\"operator\":\"#000000\"}}"
            )
        }
    }

    @Test
    fun installedPackWithUnreadableContrastIsKept() {
        val root = temporary.newFolder()
        val seed = { bg: String, on: String ->
            "{\"primary\":\"#2563EB\",\"secondary\":\"#0284C7\",\"tertiary\":\"#16A34A\"," +
                "\"background\":\"$bg\",\"surface\":\"$bg\",\"surfaceVariant\":\"$bg\"," +
                "\"onSurface\":\"$on\",\"onSurfaceVariant\":\"$on\",\"outline\":\"$on\",\"outlineVariant\":\"$on\"}"
        }
        File(root, "theme.json").writeText(
            """{"schemaVersion":1,"name":"Example","app":{"light":${seed("#FFFFFF", "#FFFFFF")},"dark":${seed("#000000", "#FFFFFF")}}}"""
        )
        // 导入严格拒绝；已装加载降级警告、存量包不消失。
        assertThrows(IOException::class.java) { ThemePackAssetReader.read(root, "theme.json") }
        val spec = ThemePackAssetReader.read(root, "theme.json", strictContrast = false)
        assertTrue(spec.supplies(ThemePackSlot.APP))
    }

    private fun editorBody(background: String) = """"editor":{"light":{"background":"$background","foreground":"#111111","comment":"#666666","string":"#008000","keyword":"#0000FF","number":"#A31515","function":"#795E26","type":"#267F99","variable":"#001080","constant":"#0070C1","operator":"#000000"}}"""

    private fun read(root: File, body: String): ThemePackSpec {
        File(root, "theme.json").writeText("""{"schemaVersion":1,"name":"Example",$body}""")
        return ThemePackAssetReader.read(root, "theme.json")
    }
}