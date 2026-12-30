package com.hulicode.feature.agent.domain.session

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * 一个对话绑定多个仓库时的附加绑定列表编解码与规范化。
 *
 * 主仓库仍是 `ChatSession.repoPath`（AI 的 projectRoot、Git 页默认仓库）；
 * 附加仓库以 JSON 数组文本存在 `chat_sessions.extraRepoPaths` 一列里，
 * 避免为多对多关系再建一张表。附加仓库不归会话所有，解绑/删会话不删文件。
 */
object SessionRepoBindings {

    /** 单个对话最多附加绑定的仓库数（不含主仓库），防列表失控拖慢提示词与 Git 页。 */
    const val MAX_EXTRA_REPOS = 16

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(String.serializer())

    /** 路径列表 → JSON 数组文本；空列表存 null，与旧数据口径一致。 */
    fun encode(paths: List<String>): String? {
        val clean = normalize(paths)
        return if (clean.isEmpty()) null else json.encodeToString(serializer, clean)
    }

    /** JSON 数组文本 → 路径列表；损坏/为空一律回退空列表，绝不让会话读不出来。 */
    fun decode(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val parsed = runCatching { json.decodeFromString(serializer, raw) }.getOrNull()
            ?: return emptyList()
        return normalize(parsed)
    }

    /**
     * 规范化附加绑定列表：去空白/尾斜杠、去重、剔除与主仓库或工作区根相同的路径、封顶数量。
     * 工作区根剔除是因为它本身就是共享工作区，再绑一次没有意义且会让 Git 页出现重复项。
     */
    fun normalize(
        paths: List<String>,
        primaryRepoPath: String? = null,
        workspaceRoot: String? = null
    ): List<String> {
        val primary = primaryRepoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        val root = workspaceRoot?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        return paths.asSequence()
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() && it != primary && it != root }
            .distinct()
            .take(MAX_EXTRA_REPOS)
            .toList()
    }

    /** 全部绑定仓库（主仓库在前）；[extraRepoPaths] 先经 [normalize] 剔除与主仓库重复项。 */
    fun boundPaths(primaryRepoPath: String?, extraRepoPaths: List<String>): List<String> {
        val primary = primaryRepoPath?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        return listOfNotNull(primary) + normalize(extraRepoPaths, primaryRepoPath = primary)
    }
}
