package com.hulicode.feature.credentials.data

import android.content.Context
import com.hulicode.core.util.FileLogger
import java.io.File

/**
 * 凭据宿主私有目录：`filesDir/credentials-private`，**不**经 PRoot -b 绑定进容器。
 *
 * 此前 git-credentials / 元数据 / 通用凭据都放在绑定目录 `filesDir/hulicode`
 * （容器内 /root/.hulicode），容器内任意进程可直接读走全部 Git token（仅混淆）。
 * 现在真源全部迁到私有目录；容器内 git 经 credential helper 的文件 IPC
 * 按 host 向 App 索取单条凭据（见 CredentialRequestBridge），绑定目录不再落任何令牌文件。
 */
object CredentialPrivateDir {
    private const val TAG = "CredentialPrivateDir"
    const val DIR_NAME = "credentials-private"
    const val LEGACY_DIR_NAME = "hulicode"

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun legacyDir(context: Context): File = File(context.filesDir, LEGACY_DIR_NAME)

    /**
     * 把旧绑定目录里的凭据文件迁到私有目录并删除旧文件。
     * 私有目录已有同名文件时以私有为准，旧文件直接删除（不再暴露给容器）。
     * 返回私有目录下的目标文件。
     */
    fun migrateFromLegacy(context: Context, fileName: String): File {
        val target = File(dir(context), fileName)
        val legacy = File(legacyDir(context), fileName)
        if (legacy.isFile || java.nio.file.Files.isSymbolicLink(legacy.toPath())) {
            runCatching {
                // 旧文件是符号链接时不跟随复制（可能指向宿主其它私有文件），只删链接。
                if (!target.isFile && !java.nio.file.Files.isSymbolicLink(legacy.toPath())) {
                    com.hulicode.core.security.SecureFileIo.writeAtomically(target, legacy.readBytes())
                }
                legacy.delete()
                FileLogger.i(TAG, "凭据文件已迁出容器绑定目录: $fileName")
            }.onFailure {
                FileLogger.w(TAG, "迁移凭据文件失败 $fileName: ${it.message}")
            }
        }
        return target
    }
}
