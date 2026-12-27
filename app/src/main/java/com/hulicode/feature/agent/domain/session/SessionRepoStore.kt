package com.hulicode.feature.agent.domain.session

import com.hulicode.core.util.FileLogger
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.core.workspace.model.WorkspaceType
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 每个会话的专属仓库目录管理：内部/外部本地工作区下创建 `.hulicode-session-repos/<sessionId>`，
 * 删除会话时只清理这个受控子目录，绝不触碰工作区根目录。
 *
 * 远程 SSH 与插件后端暂不自动创建（没有统一的安全子目录/删除协议），回退到共享工作区。
 */
@Singleton
class SessionRepoStore @Inject constructor() {
    private companion object {
        const val TAG = "SessionRepoStore"
        const val ROOT_DIR = ".hulicode-session-repos"
    }

    fun create(workspace: Workspace?, sessionId: String): String? {
        if (workspace == null) return null
        if (workspace.type == WorkspaceType.REMOTE) return null
        if (workspace.ref.backendInstanceId != "builtin:local-proot") return null
        if (!workspace.available) return null
        val safeId = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        if (safeId.isBlank()) return null
        return runCatching {
            val workspaceDir = File(workspace.path)
            if (!workspaceDir.isDirectory) return@runCatching null
            val repoDir = File(File(workspaceDir, ROOT_DIR), safeId)
            if (!repoDir.exists() && !repoDir.mkdirs()) return@runCatching null
            if (repoDir.isDirectory) repoDir.absolutePath else null
        }.onFailure { FileLogger.w(TAG, "创建会话仓库失败 session=$sessionId", it) }.getOrNull()
    }

    /** 复制会话来创建独立仓库（分叉时保留当前工作树文件）。 */
    fun copyFrom(workspace: Workspace?, sourceRepoPath: String?, sessionId: String): String? {
        val target = create(workspace, sessionId) ?: return null
        if (sourceRepoPath.isNullOrBlank()) return target
        val source = File(sourceRepoPath)
        if (!source.isDirectory) return target
        return runCatching {
            val targetDir = File(target)
            source.copyRecursively(targetDir, overwrite = true)
            target
        }.onFailure { FileLogger.w(TAG, "复制会话仓库失败 session=$sessionId", it) }.getOrNull()
    }

    /** 删除专属仓库；返回是否已确认不存在（拒绝删除/删除失败返回 false，调用方记残留）。 */
    fun delete(repoPath: String?, ownerSessionId: String?): Boolean {
        if (repoPath.isNullOrBlank() || ownerSessionId.isNullOrBlank()) return true
        val path = File(repoPath).absolutePath
        val marker = File.separator + ROOT_DIR + File.separator
        if (!path.contains(marker)) {
            FileLogger.w(TAG, "拒绝删除非会话仓库目录: $repoPath")
            return false
        }
        return runCatching {
            val dir = File(path)
            if (dir.exists()) {
                val canonical = dir.canonicalFile
                // 只允许删除会话仓库容器下的一级子目录，避免路径穿越误删工作区。
                val parent = canonical.parentFile
                // 目录名必须与属主会话 id 的安全化形式一致，防止 repoPath 被篡改指向他人仓库。
                val expectedName = ownerSessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
                if (canonical.name != expectedName) {
                    FileLogger.w(TAG, "拒绝删除属主不匹配的会话仓库: $repoPath owner=$ownerSessionId")
                    return@runCatching false
                }
                if (parent?.name == ROOT_DIR && parent.parentFile?.let { File(it, ROOT_DIR).canonicalFile } == parent) {
                    canonical.deleteRecursively()
                } else {
                    return@runCatching false
                }
            }
            !File(path).exists()
        }.onFailure { FileLogger.w(TAG, "删除会话仓库失败 $repoPath", it) }.getOrDefault(false)
    }
}
