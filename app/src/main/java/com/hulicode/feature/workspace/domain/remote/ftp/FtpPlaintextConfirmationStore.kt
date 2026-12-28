package com.hulicode.feature.workspace.domain.remote.ftp

import java.io.File

/**
 * 用户对「局域网 FTP 明文降级」的明确确认记录，按 host:port 持久化在
 * app 私有目录。未确认过的目标一律拒绝明文连接（抛
 * [FtpPlaintextConfirmationRequiredException] 由 UI 弹确认框）；
 * 确认只对该 host:port 生效，换主机/端口需重新确认。
 */
class FtpPlaintextConfirmationStore(private val file: File) {

    @Synchronized
    fun isConfirmed(host: String, port: Int): Boolean = load().contains(key(host, port))

    @Synchronized
    fun confirm(host: String, port: Int) {
        val entries = load().toMutableSet()
        if (!entries.add(key(host, port))) return
        file.parentFile?.mkdirs()
        // 先写临时文件再改名，避免中途被杀留半截文件把已有确认全丢。
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(entries.sorted().joinToString("\n") + "\n", Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun load(): Set<String> = runCatching {
        if (!file.isFile) emptySet()
        else file.readLines(Charsets.UTF_8).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    private fun key(host: String, port: Int): String =
        host.trim().lowercase().removeSurrounding("[", "]") + ":" + port
}
