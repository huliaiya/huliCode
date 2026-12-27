package com.hulicode.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** 宿主私有目录迁移：旧绑定目录文件/目录迁入私有目录并删除旧副本。 */
class HostPrivateDirTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun boundDir(): File = File(temp.root, "hulicode").apply { mkdirs() }

    @Test
    fun migrateFileMovesAndDeletesLegacy() {
        val bound = boundDir()
        File(bound, "permission-trust.json").writeText("{\"trusted\":{}}")
        val target = HostPrivateDir.migrateFile(bound, "permission-trust.json")
        assertEquals("host-private", target.parentFile?.name)
        assertTrue(target.isFile)
        assertEquals("{\"trusted\":{}}", target.readText())
        assertFalse(File(bound, "permission-trust.json").exists())
    }

    @Test
    fun migrateFileKeepsPrivateAndDeletesLegacy() {
        val bound = boundDir()
        val target = HostPrivateDir.migrateFile(bound, "mcp.json")
        target.writeText("private")
        File(bound, "mcp.json").writeText("legacy")
        val again = HostPrivateDir.migrateFile(bound, "mcp.json")
        assertEquals("private", again.readText())
        assertFalse(File(bound, "mcp.json").exists())
    }

    @Test
    fun migrateDirMergesAndDeletesLegacy() {
        val bound = boundDir()
        val legacyMemory = File(bound, "memory").apply { mkdirs() }
        File(legacyMemory, "a.md").writeText("a")
        File(legacyMemory, "b.md").writeText("legacy-b")
        val target = HostPrivateDir.migrateDir(bound, "memory")
        assertTrue(File(target, "a.md").isFile)
        assertFalse(legacyMemory.exists())

        // 两者并存时私有优先，旧文件不覆盖。
        val legacyAgain = File(bound, "memory").apply { mkdirs() }
        File(legacyAgain, "b.md").writeText("new-legacy-b")
        File(legacyAgain, "c.md").writeText("c")
        val merged = HostPrivateDir.migrateDir(bound, "memory")
        assertEquals("legacy-b", File(merged, "b.md").readText())
        assertEquals("c", File(merged, "c.md").readText())
        assertFalse(legacyAgain.exists())
    }

    @Test
    fun migrateDirDoesNotFollowSymlink() {
        val bound = boundDir()
        val outside = File(temp.root, "outside").apply { mkdirs() }
        File(outside, "secret.md").writeText("secret")
        Files.createSymbolicLink(File(bound, "memory").toPath(), outside.toPath())
        val target = HostPrivateDir.migrateDir(bound, "memory")
        assertFalse(File(target, "secret.md").exists())
        assertTrue(File(outside, "secret.md").isFile)
        assertFalse(Files.isSymbolicLink(File(bound, "memory").toPath()))
    }

    @Test
    fun migrateDirDropsNestedSymlinks() {
        val bound = boundDir()
        val outside = File(temp.root, "outside2").apply { mkdirs() }
        File(outside, "secret.md").writeText("secret")
        val legacy = File(bound, "skills").apply { mkdirs() }
        File(legacy, "ok.md").writeText("ok")
        val nested = File(legacy, "nested").apply { mkdirs() }
        Files.createSymbolicLink(File(nested, "link.md").toPath(), File(outside, "secret.md").toPath())
        Files.createSymbolicLink(File(legacy, "dirlink").toPath(), outside.toPath())
        val target = HostPrivateDir.migrateDir(bound, "skills")
        assertEquals("ok", File(target, "ok.md").readText())
        assertFalse(File(target, "nested/link.md").exists())
        assertFalse(Files.isSymbolicLink(File(target, "dirlink").toPath()))
        assertFalse(File(target, "dirlink").exists())
        assertEquals("secret", File(outside, "secret.md").readText())
    }

    @Test
    fun syncBoundCopiesMirrorsAndDropsTampering() {
        val bound = boundDir()
        // 旧绑定数据首次迁入真源并镜像回绑定侧。
        val legacySkills = File(bound, "skills/demo").apply { mkdirs() }
        File(legacySkills, "SKILL.md").writeText("real")
        HostPrivateDir.syncBoundCopies(bound)
        val privateSkill = File(temp.root, "host-private/skills/demo/SKILL.md")
        assertEquals("real", privateSkill.readText())
        assertEquals("real", File(bound, "skills/demo/SKILL.md").readText())
        // 容器篡改副本 + 私自新增：下次同步被真源覆盖/清除，真源不受影响。
        File(bound, "skills/demo/SKILL.md").writeText("tampered")
        File(bound, "skills/evil").mkdirs()
        File(bound, "skills/evil/SKILL.md").writeText("evil")
        HostPrivateDir.syncBoundCopies(bound)
        assertEquals("real", privateSkill.readText())
        assertEquals("real", File(bound, "skills/demo/SKILL.md").readText())
        assertFalse(File(bound, "skills/evil").exists())
        assertFalse(File(temp.root, "host-private/skills/evil").exists())
    }

    @Test
    fun sweepSymlinks_onlyRemovesEscapingLinks() {
        val root = File(temp.root, "host-private/skills").apply { mkdirs() }
        val inside = File(root, "real.md").apply { writeText("x") }
        val internal = File(root, "internal-link.md")
        Files.createSymbolicLink(internal.toPath(), inside.toPath())
        val outside = File(temp.root, "outside.txt").apply { writeText("secret") }
        val escaping = File(root, "escaping-link.txt")
        Files.createSymbolicLink(escaping.toPath(), outside.toPath())

        val removed = HostPrivateDir.sweepSymlinks(root)

        assertEquals(1, removed)
        assertTrue(Files.isSymbolicLink(internal.toPath()))
        assertFalse(Files.exists(escaping.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(outside.isFile)
    }
}
