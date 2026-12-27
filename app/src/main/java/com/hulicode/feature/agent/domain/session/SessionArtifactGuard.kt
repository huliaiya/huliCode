package com.hulicode.feature.agent.domain.session

/**
 * 会话产物删除前的归属校验。
 *
 * 产物登记/检查点 CREATE 路径来自工具与历史数据，不能无条件递归删除：
 * 路径若指向工作区根、其祖先、系统目录或会话专属仓库根，删掉会波及共享文件。
 * 这里只做纯路径判定（可单测）；调用方另需确认目标是普通文件才删，
 * 目录一律不递归删（登记的产物本应是新建文件）。
 */
internal object SessionArtifactGuard {

    private val PROTECTED_PREFIXES = listOf(
        "/system", "/vendor", "/proc", "/sys", "/dev", "/data/data", "/data/user"
    )

    /** 归一化：统一分隔符、去掉尾斜杠、折叠 `.`/`..` 段（不访问文件系统，远程路径同样适用）。 */
    fun normalize(path: String): String? {
        val raw = path.trim().replace('\\', '/')
        if (raw.isBlank() || raw.contains('\u0000')) return null
        val absolute = raw.startsWith("/")
        val parts = mutableListOf<String>()
        for (segment in raw.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) return null // 穿越到根之上
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts.add(segment)
            }
        }
        if (parts.isEmpty()) return null
        val joined = parts.joinToString("/")
        return if (absolute) "/$joined" else joined
    }

    /**
     * [path] 是否可作为本会话产物删除。
     * [workspacePath] 为会话工作区根，[ownedRepoPath] 为本会话专属仓库根（其内文件随仓库整删，
     * 不单独删）；两者本身及其祖先一律拒绝。
     */
    fun isDeletableArtifact(path: String, workspacePath: String?, ownedRepoPath: String?): Boolean {
        val normalized = normalize(path) ?: return false
        // 至少两级深度：拒绝 "/foo" 这类顶层路径与相对单文件名。
        if (normalized.trimStart('/').count { it == '/' } < 1) return false
        if (PROTECTED_PREFIXES.any { normalized == it || normalized.startsWith("$it/") }) return false
        for (root in listOfNotNull(workspacePath, ownedRepoPath)) {
            val normalizedRoot = normalize(root) ?: continue
            if (normalized == normalizedRoot) return false
            // 产物是工作区/仓库的祖先目录：删它会连带删掉整个工作区。
            if (normalizedRoot.startsWith("$normalized/")) return false
        }
        // 专属仓库内的文件随仓库目录整删，这里跳过避免重复处理。
        val repo = ownedRepoPath?.let { normalize(it) }
        if (repo != null && normalized.startsWith("$repo/")) return false
        return true
    }
}
