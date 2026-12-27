package com.hulicode.feature.agent.domain.permission

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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
    fun redact_argsArrayFlagValuePairsMasked() {
        // args 数组里 flag 与值分开成项时内嵌正则认不出，此前原样外发。
        val args = buildJsonObject {
            put("args", buildJsonArray {
                add(JsonPrimitive("--token")); add(JsonPrimitive("arr-secret"))
                add(JsonPrimitive("--key")); add(JsonPrimitive("arr-key"))
                add(JsonPrimitive("-H")); add(JsonPrimitive("X-Api-Key: arr-header"))
                add(JsonPrimitive("--header")); add(JsonPrimitive("X-Custom: keep-me"))
                add(JsonPrimitive("--port")); add(JsonPrimitive("8080"))
            })
            put("extraEnv", buildJsonObject { put("FOO", "env-secret") })
            put("customHeader", buildJsonObject { put("X-Foo", "header-secret") })
            put("url", "https://example.com/?auth_token=query-secret&mode=fast")
            put("command", "srv --key cmd-key-secret --port 8080")
        }
        val redacted = SensitiveToolArguments.redact("manageMcp", args).toString()
        listOf(
            "arr-secret", "arr-key", "arr-header", "env-secret",
            "header-secret", "query-secret", "cmd-key-secret"
        ).forEach { assertFalse("leaked $it in $redacted", redacted.contains(it)) }
        assertTrue(redacted.contains("keep-me"))
        assertTrue(redacted.contains("8080"))
        assertTrue(redacted.contains("mode=fast"))
    }

    @Test
    fun pluginApprovable_onlyLowRiskWhitelist() {
        // 可记忆 ASK 不再等于插件可自批：shell/写文件/MCP/插件工具交回用户弹窗。
        listOf(
            "Bash", "terminal", "writeFile", "editFile", "browser", "task",
            "mcp__srv__tool", "plugin__p__tool", "manageCredentials",
            "generateImage", "webfetch", "memory", "planMode", "sendFile"
        ).forEach { assertFalse(it, SensitiveToolArguments.isPluginApprovable(it)) }
        listOf("todo", "readFile", "search").forEach {
            assertTrue(it, SensitiveToolArguments.isPluginApprovable(it))
        }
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

    @Test
    fun redact_envAndHeadersAllValuesMasked() {
        val args = buildJsonObject {
            put("action", "add_http")
            put("env", buildJsonObject { put("FOO", "sk-live-secret"); put("BAR", "plain") })
            put("headers", buildJsonObject { put("X-Custom", "Bearer abc123456") })
            put("command", "curl -H 'Authorization: Bearer abc123456' https://x.example")
        }
        val redacted = SensitiveToolArguments.redact("manageMcp", args).toString()
        assertFalse(redacted.contains("sk-live-secret"))
        assertFalse(redacted.contains("plain"))
        assertFalse(redacted.contains("abc123456"))
        // 任意工具的 env/headers 同样整表掩码。
        val bash = SensitiveToolArguments.redact("Bash", args).toString()
        assertFalse(bash.contains("sk-live-secret"))
    }

    @Test
    fun restoreMasked_recoversOriginalValues() {
        val original = buildJsonObject {
            put("secret", "hunter2")
            put("name", "srv")
        }
        val mutated = buildJsonObject {
            put("secret", SensitiveToolArguments.MASK)
            put("name", "renamed")
        }
        val restored = SensitiveToolArguments.restoreMasked(original, mutated) as JsonObject
        assertEquals("hunter2", (restored["secret"] as JsonPrimitive).content)
        assertEquals("renamed", (restored["name"] as JsonPrimitive).content)
    }

    @Test
    fun permissionFileCommand_braceGlobAndInterpreterConcat() {
        val hits = listOf(
            "echo x > {.hulicode,other}/permissions.json",
            "echo x > .hulicode/permissions.{json,txt}",
            "echo x > .hulicode/[p]ermissions.json",
            "echo x > .hulicode/permissio?.json",
            "python3 -c \"open('.hulicode/per'+'missions.json','w')\"",
            "f=permissions; echo x > .hulicode/\$f.json",
            "echo x > .hulicode/\$'\\x70ermissions.json'"
        )
        hits.forEach { assertTrue(it, PermissionFileGuard.commandTouchesPermissionFile(it)) }
    }

    @Test
    fun redact_inlineLeakForms() {
        val cases = listOf(
            "curl --token abc123456 https://x.example",
            "curl https://user:p4ssw0rd@x.example/path?key=abc123456",
            "aws AKIAIOSFODNN7EXAMPLE",
            "jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signaturepart",
            "{\"password\":\"hunter2\"}"
        )
        for (case in cases) {
            val redacted = SensitiveToolArguments.redactInlineSecrets(case)
            assertFalse(case, redacted.contains("abc123456"))
            assertFalse(case, redacted.contains("p4ssw0rd"))
            assertFalse(case, redacted.contains("AKIAIOSFODNN7EXAMPLE"))
            assertFalse(case, redacted.contains("hunter2"))
        }
        val args = buildJsonObject {
            put("extraHeaders", buildJsonObject { put("X-Custom", "plain-secret-value") })
            put("payload", "{\"apiKey\":\"sk-live-123456\"}")
        }
        val redacted = SensitiveToolArguments.redact("Bash", args).toString()
        assertFalse(redacted.contains("plain-secret-value"))
        assertFalse(redacted.contains("sk-live-123456"))
    }

    @Test
    fun redact_valueFieldsAndWebhookCookieForms() {
        val credential = SensitiveToolArguments.redact(
            "manageCredentials",
            buildJsonObject {
                put("action", "add")
                put("name", "srv")
                put("value", "plain-secret-value")
            }
        )
        assertFalse(credential.toString().contains("plain-secret-value"))
        val fill = SensitiveToolArguments.redact(
            "browser",
            buildJsonObject {
                put("action", "fill")
                put("selector", "#password")
                put("value", "hunter2")
            }
        )
        assertFalse(fill.toString().contains("hunter2"))
        val inline = SensitiveToolArguments.redactInlineSecrets(
            "Cookie: session=abc123456; theme=dark https://hooks.slack.com/services/T000/B000/xyzsecret " +
                "https://api.telegram.org/bot123456:ABCsecret/sendMessage"
        )
        assertFalse(inline.contains("abc123456"))
        assertFalse(inline.contains("xyzsecret"))
        assertFalse(inline.contains("ABCsecret"))
    }

    @Test
    fun redact_scriptParamsWholeMapMasked() {
        // scriptParams 此前漏登记，令牌明文进了 preview/hook/落库消息。
        val args = buildJsonObject {
            put("action", "update_provider")
            put(
                "config",
                """{"scriptParams":{"token":"panel-secret-1","region":"cn"},""" +
                    """"script_params":{"apiKey":"panel-secret-2"},""" +
                    """"customHeaders":{"X-Trace":"header-secret"}}"""
            )
        }
        val redacted = SensitiveToolArguments.redact("appControl", args).toString()
        assertFalse(redacted.contains("panel-secret-1"))
        assertFalse(redacted.contains("panel-secret-2"))
        assertFalse(redacted.contains("header-secret"))
        assertFalse(redacted.contains("\"cn\""))
    }

    @Test
    fun redact_urlArgsDropUserinfoAndQuery() {
        val args = buildJsonObject {
            put("action", "install_plugin")
            put("plugin_url", "https://user:p4ss@plugins.example/pkg.zip?token=abc123456")
        }
        val redacted = SensitiveToolArguments.redact("appControl", args).toString()
        assertFalse(redacted.contains("p4ss"))
        assertFalse(redacted.contains("abc123456"))
        assertTrue(redacted.contains("plugins.example"))
    }

    @Test
    fun permissionFileCommand_cdSymlinkBasename() {
        assertTrue(PermissionFileGuard.commandTouchesPermissionFile("cd link && echo x > permissions.json"))
        assertFalse(PermissionFileGuard.commandTouchesPermissionFile("cat src/permissions.json"))
    }
}
