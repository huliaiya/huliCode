package com.hulicode.feature.credentials.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.feature.credentials.domain.model.GenericCredential
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 已批准注入的通用凭据环境文件管理。
 *
 * 安全边界：[envDir] 是容器绑定目录（/root/.hulicode），容器内任意进程可读写；
 * [stateDir] 必须是宿主私有目录（不绑定进容器）。注入状态（哪些凭据被批准注入）
 * 只存 [stateDir] 并带 HMAC 签名，容器无法伪造 state 把未批准凭据注入环境文件；
 * 旧版无签名 state 与旧版 env 文件一律不自动接管信任（需重新批准 use）。
 * 变量名写入 shell 前逐个按正则校验，非法别名直接丢弃，杜绝拼 shell 注入。
 *
 * 仓储任何变更都按最新值重写环境文件；重命名后旧变量名保留为别名指向新值；
 * 删除的凭据自动移除注入。两条凭据变量名碰撞时后到者加 id 摘要后缀区分。
 */
class CredentialEnvFileManager(
    private val envDir: File,
    private val stateDir: File = envDir
) {

    private val envFile: File get() = File(envDir, "credential-env.sh")
    private val stateFile: File get() = File(stateDir, "credential-env-state.json")
    private val hmacKeyFile: File get() = File(stateDir, "credential-env-hmac.key")

    init {
        // 旧版 state 放在绑定目录且无签名：直接删除，不接管信任（已注入的需重新批准）。
        if (stateDir != envDir) {
            runCatching { File(envDir, "credential-env-state.json").delete() }
        }
    }

    /** id -> 该凭据历次环境变量名（当前名 + 重命名前的旧名别名）。 */
    private var injected: MutableMap<String, MutableSet<String>> = loadState()

    @Synchronized
    fun inject(credential: GenericCredential, all: List<GenericCredential>) {
        injected.getOrPut(credential.id) { mutableSetOf() } += effectiveEnvVarName(credential, all)
        refreshLocked(all)
    }

    /** 仓储变更后调用：按最新凭据值重写环境文件，失效（已删除）注入自动清除。 */
    @Synchronized
    fun refresh(all: List<GenericCredential>) {
        refreshLocked(all)
    }

    @Synchronized
    fun revoke(): Boolean {
        val existed = envFile.exists() || injected.isNotEmpty()
        injected.clear()
        envFile.delete()
        stateFile.delete()
        return existed
    }

    /**
     * 凭据实际导出的变量名：与另一条凭据同名时加 id 摘要后缀，避免后注入者覆盖先注入者。
     * [all] 为仓储全量（碰撞判定不依赖注入顺序，结果稳定）。
     */
    fun effectiveEnvVarName(credential: GenericCredential, all: List<GenericCredential>): String {
        val base = credential.envVarName
        val collides = all.any { it.id != credential.id && it.envVarName == base }
        if (!collides) return base
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(credential.id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(6).uppercase()
        return "${base}_$digest"
    }

    private fun refreshLocked(all: List<GenericCredential>) {
        val byId = all.associateBy { it.id }
        injected.keys.retainAll(byId.keys)
        if (injected.isEmpty()) {
            envFile.delete()
            stateFile.delete()
            return
        }
        // 当前变量名入别名集：重命名后新旧名都导出最新值。
        // 别名若与另一条已注入凭据的当前名冲突则丢弃，防止别名劫持他人变量。
        val currentNames = injected.keys.mapNotNull { byId[it] }
            .associate { it.id to effectiveEnvVarName(it, all) }
        injected.forEach { (id, aliases) ->
            val cred = byId[id] ?: return@forEach
            aliases.retainAll { alias ->
                isValidEnvVarName(alias) &&
                    currentNames.none { (otherId, name) -> otherId != id && name == alias }
            }
            aliases += currentNames.getValue(id)
        }
        writeAtomically(envFile, render(injected.mapNotNull { (id, aliases) ->
            byId[id]?.let { it to aliases }
        }))
        saveState()
    }

    private fun loadState(): MutableMap<String, MutableSet<String>> {
        if (!stateFile.isFile) return mutableMapOf()
        return runCatching {
            val root = JsonParser.parseString(stateFile.readText()).asJsonObject
            // 只认带 HMAC 的 v2 格式；旧版无签名 state 不接管（容器可伪造）。
            if (root.get("v")?.asInt != 2) return@runCatching mutableMapOf()
            val entries = root.getAsJsonObject("entries") ?: return@runCatching mutableMapOf()
            val mac = root.get("hmac")?.asString.orEmpty()
            if (!MessageDigest.isEqual(mac.toByteArray(Charsets.UTF_8), hmacHex(entries.toString()).toByteArray(Charsets.UTF_8))) {
                return@runCatching mutableMapOf()
            }
            val map = mutableMapOf<String, MutableSet<String>>()
            entries.entrySet().forEach { (id, value) ->
                map[id] = value.asJsonArray.map { it.asString }
                    .filter { isValidEnvVarName(it) }
                    .toMutableSet()
            }
            map
        }.getOrDefault(mutableMapOf())
    }

    private fun saveState() {
        val entries = JsonObject()
        injected.forEach { (id, aliases) ->
            entries.add(id, JsonArray().apply { aliases.sorted().forEach { add(it) } })
        }
        val root = JsonObject().apply {
            addProperty("v", 2)
            add("entries", entries)
            addProperty("hmac", hmacHex(entries.toString()))
        }
        writeAtomically(stateFile, root.toString())
    }

    private fun hmacHex(payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacKey(), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** HMAC 密钥只存宿主私有目录；不存在时随机生成。 */
    private fun hmacKey(): ByteArray {
        if (hmacKeyFile.isFile) {
            val existing = runCatching { hmacKeyFile.readBytes() }.getOrNull()
            if (existing != null && existing.size >= 32) return existing
        }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        stateDir.mkdirs()
        val tmp = File(stateDir, hmacKeyFile.name + ".tmp")
        tmp.writeBytes(key)
        if (hmacKeyFile.exists()) hmacKeyFile.delete()
        if (!tmp.renameTo(hmacKeyFile)) {
            hmacKeyFile.writeBytes(key)
            tmp.delete()
        }
        runCatching { hmacKeyFile.setReadable(true, true); hmacKeyFile.setWritable(true, true) }
        return key
    }

    private fun writeAtomically(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            file.writeText(content)
            tmp.delete()
        }
        runCatching { file.setReadable(true, true); file.setWritable(true, true) }
    }

    companion object {
        /** 导出变量名白名单：固定前缀 + 大写字母/数字/下划线，杜绝拼 shell。 */
        val ENV_VAR_REGEX = Regex("^HULICODE_CRED_[A-Z0-9_]{1,80}$")

        fun isValidEnvVarName(name: String): Boolean = ENV_VAR_REGEX.matches(name)

        fun render(entries: List<Pair<GenericCredential, Set<String>>>): String {
            fun quoted(value: String) = "'" + value.replace("'", "'\\''") + "'"
            return buildString {
                appendLine("# 由 HuliCode 凭据审批注入，请勿打印或提交此文件；凭据修改后自动刷新，重新 source 即为最新值")
                entries.forEach { (credential, aliases) ->
                    aliases.sorted().filter { isValidEnvVarName(it) }.forEach { envVar ->
                        appendLine("export $envVar=${quoted(credential.secret)}")
                        appendLine("export ${envVar}_USERNAME=${quoted(credential.username)}")
                        appendLine("export ${envVar}_SERVER=${quoted(credential.server)}")
                    }
                }
            }
        }
    }
}
