package com.hulicode.feature.credentials.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.security.SecureFileIo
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
 *
 * 明文驻留上限：每条批准注入只在各自的 [INJECT_TTL_MS] 内有效（逐条计时），
 * 过期后 refresh/init 自动移除该条，需重新批准 use——批准一次不等于永久明文
 * 驻留绑定目录，新注入一条也不会复活/延长其他已过期或将过期的注入。
 *
 * 一次性消费：env 文件末尾带自删行，shell `source` 后立即 unlink 明文文件，
 * 明文只在「批准 → 首次 source」窗口内驻留绑定目录；文件被消费（或被删）
 * 后 refresh/inject 不得按旧注入记录复活明文，需重新批准 use。代价是同一
 * 批准只能支撑一次 source：AI 须在同一条 Bash 命令内 source 并使用，
 * 跨命令再次使用要重新走 use 审批（fail-closed，可恢复）。
 * 注意同 UID 边界不变：容器进程与 App 同 UID 且 proot 伪 root，窗口内
 * 任意容器进程仍可读该文件（/proc/<pid>/environ 同理），600 权限、
 * 5 分钟 TTL 与自删只缩短窗口、不构成隔离；真隔离需容器改独立 UID/
 * 独立进程域或凭据代理（命令经宿主代填、明文不进容器），属架构级
 * 改造，未完成前不得把本机制宣传为容器隔离。
 */
