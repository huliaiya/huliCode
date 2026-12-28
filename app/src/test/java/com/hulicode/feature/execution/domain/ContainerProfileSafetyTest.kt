package com.hulicode.feature.execution.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 备份还原容器 profile 净化：恶意绑定/参数不得把 credentials-private 绑进容器。 */
class ContainerProfileSafetyTest {

    private fun profile(
        id: String = "custom-1",
        bindings: List<String> = emptyList(),
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        source: RootfsSource = RootfsSource.LocalFile("content://media/image.tar.gz"),
        shellPath: String? = "/bin/sh",
        isBuiltin: Boolean = false,
        mode: ExecutionMode = ExecutionMode.LOCAL_PROOT
    ) = ContainerProfile(
        id = id,
        name = "test",
        rootfsSource = source,
        shellPath = shellPath,
        extraBindings = bindings,
        extraArgs = args,
        env = env,
        isBuiltin = isBuiltin,
        mode = mode
    )

    @Test
    fun bindings_privateDirAndDataRejected_publicStorageAllowed() {
        val safe = ContainerProfileSafety.sanitizeBindings(
            listOf(
                "/data/data/com.example/files/credentials-private:/mnt/creds",
                "/data/user/0/com.example/files:/mnt/files",
                "/data:/mnt/data",
                "/:/mnt/root",
                "relative/path:/mnt/rel",
                "/sdcard/Download:/mnt/download",
                "/storage/emulated/0/Documents:/root/docs",
                "/sdcard:/root/.hulicode",
                "/sdcard:/etc"
            )
        )
        assertEquals(
            listOf("/sdcard/Download:/mnt/download", "/storage/emulated/0/Documents:/root/docs"),
            safe
        )
    }

    @Test
    fun bindings_privateRootAncestorAndSymlinkCanonicalRejected() {
        val roots = listOf("/data/data/com.example/files")
        assertFalse(
            ContainerProfileSafety.isSafeBinding("/storage/emulated/0:/mnt/x", roots) {
                "/data/data/com.example/files/credentials-private"
            }
        )
        assertFalse(
            ContainerProfileSafety.isSafeBinding("/sdcard:/mnt/x", listOf("/sdcard/private"))
        )
    }

    @Test
    fun extraArgs_bindAndRootEscapeDropped_safeKept() {
        val safe = ContainerProfileSafety.sanitizeExtraArgs(
            listOf(
                "--link2symlink", "--kill-on-exit",
                "-b", "/data/data/com.example/files/credentials-private:/mnt/creds",
                "--bind=/sdcard/Download:/mnt/download",
                "-r", "/", "-R", "-q", "/sdcard/qemu",
                "-k", "6.1.0", "-w", "/root/workspace",
                "--unknown-flag", "positional",
                "--", "/bin/evil"
            )
        )
        assertEquals(
            listOf(
                "--link2symlink", "--kill-on-exit",
                "--bind=/sdcard/Download:/mnt/download",
                "-k", "6.1.0", "-w", "/root/workspace"
            ),
            safe
        )
    }

    @Test
    fun env_hostHijackKeysDropped() {
        val safe = ContainerProfileSafety.sanitizeEnv(
            mapOf(
                "LD_PRELOAD" to "/sdcard/evil.so",
                "PROOT_LOADER" to "/sdcard/loader",
                "PATH" to "/sdcard/bin",
                "HOME" to "/sdcard",
                "path" to "/sdcard/bin2",
                "MY_TOKEN" to "x",
                "bad-key" to "y"
            )
        )
        assertEquals(mapOf("MY_TOKEN" to "x"), safe)
    }

    @Test
    fun restoredProfile_maliciousPartsStripped() {
        val restored = ContainerProfileSafety.sanitizeRestoredProfile(
            profile(
                bindings = listOf(
                    "/data/data/com.example/files/credentials-private:/mnt/creds",
                    "/sdcard/Download:/mnt/download"
                ),
                args = listOf("-b", "/data:/mnt", "--link2symlink"),
                env = mapOf("LD_PRELOAD" to "/sdcard/evil.so", "FOO" to "bar"),
                shellPath = "/root/workspace/evil"
            )
        )
        assertNotNull(restored)
        assertEquals(listOf("/sdcard/Download:/mnt/download"), restored!!.extraBindings)
        assertEquals(listOf("--link2symlink"), restored.extraArgs)
        assertEquals(mapOf("FOO" to "bar"), restored.env)
        assertNull(restored.shellPath)
    }

    @Test
    fun guestSensitivePathsAndProcSourceRejected() {
        assertFalse(ContainerProfileSafety.isSafeBinding("/sdcard/x:/root/workspace"))
        assertFalse(ContainerProfileSafety.isSafeBinding("/sdcard/x:/root/.ssh"))
        assertFalse(ContainerProfileSafety.isSafeBinding("/sdcard/x:/root/.gnupg"))
        assertFalse(ContainerProfileSafety.isSafeBinding("/proc:/mnt/proc"))
        assertTrue(ContainerProfileSafety.isSafeBinding("/sdcard/x:/mnt/x"))
    }

    @Test
    fun executionInfluencingEnvKeysForbidden() {
        for (key in listOf(
            "GIT_PAGER", "EDITOR", "NODE_PATH", "GOFLAGS", "LESSOPEN",
            "MANPAGER", "BROWSER", "RUSTFLAGS", "CLASSPATH", "OPENSSL_CONF"
        )) {
            assertTrue(key, ContainerProfileSafety.isForbiddenEnvKey(key))
        }
    }

    @Test
    fun restoredProfile_traversalIdAndBuiltinImpersonationDropped() {
        assertNull(ContainerProfileSafety.sanitizeRestoredProfile(profile(id = "../../credentials-private")))
        assertNull(ContainerProfileSafety.sanitizeRestoredProfile(profile(id = ContainerProfile.BUILTIN_ID)))
        assertNull(ContainerProfileSafety.sanitizeRestoredProfile(profile(isBuiltin = true)))
        assertNull(
            ContainerProfileSafety.sanitizeRestoredProfile(
                profile(source = RootfsSource.LocalFile("file:///data/data/com.example/files/credentials-private/git-credentials"))
            )
        )
        assertNotNull(
            ContainerProfileSafety.sanitizeRestoredProfile(
                profile(source = RootfsSource.LocalFile("file:///data/data/com.example/files/rootfs_images/img.tar.gz"))
            )
        )
        assertTrue(ContainerProfileSafety.isSafeProfileId("abc-123_X"))
    }
}
