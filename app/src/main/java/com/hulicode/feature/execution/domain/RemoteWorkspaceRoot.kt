package com.hulicode.feature.execution.domain

/**
 * 远程工作区根目录的默认值。**不能用 `~/workspace`**——那是「当前工作区」符号链接占用的路径，
 * 同名会让根目录与链接相撞。
 */
internal const val DEFAULT_REMOTE_WORKSPACE_ROOT = "~/.hulicode/workspaces"

/**
 * 归一化远程工作区根路径。旧版把默认值硬编码为 `/workspace`、`/root/workspace` 或
 * `/home/<用户名>/workspace`（对 home 不在 `/home/<用户名>` 的用户，如 root 的 `/root`，是错的）；
 * `~/workspace` 则是符号链接占用的路径，不能当工作区根（会与链接相撞形成自引用）。
 * 这些残留值与空值一律改回默认值。
 */
internal fun normalizeRemoteWorkspacePath(stored: String?, username: String, host: String = ""): String {
    val v = stored?.trim()?.trimEnd('/').orEmpty()
    val instabox = host.contains("instabox", ignoreCase = true)
    val defaultPath = if (instabox) "/data/home/workspace" else DEFAULT_REMOTE_WORKSPACE_ROOT
    return if (
        v.isEmpty() || v == "/workspace" || v == "/root/workspace" ||
        v == "/home/$username/workspace" || v == "~/workspace" ||
        (instabox && v == DEFAULT_REMOTE_WORKSPACE_ROOT)
    ) {
        defaultPath
    } else {
        v
    }
}
