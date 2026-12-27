package com.hulicode.feature.agent.domain.permission

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionSecurityTest {

    @Test
    fun redact_manageCredentialsSecretMasked() {
        val args = buildJsonObject {
            put("action", "add")
            put("name", "srv")
            put("secret", "hunter2")
        }
        val redacted = SensitiveToolArguments.redact("manageCredentials", args)
        assertEquals(SensitiveToolArguments.MASK, (redacted["secret"] as JsonPrimitive).content)
        assertEquals("srv", (redacted["name"] as JsonPrimitive).content)
        assertFalse(redacted.toString().contains("hunter2"))
    }

    @Test
    fun redact_appControlConfigJsonAndPasswordValueMasked() {
        val config = buildJsonObject {
            put("action", "update_provider")
            put("config", """{"baseUrl":"https://x.example","apiKey":"sk-secret"}""")
        }
        val redactedConfig = SensitiveToolArguments.redact("appControl", config)
        assertFalse(redactedConfig.toString().contains("sk-secret"))
        assertTrue(redactedConfig.toString().contains("x.example"))

        val setting = buildJsonObject {
            put("action", "set_setting")
            put("key", "proxy.password")
            put("value", "p@ss")
        }
        val redactedSetting = SensitiveToolArguments.redact("appControl", setting)
        assertFalse(redactedSetting.toString().contains("p@ss"))
    }

    @Test
    fun redact_manageMcpHeadersMasked() {
        val args = buildJsonObject {
            put("action", "add_http")
            put("headers", buildJsonObject { put("Authorization", "Bearer abc") })
            put("config", "not json with token abc")
        }
        val redacted = SensitiveToolArguments.redact("manageMcp", args)
        assertFalse(redacted.toString().contains("Bearer abc"))
        assertFalse(redacted.toString().contains("token abc"))
    }

    @Test
    fun immutableTools_coverCredentialAndConfigTools() {
        assertTrue(SensitiveToolArguments.isImmutable("manageCredentials"))
        assertTrue(SensitiveToolArguments.isImmutable("manageMcp"))
        assertTrue(SensitiveToolArguments.isImmutable("appControl"))
        assertFalse(SensitiveToolArguments.isImmutable("Bash"))
    }

    @Test
    fun permissionFilePath_canonicalVariants() {
        val hits = listOf(
            ".hulicode/permissions.json",
            "./.hulicode//permissions.json",
            ".hulicode/x/../permissions.json",
            "~/workspace/.hulicode/permissions.json",
            "\$HOME/workspace/.hulicode/./permissions.json",
            ".hulicode%2fpermissions.json",
            "%2ehulicode/permissions.json",
            "C:\\ws\\.hulicode\\permissions.json",
            "/root/workspace/.HULICODE/Permissions.JSON"
        )
        hits.forEach { assertTrue(it, PermissionFileGuard.isPermissionFilePath(it)) }
        assertFalse(PermissionFileGuard.isPermissionFilePath(".hulicode/mcp.json"))
        assertFalse(PermissionFileGuard.isPermissionFilePath("src/permissions.json"))
    }

    @Test
    fun permissionFileCommand_variants() {
        val hits = listOf(
            "echo x > .hulicode/permissions.json",
            "echo x > ./.hulicode//permissions.json",
            "echo x > .hulicode/x/../permissions.json",
            "cd .hulicode && echo x > permissions.json",
            "echo x > .hulicode/permissions.jso''n",
            "cp evil.json .hulicode/permissions.*",
            "d=.hulicode; echo x > \$d/permissions.json",
            "tee .hulicode/permissions.json < evil"
        )
        hits.forEach { assertTrue(it, PermissionFileGuard.commandTouchesPermissionFile(it)) }
        assertFalse(PermissionFileGuard.commandTouchesPermissionFile("ls .hulicode"))
        assertFalse(PermissionFileGuard.commandTouchesPermissionFile("cat src/permissions.json"))
    }
}
