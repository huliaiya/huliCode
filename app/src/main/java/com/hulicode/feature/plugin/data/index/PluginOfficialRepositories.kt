package com.hulicode.feature.plugin.data.index

import java.net.URI

/**
 * 官方插件判定双钉扎：索引来源必须是宿主内置官方源（id 与地址都与常量一致），
 * 且插件源码仓库归属官方 GitHub owner。自定义索引即使把 repository 指向
 * 官方 owner 的仓库，也不得标官方、不得跳过手输仓库确认。
 */
object PluginOfficialRepositories {
    val GITHUB_OWNERS = setOf("jieapi")

    /** 来源是否为宿主钉扎的官方索引（自定义源冒充官方 id/地址都不算）。 */
    fun isOfficialSource(source: PluginIndexSource): Boolean =
        source.official &&
            source.id == PluginIndexDefaults.OFFICIAL_ID &&
            source.indexUrl == PluginIndexDefaults.OFFICIAL_URL

    /** 官方插件 = 官方索引来源 + 官方 owner 仓库，缺一不可。 */
    fun isOfficial(source: PluginIndexSource, repository: String): Boolean =
        isOfficialSource(source) && ownerOf(repository) in GITHUB_OWNERS

    fun ownerOf(repository: String): String? {
        val uri = runCatching { URI(repository) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "github.com") return null
        val segments = uri.path.trim('/').split('/')
        if (segments.size != 2 || segments.any { it.isBlank() }) return null
        return segments[0].lowercase()
    }

    /** 仅 owner 判定，不代表官方插件；展示/安装判定请用带来源的 [isOfficial]。 */
    fun isOfficialOwner(repository: String): Boolean = ownerOf(repository) in GITHUB_OWNERS
}
