package com.hulicode.feature.workspace.domain.remote.ftp

import java.io.File
import java.nio.file.Files
import java.util.Base64

/** 一条未到期的 FTP 明文确认（供撤销 UI 列举/比对）。 */
data class FtpPlaintextConfirmation(
    val host: String,
    val port: Int,
    val username: String
)

/**
 * 用户对「局域网 FTP 明文降级」的明确确认记录，按 host:port + 账号
 * （username）持久化：同一服务器换账号登录不复用旧确认，明文口令只
 * 发给用户确认过的那个账号。
 *
 * 调用方必须把 [file] 放在宿主私有目录（HostPrivateDir，容器不可写），
 * 绝不能放在容器绑定目录：容器内代码可预写确认跳过确认、让口令明文
 * 发出。旧绑定目录里的同名文件一律不采信、不迁移（见 RemoteRepository）。
 *
 * 每条确认带有效期（默认 30 天），到期自动失效需重新确认；可经
 * [revoke]/[revokeAll] 撤销（连接编辑页撤销入口、删除/改址/改账号时
 * 由仓库层调用）。
 * 文件格式每行 `host:port<TAB>base64url(username)<TAB>到期毫秒`；
 * 旧版不绑账号的 `host:port<TAB>到期毫秒` 行一律不采信（fail-closed，
 * 升级后需重新确认一次）。key 做严格消毒（拒绝空白/控制字符/分隔符
 * 等注入形态，username 以 base64url 编码落盘防分隔符注入）、条目数
 * 与文件大小有上限、写失败只返回 false 不抛异常崩溃。
 */
class FtpPlaintextConfirmationStore(
    private val file: File,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_TTL_MS: Long = 30L * 24 * 60 * 60 * 1000
        const val MAX_ENTRIES: Int = 64
        private const val MAX_FILE_BYTES: Long = 64L * 1024
        private const val MAX_HOST_LENGTH: Int = 253
        private const val MAX_USERNAME_LENGTH: Int = 128
    }

    @Synchronized
    fun isConfirmed(host: String, port: Int, username: String): Boolean {
        val key = sanitizedKey(host, port, username) ?: return false
        val expiry = load()[key] ?: return false
        return expiry > nowMs()
    }

    /** 记录确认；key 不合法或落盘失败返回 false（不抛异常）。 */
    @Synchronized
    fun confirm(host: String, port: Int, username: String): Boolean {
        val key = sanitizedKey(host, port, username) ?: return false
        val now = nowMs()
        val entries = load().filterValues { it > now }.toMutableMap()
        entries[key] = now + ttlMs
        // 上限：超限时淘汰最早到期的旧条目，保证用户刚确认的能记下。
        while (entries.size > maxEntries) {
            val oldest = entries.entries.minByOrNull { it.value }?.key ?: break
            if (oldest == key) break
            entries.remove(oldest)
        }
        return persist(entries)
    }

    /** 撤销单个 host:port+账号 的确认；无此条目也返回 true（幂等）。 */
    @Synchronized
    fun revoke(host: String, port: Int, username: String): Boolean {
        val key = sanitizedKey(host, port, username) ?: return false
        val now = nowMs()
        val entries = load().filterValues { it > now }.toMutableMap()
        if (entries.remove(key) == null) return true
        return persist(entries)
    }

    @Synchronized
    fun revokeAll(): Boolean = persist(emptyMap())

    /** 未到期的确认条目，供撤销 UI 列举/比对当前连接。 */
    @Synchronized
    fun confirmations(): List<FtpPlaintextConfirmation> {
        val now = nowMs()
        return load().filterValues { it > now }.keys.mapNotNull { key ->
            val parts = key.split('\t')
            if (parts.size != 2) return@mapNotNull null
            val sep = parts[0].lastIndexOf(':')
            if (sep <= 0) return@mapNotNull null
            val port = parts[0].substring(sep + 1).toIntOrNull()
                ?: return@mapNotNull null
            val username = decodeUsername(parts[1]) ?: return@mapNotNull null
            FtpPlaintextConfirmation(parts[0].substring(0, sep), port, username)
        }
    }

    private fun persist(entries: Map<String, Long>): Boolean = runCatching {
        val parent = file.parentFile ?: return false
        parent.mkdirs()
        if (entries.isEmpty()) {
            if (Files.isSymbolicLink(file.toPath()) || file.exists()) file.delete()
            return true
        }
        // 目标处预埋符号链接时先删链接再写，绝不跟随到私有目录外。
        if (Files.isSymbolicLink(file.toPath())) file.delete()
        val text = entries.entries.sortedBy { it.key }
            .joinToString("\n") { "${it.key}\t${it.value}" } + "\n"
        // 先写临时文件再改名，避免中途被杀留半截文件把已有确认全丢。
        val tmp = File(parent, file.name + ".tmp")
        if (Files.isSymbolicLink(tmp.toPath())) tmp.delete()
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            // rename 失败（如目标被占用）：删目标再重试一次，仍失败清临时文件。
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return false
            }
        }
        true
    }.getOrDefault(false)

    private fun load(): Map<String, Long> = runCatching {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return emptyMap()
        if (file.length() > MAX_FILE_BYTES) return emptyMap()
        val result = LinkedHashMap<String, Long>()
        file.readLines(Charsets.UTF_8).take(maxEntries * 4).forEach { line ->
            val parts = line.trim().split('\t')
            // 只认绑账号的三段新格式；旧两段格式（不绑账号）不采信。
            if (parts.size != 3) return@forEach
            val expiry = parts[2].trim().toLongOrNull() ?: return@forEach
            // 逐行复验 key 消毒：文件被篡改写入的注入形态行不采信。
            val hostPort = parts[0].trim()
            val sep = hostPort.lastIndexOf(':')
            if (sep <= 0) return@forEach
            val port = hostPort.substring(sep + 1).toIntOrNull() ?: return@forEach
            val username = decodeUsername(parts[1].trim()) ?: return@forEach
            val key = sanitizedKey(hostPort.substring(0, sep), port, username)
                ?: return@forEach
            if (key == "$hostPort\t${parts[1].trim()}" && result.size < maxEntries) {
                result[key] = expiry
            }
        }
        result
    }.getOrDefault(emptyMap())

    /**
     * 消毒后的 `host:port<TAB>base64url(username)` key；不合法返回 null。
     * host 只允许主机名/IP 字面量字符（字母数字与 `. - _ : %`，% 为 IPv6
     * zone id），拒绝空白、控制字符、路径分隔符与换行注入；端口
     * 1..65535；username 非空、限长且无控制字符（大小写敏感，原样绑定）。
     */
    private fun sanitizedKey(host: String, port: Int, username: String): String? {
        if (port !in 1..65535) return null
        val h = host.trim().lowercase().removeSurrounding("[", "]").removeSuffix(".")
        if (h.isEmpty() || h.length > MAX_HOST_LENGTH) return null
        if (h.startsWith(".") || h.startsWith("-") || h.contains("..")) return null
        if (!h.all { it.isLetterOrDigit() || it in ".-_:%" }) return null
        val user = username.trim()
        if (user.isEmpty() || user.length > MAX_USERNAME_LENGTH) return null
        if (user.any { it.isISOControl() }) return null
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(user.toByteArray(Charsets.UTF_8))
        return "$h:$port\t$encoded"
    }

    private fun decodeUsername(encoded: String): String? = runCatching {
        if (encoded.isEmpty() || encoded.length > MAX_USERNAME_LENGTH * 2) return null
        String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
            .takeIf { it.isNotBlank() }
    }.getOrNull()
}
