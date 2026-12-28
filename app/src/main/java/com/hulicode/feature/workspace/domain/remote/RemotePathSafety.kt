package com.hulicode.feature.workspace.domain.remote

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 远程目录列表返回的子项名是否可安全拼到父路径下（单段校验）。
 * 恶意/被攻陷的 SFTP/FTP 服务端可返回含 `../`、绝对路径或分隔符的
 * 名称，递归删除/下载直接拼接会越出挂载目录删改远程其它路径。
 */
internal fun isSafeRemoteChildName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." &&
        !name.contains('/') && !name.contains('\\') &&
        !name.contains('\u0000') && name.none { it.isISOControl() }

/**
 * 把下载完成的临时文件原子替换到目标：同目录 rename 覆盖（不先删目标），
 * rename 失败时保留原文件并抛错——此前「先删目标再 rename、失败 copy」
 * 在 copy 中途失败时会丢原文件且留半截文件。
 */
internal fun replaceDownloadedFile(tmp: File, target: File) {
    try {
        Files.move(
            tmp.toPath(), target.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
        )
    } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
        // 同目录 move 理论上同文件系统；退化为普通 move（仍是 rename 语义，
        // 不先删目标），失败则原文件完好、临时文件由调用方清理。
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}
