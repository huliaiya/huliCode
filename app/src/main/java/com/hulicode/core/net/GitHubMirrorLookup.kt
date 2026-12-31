package com.hulicode.core.net

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** GitHub 加速镜像的只读来源；由 settings 实现并 Hilt 绑定，core 不依赖具体存储。 */
interface GitHubMirrorLookup {
    /** 当前镜像前缀；空字符串表示直连。 */
    val mirror: Flow<String>

    /**
     * 用户选定的镜像策略。下载更新包等敏感路径必须尊重：
     * DIRECT 只直连、CUSTOM 只用用户填写的镜像，均不得擅自轮换
     * 免费镜像；只有 AUTO 才允许在免费节点间轮换兜底。
     */
    val mode: Flow<GitHubMirrorMode>
        get() = kotlinx.coroutines.flow.flowOf(GitHubMirrorMode.AUTO)

    /**
     * 更新检查/更新包下载专用的镜像候选（按可用性与速度排序）：
     * AUTO 时自动测速免费节点、只返回测通的（最快在前）；
     * CUSTOM 只返回用户填写的镜像；DIRECT/PROXY 返回空（不套镜像，路由由调用方按模式选直连/代理客户端）。
     * 返回空表示镜像都用不了，调用方应自动切换直连。
     */
    suspend fun rankedUpdateMirrors(): List<String> = when (mode.first()) {
        GitHubMirrorMode.DIRECT, GitHubMirrorMode.PROXY -> emptyList()
        GitHubMirrorMode.CUSTOM, GitHubMirrorMode.AUTO ->
            listOf(mirror.first().trim()).filter { it.isNotEmpty() && isValidGitHubMirror(it) }
    }
}