class CredentialEnvFileManager(
    private val envDir: File,
    private val stateDir: File = envDir,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /**
     * 到期清理时取最新凭据全量（重写剩余未过期注入用）；为空时到期只删
     * env 文件与状态（宁可全清，不让明文超期驻留）。生产由 DI 层注入
     * 仓储快照，单测可不传。
     */
    private val credentialsProvider: (() -> List<GenericCredential>)? = null
) {
    private val expiryExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "credential-env-expiry").apply { isDaemon = true }
    }
    private var expiryFuture: java.util.concurrent.ScheduledFuture<*>? = null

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
    private var injected: MutableMap<String, MutableSet<String>> = mutableMapOf()

    /** id -> 该条注入的过期时刻（逐条计时，新注入不延长其他条目）。 */
    private var expiresAtById: MutableMap<String, Long> = mutableMapOf()

    /** id -> 批准时 secret 的 SHA-256：secret 被修改后注入自动撤销，需重新批准。 */
    private var secretHashById: MutableMap<String, String> = mutableMapOf()

    /** 本实例已写出 env 文件且尚未确认其消失：消失即视为已被 source 消费。 */
    private var envFileWritten = false

    init {
        val (loadedInjected, loadedExpiry, loadedHashes) = loadState()
        injected = loadedInjected
        expiresAtById = loadedExpiry
        secretHashById = loadedHashes
        // 启动即清理过期注入的明文，不等下一次 refresh。
        val removedExpired = purgeExpired()
        if (injected.isNotEmpty() && !envFile.exists()) {
            // 上次运行期间 env 文件已被 source 自删（或被删）：注入记录
            // 不得在重启后把明文复活回绑定目录，整批作废需重新批准。
            injected.clear()
            expiresAtById.clear()
            secretHashById.clear()
            stateFile.delete()
        }
        envFileWritten = envFile.exists()
        if (injected.isEmpty()) {
            // 无有效注入记录时绑定目录里的 env 文件一律删除（旧版/伪造/过期残留）。
            envFile.delete()
            if (removedExpired) stateFile.delete()
        }
        scheduleExpiryCleanup()
    }

    /**
     * 按最近一条注入的过期时刻排定时清理：App 持续运行期间到期也自动
     * 移除明文，不等下一次 inject/refresh/重启。每次状态变更后重排。
     */
    @Synchronized
    private fun scheduleExpiryCleanup() {
        expiryFuture?.cancel(false)
        expiryFuture = null
        val nextExpiry = expiresAtById.values.minOrNull() ?: return
        val delayMs = (nextExpiry - nowMs()).coerceAtLeast(0L)
        expiryFuture = expiryExecutor.schedule({
            synchronized(this) {
                val removed = purgeExpired()
                if (removed) {
                    val all = runCatching { credentialsProvider?.invoke() }.getOrNull()
                    if (all != null) {
                        refreshLocked(all)
                    } else if (injected.isEmpty()) {
                        envFile.delete()
                        stateFile.delete()
                    } else {
                        // 取不到最新凭据又仍有未过期注入：整文件删除，
                        // 剩余注入需重新批准，绝不让过期明文继续驻留。
                        injected.clear()
                        expiresAtById.clear()
                        secretHashById.clear()
                        envFile.delete()
                        stateFile.delete()
                    }
                }
                scheduleExpiryCleanup()
            }
        }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** 移除已过期条目，返回是否有移除。 */
    private fun purgeExpired(): Boolean {
        val now = nowMs()
        val expired = injected.keys.filter { (expiresAtById[it] ?: 0L) <= now }
        expired.forEach {
            injected.remove(it)
            expiresAtById.remove(it)
            secretHashById.remove(it)
        }
        return expired.isNotEmpty()
    }

    @Synchronized
    fun inject(credential: GenericCredential, all: List<GenericCredential>) {
        // 先清已消费/过期条目：新注入绝不能复活已 source 自删或已过期的旧注入。
        clearIfConsumed()
        purgeExpired()
        injected.getOrPut(credential.id) { mutableSetOf() } += effectiveEnvVarName(credential, all)
        // 只给本条计时，不延长其他条目的驻留期限。
        expiresAtById[credential.id] = nowMs() + INJECT_TTL_MS
        secretHashById[credential.id] = secretHash(credential.secret)
        refreshLocked(all)
    }

    /** 仓储变更后调用：按最新凭据值重写环境文件，失效（已删除）注入自动清除。 */
    @Synchronized
    fun refresh(all: List<GenericCredential>) {
        // env 文件已被 source 自删时，仓储变更触发的 refresh 不得复活明文。
        clearIfConsumed()
        refreshLocked(all)
    }

    /** env 文件消失（source 自删/被删）即整批作废注入记录，防 refresh 复活。 */
    private fun clearIfConsumed() {
        if (envFileWritten && injected.isNotEmpty() && !envFile.exists()) {
            injected.clear()
            expiresAtById.clear()
            secretHashById.clear()
            stateFile.delete()
        }
        if (!envFile.exists()) envFileWritten = false
    }

    @Synchronized
    fun revoke(): Boolean {
        val existed = envFile.exists() || injected.isNotEmpty()
        injected.clear()
        expiresAtById.clear()
        secretHashById.clear()
        envFile.delete()
        stateFile.delete()
        scheduleExpiryCleanup()
        return existed
    }

    /**
     * 凭据实际导出的变量名：与另一条凭据同名时加 id 摘要后缀，避免后注入者覆盖先注入者。
     * [all] 为仓储全量（碰撞判定不依赖注入顺序，结果稳定）。
     */
    fun effectiveEnvVarName(credential: GenericCredential, all: List<GenericCredential>): String {
        val base = credential.envVarName
        // 除同名外还要防后缀碰撞：每条凭据同时导出 <名>_USERNAME/<名>_SERVER，
        // 另一条名为 x_username 的凭据会与 x 的用户名变量互相覆盖。
        val collides = all.any { other ->
            other.id != credential.id && (
                other.envVarName == base ||
                    other.envVarName == base + "_USERNAME" ||
                    other.envVarName == base + "_SERVER" ||
                    base == other.envVarName + "_USERNAME" ||
                    base == other.envVarName + "_SERVER"
                )
        }
        if (!collides) return base
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(credential.id.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(6).uppercase()
        return "${base}_$digest"
    }

    private fun refreshLocked(all: List<GenericCredential>) {
        // 逐条过期：只移除到期条目，其余未到期注入继续有效。
        purgeExpired()
        val byId = all.associateBy { it.id }
        injected.keys.retainAll(byId.keys)
        // secret 已被修改的条目撤销注入：新明文不自动刷新进绑定目录，
        // 必须重新批准 use 才注入。
        val changed = injected.keys.filter { id ->
            secretHashById[id] != byId[id]?.let { secretHash(it.secret) }
        }
        changed.forEach {
            injected.remove(it)
            expiresAtById.remove(it)
            secretHashById.remove(it)
        }
        expiresAtById.keys.retainAll(injected.keys)
        secretHashById.keys.retainAll(injected.keys)
        if (injected.isEmpty()) {
            envFile.delete()
            stateFile.delete()
            scheduleExpiryCleanup()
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
                    currentNames.none { (otherId, name) ->
                        otherId != id && (
                            name == alias ||
                                name == alias + "_USERNAME" ||
                                name == alias + "_SERVER" ||
                                alias == name + "_USERNAME" ||
                                alias == name + "_SERVER"
                            )
                    }
            }
            aliases += currentNames.getValue(id)
        }
        writeAtomically(envFile, render(injected.mapNotNull { (id, aliases) ->
            byId[id]?.let { it to aliases }
        }))
        envFileWritten = true
        saveState()
        scheduleExpiryCleanup()
    }

    /**
     * 读取注入状态：v5 为逐条过期 + 批准时 secret 摘要
     * （entries[id] = {aliases, expiresAt, secretHash}）。
     * 只认带 HMAC 的 v5；旧版 state 不接管（需重新批准，避免旧明文
     * 在新策略下继续驻留或 secret 修改后自动刷新）。
     */
    private fun loadState(): Triple<
        MutableMap<String, MutableSet<String>>,
        MutableMap<String, Long>,
        MutableMap<String, String>
        > {
        val empty = Triple(
            mutableMapOf<String, MutableSet<String>>(),
            mutableMapOf<String, Long>(),
            mutableMapOf<String, String>()
        )
        if (!stateFile.isFile) return empty
        return runCatching {
            val root = JsonParser.parseString(stateFile.readText()).asJsonObject
            if (root.get("v")?.asInt != 5) return@runCatching empty
            val entries = root.getAsJsonObject("entries") ?: return@runCatching empty
            val mac = root.get("hmac")?.asString.orEmpty()
            if (!MessageDigest.isEqual(
                    mac.toByteArray(Charsets.UTF_8),
                    hmacHex("v5|$entries").toByteArray(Charsets.UTF_8)
                )
            ) return@runCatching empty
            val injected = mutableMapOf<String, MutableSet<String>>()
            val expiry = mutableMapOf<String, Long>()
            val hashes = mutableMapOf<String, String>()
            entries.entrySet().forEach { (id, value) ->
                val obj = value.asJsonObject
                val expiresAt = obj.get("expiresAt")?.asLong ?: return@forEach
                val hash = obj.get("secretHash")?.asString.orEmpty()
                if (hash.isBlank()) return@forEach
                injected[id] = obj.getAsJsonArray("aliases").map { it.asString }
                    .filter { isValidEnvVarName(it) }
                    .toMutableSet()
                expiry[id] = expiresAt
                hashes[id] = hash
            }
            Triple(injected, expiry, hashes)
        }.getOrDefault(empty)
    }

    private fun secretHash(secret: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun saveState() {
        val entries = JsonObject()
        injected.forEach { (id, aliases) ->
            entries.add(id, JsonObject().apply {
                add("aliases", JsonArray().apply { aliases.sorted().forEach { add(it) } })
                addProperty("expiresAt", expiresAtById[id] ?: 0L)
                addProperty("secretHash", secretHashById[id].orEmpty())
            })
        }
        val root = JsonObject().apply {
            addProperty("v", 5)
            add("entries", entries)
            addProperty("hmac", hmacHex("v5|$entries"))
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
        SecureFileIo.writeAtomically(hmacKeyFile, key)
        return key
    }

    private fun writeAtomically(file: File, content: String) {
        // env 文件在容器绑定目录：固定名 tmp 可被预埋符号链接劫持到宿主文件。
        SecureFileIo.writeAtomically(file, content)
    }

    companion object {
        /** 批准注入的明文驻留上限：15 分钟，过期自动删除需重新批准。 */
        const val INJECT_TTL_MS = 5 * 60 * 1000L

        /** 导出变量名白名单：固定前缀 + 大写字母/数字/下划线，杜绝拼 shell。 */
        val ENV_VAR_REGEX = Regex("^HULICODE_CRED_[A-Z0-9_]{1,80}$")

        fun isValidEnvVarName(name: String): Boolean = ENV_VAR_REGEX.matches(name)

        fun render(entries: List<Pair<GenericCredential, Set<String>>>): String {
            fun quoted(value: String) = "'" + value.replace("'", "'\\''") + "'"
            return buildString {
                appendLine("# 由 HuliCode 凭据审批注入，请勿打印或提交此文件；source 后自删，未用则 5 分钟后自动删除，凭据修改后需重新批准")
                entries.forEach { (credential, aliases) ->
                    aliases.sorted().filter { isValidEnvVarName(it) }.forEach { envVar ->
                        appendLine("export $envVar=${quoted(credential.secret)}")
                        appendLine("export ${envVar}_USERNAME=${quoted(credential.username)}")
                        appendLine("export ${envVar}_SERVER=${quoted(credential.server)}")
                    }
                }
                // 一次性消费：source 执行到末行即 unlink 本文件（已打开的
                // fd 不受影响，变量已导出到当前 shell）。路径与
                // sourceCommand 的 ~/.hulicode/credential-env.sh 对齐；
                // HOME 不符时自删落空，明文仍受 15 分钟 TTL 兜底删除。
                appendLine("rm -f -- ~/.hulicode/credential-env.sh")
            }
        }
    }
}
