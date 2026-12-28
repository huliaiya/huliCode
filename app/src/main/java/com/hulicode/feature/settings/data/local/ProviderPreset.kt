package com.hulicode.feature.settings.data.local

/**
 * 供应商预设：新建供应商时预填名称、类型、Base URL 与模型列表。
 *
 * 仅作表单预填与预设搜索匹配用，不含任何密钥；免注册免费额度等
 * 厂商档案走 ProviderCatalog / ProviderProfile。
 */
data class ProviderPreset(
    val id: String,
    val name: String,
    val type: String,
    val baseUrl: String,
    val tags: List<String> = emptyList(),
    val badge: String? = null,
    val models: List<String> = emptyList()
)
