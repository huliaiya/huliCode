package com.hulicode.core.net

import kotlinx.coroutines.flow.Flow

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
}
