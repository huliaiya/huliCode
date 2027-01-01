package com.hulicode.feature.settings.presentation.component

import com.hulicode.R
import com.hulicode.core.plugin.PluginPage
import com.hulicode.core.plugin.PluginUiSlots
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig

/**
 * 设置搜索索引条目：标题、说明与关键词全部参与匹配；点击后跳转到对应分区或弹层。
 *
 * 匹配规则：查询先归一化（全角转半角、大小写、标点/空白含 U+3000 作分隔符）再分词，
 * 每个词都必须命中标题/说明/关键词之一（AND）；纯 ASCII 词要求词首命中、短词还要求词尾边界，
 * 避免 log 误报 login，mcp/api/github 等完整词命中不受影响。score 给出排序分，0 表示不命中。
 */
internal data class SettingsSearchItem(
    val title: String,
    val subtitle: String,
    val keywords: String,
    /** 跳转后在目标页要高亮定位的设置行标题；分区/弹层入口为 null。 */
    val focusTitle: String? = null,
    /** 一级分区/分组条目：排序时适当加权，排在同名具体设置项前面。 */
    val isSection: Boolean = false,
    val onClick: () -> Unit
) {
    // 归一化字段在构建时算好，查询时不再重复处理/编译正则。
    private val normalizedTitle: String = normalize(title)
    private val normalizedSubtitle: String = normalize(subtitle)
    private val normalizedKeywords: String = normalize(keywords)
    private val compactTitle: String = normalizedTitle.filter { it.isLetterOrDigit() }

    fun matches(query: String): Boolean = score(query) > 0

    fun score(query: String): Int = score(tokenize(query))

    fun score(tokens: List<String>): Int {
        if (tokens.isEmpty()) return 0
        var total = if (isSection) SECTION_BONUS else 0
        for (token in tokens) {
            total += when {
                token == compactTitle -> TITLE_EXACT_SCORE
                compactTitle.startsWith(token) && !isShortAsciiPrefix(token, compactTitle) ->
                    TITLE_PREFIX_SCORE
                tokenMatches(normalizedTitle, token) -> TITLE_CONTAINS_SCORE
                tokenMatches(normalizedKeywords, token) -> KEYWORDS_SCORE
                tokenMatches(normalizedSubtitle, token) -> SUBTITLE_SCORE
                // 单词查询允许跨字段拼接命中（如「运行中发送」拼标题+关键词），多词已按 AND 处理。
                tokens.size == 1 && token.length >= 2 && !isShortAscii(token) &&
                    (compactTitle + normalizedSubtitle.filter { it.isLetterOrDigit() } +
                        normalizedKeywords.filter { it.isLetterOrDigit() }).contains(token) ->
                    CONCAT_SCORE
                else -> return 0
            }
        }
        // 整串与标题越接近越靠前：精确 > 前缀 > 包含。
        val joined = tokens.joinToString("")
        total += when {
            joined == compactTitle -> WHOLE_EXACT_BONUS
            compactTitle.startsWith(joined) -> WHOLE_PREFIX_BONUS
            compactTitle.contains(joined) -> WHOLE_CONTAINS_BONUS
            else -> 0
        }
        return total
    }

    companion object {
        private const val SECTION_BONUS = 15
        private const val TITLE_EXACT_SCORE = 100
        private const val TITLE_PREFIX_SCORE = 80
        private const val TITLE_CONTAINS_SCORE = 60
        private const val KEYWORDS_SCORE = 40
        private const val SUBTITLE_SCORE = 25
        private const val CONCAT_SCORE = 20
        private const val WHOLE_EXACT_BONUS = 50
        private const val WHOLE_PREFIX_BONUS = 30
        private const val WHOLE_CONTAINS_BONUS = 15

        /** 全角转半角（含 U+3000 全角空格）、转小写；标点保留，作分词分隔符。 */
        internal fun normalize(text: String): String {
            val builder = StringBuilder(text.length)
            for (ch in text) {
                builder.append(
                    when {
                        ch == '\u3000' -> ' '
                        ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                        else -> ch
                    }.lowercaseChar()
                )
            }
            return builder.toString()
        }

        /** 按空白与标点分词；「超级岛 悬浮」「api-key」都拆成多个词做 AND。 */
        internal fun tokenize(query: String): List<String> {
            val tokens = ArrayList<String>()
            val current = StringBuilder()
            for (ch in normalize(query)) {
                if (ch.isLetterOrDigit()) current.append(ch)
                else if (current.isNotEmpty()) {
                    tokens += current.toString()
                    current.clear()
                }
            }
            if (current.isNotEmpty()) tokens += current.toString()
            return tokens
        }

        /**
         * 单词在归一化字段中的命中：中文/混合词子串命中；纯 ASCII 字母数字词要求词首命中
         * （前一字符不是 ASCII 字母数字），log 不再命中 login，mcp/api/github 照常命中。
         */
        private fun isShortAscii(token: String): Boolean =
            token.length < 4 && token.all { it.code < 128 && it.isLetterOrDigit() }

        /** 短 ASCII 词只是标题首词的前缀（如 log 之于 Login）时不算标题前缀命中。 */
        private fun isShortAsciiPrefix(token: String, compactTitle: String): Boolean =
            isShortAscii(token) && compactTitle.length > token.length &&
                compactTitle[token.length].let { it.code < 128 && it.isLetterOrDigit() }

        private fun tokenMatches(field: String, token: String): Boolean {
            if (field.isEmpty() || token.isEmpty()) return false
            if (!token.all { it.code < 128 && it.isLetterOrDigit() }) return field.contains(token)
            var index = field.indexOf(token)
            while (index >= 0) {
                val before = if (index == 0) null else field[index - 1]
                val afterIndex = index + token.length
                val after = if (afterIndex >= field.length) null else field[afterIndex]
                val wordStart = before == null || !(before.code < 128 && before.isLetterOrDigit())
                // 短 ASCII 词（log/git）还要求词尾边界，避免误报 login/github；
                // 长词允许前缀命中（back 命中 backup），mcp/api 等完整词照常命中。
                val wordEnd = after == null || !(after.code < 128 && after.isLetterOrDigit()) ||
                    token.length >= 4
                if (wordStart && wordEnd) return true
                index = field.indexOf(token, index + 1)
            }
            return false
        }
    }
}

internal data class SettingsCatalogArgs(
    val onOpenTerminalSettingsSheet: () -> Unit,
    val onOpenBackgroundSheet: () -> Unit,
    val onOpenLanguageSheet: () -> Unit,
    val onOpenManual: () -> Unit,
    val onRerunOnboarding: () -> Unit,
    /** 已配置供应商：供应商名与模型名动态进入搜索索引。 */
    val providers: List<AIProviderConfig> = emptyList(),
    val pluginPages: List<PluginPage>,
    val pluginLanguageTag: String,
    val onOpenPluginPage: (PluginPage) -> Unit,
    /** 打开分区；第二个参数非空时表示要聚焦高亮的设置行标题（来自搜索命中具体设置项）。 */
    val onOpen: (SettingsSection, String?) -> Unit
)

/**
 * 设置目录单一数据源：菜单与搜索共用同一份条目，避免「菜单有、搜索搜不到」。
 * 页面内具体设置项也进入索引，点击跳转到其所属分区；插件设置页动态追加。
 *
 * 非 Composable：字符串经 [resolveString] 解析（调用方按当前
 * Configuration 构造），索引可 remember 缓存、只在供应商/插件/
 * 语言变化时重建，不再每次重组全量重建五百余条并重复归一化。
 */
internal fun settingsSearchItems(
    args: SettingsCatalogArgs,
    resolveString: (Int) -> String
): List<SettingsSearchItem> {
    val onOpen = args.onOpen
    val items = ArrayList<SettingsSearchItem>()

    // 分区所属菜单分组（与 SettingsMenu 的分组一致）：subtitle 显示分组名，keywords 含分组中英名。
    fun groupOf(section: SettingsSection): Pair<Int, String> = when (section) {
        SettingsSection.General, SettingsSection.MemoryManagement, SettingsSection.SuperIsland,
        SettingsSection.Appearance, SettingsSection.ThemePacks ->
            R.string.settings_category_general to "通用设置 general"
        SettingsSection.Providers, SettingsSection.ProviderEditor, SettingsSection.DefaultModels,
        SettingsSection.Mcp, SettingsSection.Credentials, SettingsSection.ImBridge,
        SettingsSection.GroupChat, SettingsSection.Skills, SettingsSection.Prompts,
        SettingsSection.PromptDetail, SettingsSection.PromptEditor, SettingsSection.SkillDetail,
        SettingsSection.SkillEditor, SettingsSection.SubAgents, SettingsSection.SubAgentSettings,
        SettingsSection.SubAgentDetail, SettingsSection.SubAgentEditor, SettingsSection.Plugins,
        SettingsSection.PluginDetail, SettingsSection.PluginStoreDetail,
        SettingsSection.PluginDevDetail, SettingsSection.PluginPage ->
            R.string.settings_category_ai to "AI配置 ai configuration"
        SettingsSection.Container, SettingsSection.ContainerDownloads, SettingsSection.Proxy,
        SettingsSection.RemoteServers ->
            R.string.settings_category_environment to "运行环境 environment"
        SettingsSection.Permissions, SettingsSection.AppPermissions, SettingsSection.BackgroundRun,
        SettingsSection.Push ->
            R.string.settings_category_permissions to "权限与后台 permissions background"
        SettingsSection.SessionManagement, SettingsSection.SessionDetail, SettingsSection.TokenStats,
        SettingsSection.Storage, SettingsSection.Backup, SettingsSection.Log ->
            R.string.settings_category_data to "数据与诊断 data diagnostics"
        else -> R.string.settings_category_help to "帮助与关于 help about"
    }

    fun section(titleRes: Int, section: SettingsSection, keywords: String = "") {
        val title = resolveString(titleRes)
        val (groupRes, groupKeywords) = groupOf(section)
        items += SettingsSearchItem(
            title = title,
            subtitle = resolveString(groupRes),
            keywords = "$title $keywords $groupKeywords",
            isSection = true,
            onClick = { if (section == SettingsSection.Menu) Unit else onOpen(section, null) }
        )
    }

    /** 菜单分组标题本身也可搜：点击跳该组第一个入口。 */
    fun groupEntry(titleRes: Int, keywords: String, firstTitleRes: Int, onClick: () -> Unit) {
        val title = resolveString(titleRes)
        items += SettingsSearchItem(
            title = title,
            subtitle = resolveString(firstTitleRes),
            keywords = "$title 分组 category $keywords",
            isSection = true,
            onClick = onClick
        )
    }

    /**
     * 页内具体设置项。focus=false 用于标题不是设置行原文的项（编辑层字段、分类名等），
     * 点击只跳分区不高亮，避免高亮到同名行。
     */
    fun entry(
        titleRes: Int,
        descRes: Int?,
        section: SettingsSection,
        keywords: String = "",
        focus: Boolean = true
    ) {
        val title = resolveString(titleRes)
        val desc = descRes?.let { resolveString(it) }.orEmpty()
        val sectionTitle = resolveString(section.titleRes)
        items += SettingsSearchItem(
            title = title,
            subtitle = listOf(sectionTitle, desc).filter { it.isNotBlank() }.joinToString(" · "),
            keywords = "$title $desc $sectionTitle $keywords",
            focusTitle = title.takeIf { focus },
            onClick = { onOpen(section, title.takeIf { focus }) }
        )
    }

    /** 标题带格式符（字号 %1$d%%）等无法直接登记的项：自定义标题，只跳分区。 */
    fun customEntry(title: String, section: SettingsSection, keywords: String = "") {
        val sectionTitle = resolveString(section.titleRes)
        items += SettingsSearchItem(
            title = title,
            subtitle = sectionTitle,
            keywords = "$title $sectionTitle $keywords",
            onClick = { onOpen(section, null) }
        )
    }

    /** 弹层内部项：标题为弹层里的行标题，点击打开对应弹层。 */
    fun sheetEntry(
        titleRes: Int,
        descRes: Int?,
        sheetTitleRes: Int,
        keywords: String,
        onClick: () -> Unit
    ) {
        val title = resolveString(titleRes)
        val desc = descRes?.let { resolveString(it) }.orEmpty()
        val sheetTitle = resolveString(sheetTitleRes)
        items += SettingsSearchItem(
            title = title,
            subtitle = listOf(sheetTitle, desc).filter { it.isNotBlank() }.joinToString(" · "),
            keywords = "$title $desc $sheetTitle $keywords",
            onClick = onClick
        )
    }

    // 一级分区入口（含分组标题，保证按分组名也能搜到）
    section(R.string.settings_general, SettingsSection.General, "通用 偏好 设置 general tongyong tongyongshezhi ty tys 远端系统负载 远端 系统负载 轮询 polling remote load 循环防护 频率惩罚 存在惩罚 frequency presence penalty")
    section(R.string.settings_memory_management, SettingsSection.MemoryManagement, "记忆 全局 会话 项目 memory global session project jiyi jiyiguanli jy jygl")
    section(R.string.settings_super_island, SettingsSection.SuperIsland, "超级岛 流体云 悬浮窗 小狐狸 super island fluid cloud floating fox chaojidao cjd tongzhi tz")
    section(R.string.settings_theme_title, SettingsSection.Appearance, "主题 外观 深色 浅色 dark light 跟随系统 动态颜色 字体 字号 行高 隐藏个人背景图 隐藏 个人背景图 theme appearance font zhuti waiguan zt wg")
    section(R.string.settings_providers, SettingsSection.Providers, "供应商 厂商 api key provider vendor model gongyingshang gys moxing mx")
    section(R.string.settings_default_models, SettingsSection.DefaultModels, "默认模型 default model morenmoxing mrmx moren mr moxing mx")
    section(R.string.settings_mcp, SettingsSection.Mcp, "mcp 工具 server gongju gj fuwuqi fwq")
    section(R.string.settings_credentials_management, SettingsSection.Credentials, "凭证 凭据 git github gitlab gitee 一键授权 credential token pingzheng pingzhengguanli pz pzgl")
    section(R.string.settings_im_bridge, SettingsSection.ImBridge, "qq 微信 飞书 钉钉 桥接 bridge qiaojie qj xiaoxiqiaojie xxqj")
    section(R.string.settings_group_chat, SettingsSection.GroupChat, "ai 群聊 智能体 指挥官 默认模型 底部导航 群聊入口 最大并发 concurrent group chat agent qunliao ql zhinengti znt qunliaozhinengti qlznt")
    section(R.string.settings_skills, SettingsSection.Skills, "技能 skill jineng jn")
    section(R.string.settings_subagents, SettingsSection.SubAgents, "子代理 subagent zidaili zdl")
    section(R.string.settings_subagent_settings, SettingsSection.SubAgentSettings, "子代理 设置 subagent zidaili zidailishezhi zdl zdlsz")
    section(R.string.settings_plugins, SettingsSection.Plugins, "插件 商店 beta 测试版 开发者侧载 开发者 侧载 sideload 自定义插件源 商店源 插件源 plugin store chajian cj")
    section(R.string.prompts_title, SettingsSection.Prompts, "提示词 prompt tishici tsc")
    section(R.string.settings_container, SettingsSection.Container, "容器 镜像 执行模式 本地容器 远程ssh 远程 ssh 插件后端 execution container image instabox rongqi rq jingxiang jx")
    section(R.string.proxy_title, SettingsSection.Proxy, "代理 网络 socks5 http https proxy github 镜像 daili dl")
    section(R.string.settings_remote_servers, SettingsSection.RemoteServers, "远程 服务器 连接 同步 挂载 ssh sftp ftp 用户名 密码 username password remote server sync mount yuancheng yuanchengfuwuqi yc ycfwq fuwuqi fwq")
    section(R.string.settings_permissions, SettingsSection.Permissions, "权限 permission 工具 授权 quanxian qx")
    section(R.string.settings_app_permissions, SettingsSection.AppPermissions, "应用 权限 app permission yingyongquanxian yyqx yingyong yy quanxian qx")
    section(R.string.settings_category_background, SettingsSection.BackgroundRun, "后台 运行 保活 通知 background houtai houtaiyunxing ht htyx tongzhi tz")
    section(R.string.settings_push_title, SettingsSection.Push, "推送 通知 push notification webhook smtp tuisong ts tongzhi tz")
    section(R.string.settings_session_management, SettingsSection.SessionManagement, "会话 管理 session huihua huihuaguanli hh hhgl")
    section(R.string.settings_token_stats_title, SettingsSection.TokenStats, "token 统计 用量 usage tongji tj yongliang yl")
    section(R.string.settings_storage, SettingsSection.Storage, "存储 空间 清理 缓存 storage clean cache cunchu cc kongjian kj")
    section(R.string.settings_backup, SettingsSection.Backup, "备份 恢复 还原 导出 导入 自动备份 自动备份口令 口令 明文风险 明文 风险 上次备份 网络备份 backup restore export import beifen bf")
    section(R.string.settings_log, SettingsSection.Log, "日志 崩溃 诊断 ai请求 log crash debug diagnostics rizhi rz")
    section(R.string.settings_sponsor, SettingsSection.Sponsor, "赞助 爱发电 sponsor zanzhu zz")
    section(R.string.settings_about, SettingsSection.About, "关于 更新 更新通道 stable latest 稳定版 最新版 about update guanyu gy gengxin gx")
    section(R.string.appearance_pack_title, SettingsSection.ThemePacks, "主题包 图标 隐藏个人背景图 隐藏 个人背景图 theme pack zhutibao ztb")
    section(R.string.container_download_image, SettingsSection.ContainerDownloads, "下载 镜像 image download xiazai xiazaijingxiang xz xzjx jingxiang jx")

    // 弹层/动作入口（分组名已通过各分区条目的 subtitle 参与匹配）
    items += SettingsSearchItem(title = resolveString(R.string.terminal_settings_title), subtitle = resolveString(R.string.settings_category_general), keywords = "终端 terminal zhongduan zd", onClick = args.onOpenTerminalSettingsSheet)
    items += SettingsSearchItem(title = resolveString(R.string.settings_background_image), subtitle = resolveString(R.string.settings_category_general), keywords = "背景 图片 透明度 隐藏个人背景图 background opacity beijingtu bjt beijing bj", onClick = args.onOpenBackgroundSheet)
    items += SettingsSearchItem(title = resolveString(R.string.settings_language), subtitle = resolveString(R.string.settings_category_general), keywords = "语言 简体中文 繁體中文 简体 繁体 english 中文 language yuyan yy", onClick = args.onOpenLanguageSheet)
    items += SettingsSearchItem(title = resolveString(R.string.settings_user_guide), subtitle = resolveString(R.string.settings_category_help), keywords = "使用 手册 文档 guide manual shouce sc shiyongshouce sysc", onClick = args.onOpenManual)
    items += SettingsSearchItem(title = resolveString(R.string.settings_rerun_onboarding), subtitle = resolveString(R.string.settings_category_help), keywords = "引导 onboarding yindao yd", onClick = args.onRerunOnboarding)

    // 菜单分组标题本身（点击跳组内第一个入口；帮助组首项为使用手册）
    groupEntry(R.string.settings_category_general, "通用设置 general", SettingsSection.General.titleRes) { onOpen(SettingsSection.General, null) }
    groupEntry(R.string.settings_category_ai, "AI配置 ai configuration", SettingsSection.Providers.titleRes) { onOpen(SettingsSection.Providers, null) }
    groupEntry(R.string.settings_category_environment, "运行环境 environment", SettingsSection.Container.titleRes) { onOpen(SettingsSection.Container, null) }
    groupEntry(R.string.settings_category_permissions, "权限与后台 permissions background", SettingsSection.Permissions.titleRes) { onOpen(SettingsSection.Permissions, null) }
    groupEntry(R.string.settings_category_data, "数据与诊断 data diagnostics", SettingsSection.SessionManagement.titleRes) { onOpen(SettingsSection.SessionManagement, null) }
    groupEntry(R.string.settings_category_help, "帮助与关于 help about", R.string.settings_user_guide, args.onOpenManual)

    // 弹层内部项：点击打开对应弹层
    sheetEntry(R.string.terminal_show_plugin_tabs, R.string.terminal_show_plugin_tabs_desc, R.string.terminal_settings_title, "终端 插件运行 标签 terminal plugin tabs", args.onOpenTerminalSettingsSheet)
    sheetEntry(R.string.terminal_theme_title, null, R.string.terminal_settings_title, "终端 配色 主题 terminal color theme", args.onOpenTerminalSettingsSheet)
    sheetEntry(R.string.terminal_font_size_title, null, R.string.terminal_settings_title, "终端 字体 大小 字号 terminal font size", args.onOpenTerminalSettingsSheet)
    sheetEntry(R.string.terminal_cursor_style_title, null, R.string.terminal_settings_title, "终端 光标 方块 下划线 竖线 cursor block underline bar", args.onOpenTerminalSettingsSheet)
    sheetEntry(R.string.terminal_font_title, null, R.string.terminal_settings_title, "终端 字体 导入 等宽 terminal font monospace", args.onOpenTerminalSettingsSheet)
    sheetEntry(R.string.settings_background_image_alpha, null, R.string.settings_background_image, "背景图 透明度 不透明度 opacity alpha", args.onOpenBackgroundSheet)
    sheetEntry(R.string.settings_background_image_pick, null, R.string.settings_background_image, "背景图 选择图片 壁纸 pick image wallpaper", args.onOpenBackgroundSheet)
    sheetEntry(R.string.settings_background_image_remove, null, R.string.settings_background_image, "背景图 移除 删除 remove background", args.onOpenBackgroundSheet)
    sheetEntry(R.string.language_follow_system, null, R.string.settings_language, "语言 跟随系统 简体中文 繁體中文 简体 繁体 中文 english language follow system yuyan yy", args.onOpenLanguageSheet)

    // 页内所有具体设置项（含说明文案，保证搜描述也能命中）
    entry(R.string.memory_mgmt_global_title, R.string.memory_mgmt_global_desc, SettingsSection.MemoryManagement, "全局 记忆 global memory")
    entry(R.string.memory_mgmt_sessions_title, R.string.memory_mgmt_sessions_desc, SettingsSection.MemoryManagement, "会话 项目 记忆 session project memory")
    entry(R.string.prompts_field_basic, null, SettingsSection.Prompts, "")
    entry(R.string.prompts_disable_builtin, R.string.prompts_disable_builtin_hint, SettingsSection.Prompts, "")
    entry(R.string.skills_summary, null, SettingsSection.Prompts, "")
    entry(R.string.prompts_field_summary, null, SettingsSection.Prompts, "")
    entry(R.string.settings_network_github_title, null, SettingsSection.Proxy, "")
    entry(R.string.settings_github_mirror, R.string.settings_github_mirror_desc, SettingsSection.Proxy, "github 镜像 加速 自动测速 自定义镜像 直连 mirror speed custom direct")
    entry(R.string.proxy_type, null, SettingsSection.Proxy, "代理类型 socks5 http https socks 代理 daili dl")
    entry(R.string.proxy_enable, R.string.proxy_enable_subtitle, SettingsSection.Proxy, "代理 socks5 http https daili dl")
    entry(R.string.proxy_test_title, null, SettingsSection.Proxy, "")
    entry(R.string.about_github_repo, R.string.about_star_prompt_desc, SettingsSection.About, "")
    entry(R.string.about_license, null, SettingsSection.About, "")
    entry(R.string.about_star_prompt, R.string.about_star_prompt_desc, SettingsSection.About, "")
    entry(R.string.about_update_channel, null, SettingsSection.About, "更新通道 稳定版 最新版 预览版 正式版 rc stable latest preview channel gengxintongdao gxtd")
    entry(R.string.agreement_terms, null, SettingsSection.About, "")
    entry(R.string.about_auto_check_update, R.string.about_auto_check_update_desc, SettingsSection.About, "")
    entry(R.string.agreement_privacy, null, SettingsSection.About, "")
    entry(R.string.settings_agent_sound_title, R.string.settings_agent_sound_subtitle, SettingsSection.BackgroundRun, "")
    entry(R.string.settings_permission_root, null, SettingsSection.AppPermissions, "")
    entry(R.string.settings_shizuku, null, SettingsSection.AppPermissions, "")
    entry(R.string.settings_network_guide_title, R.string.settings_network_guide_subtitle, SettingsSection.BackgroundRun, "")
    entry(R.string.settings_keepalive_title, R.string.settings_keepalive_subtitle, SettingsSection.BackgroundRun, "")
    entry(R.string.settings_permission_apk_install, R.string.settings_permission_apk_install_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_live_notification_title, R.string.settings_live_notification_subtitle, SettingsSection.BackgroundRun, "")
    entry(R.string.settings_screen_on_title, R.string.settings_screen_on_subtitle, SettingsSection.BackgroundRun, "")
    entry(R.string.settings_screen_capture_block_title, R.string.settings_screen_capture_block_subtitle, SettingsSection.BackgroundRun, "截屏 截图 录屏 屏幕录制 禁止 防截屏 screenshot screen recording capture FLAG_SECURE privacy 隐私")
    entry(R.string.settings_permission_battery, R.string.settings_permission_battery_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_approval_notification_title, R.string.settings_approval_notification_subtitle, SettingsSection.BackgroundRun, "")
    entry(R.string.settings_permission_accessibility, R.string.settings_permission_accessibility_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_overlay, R.string.settings_permission_overlay_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_autostart_title, R.string.settings_autostart_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_storage, R.string.settings_permission_storage_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_default_models, null, SettingsSection.DefaultModels, "默认模型 default model morenmoxing mrmx moxing mx", focus = false)
    entry(R.string.settings_compaction_model, null, SettingsSection.DefaultModels, "默认模型 压缩模型 default model compaction morenmoxing mrmx")
    entry(R.string.settings_title_model, null, SettingsSection.DefaultModels, "默认模型 标题模型 default model title morenmoxing mrmx")
    entry(R.string.settings_image_gen_model, null, SettingsSection.DefaultModels, "默认模型 生图模型 图片生成 default model image morenmoxing mrmx")
    entry(R.string.settings_vision_model, null, SettingsSection.DefaultModels, "默认模型 视觉模型 识图 default model vision morenmoxing mrmx")
    entry(R.string.settings_sendfile_max_size, R.string.settings_sendfile_max_size_desc, SettingsSection.General, "")
    entry(R.string.settings_sftp_channel_limit, R.string.settings_sftp_channel_limit_desc, SettingsSection.General, "")
    entry(R.string.settings_sandbox_keepalive, R.string.settings_sandbox_keepalive_desc, SettingsSection.General, "instabox 沙箱 保活 sandbox keepalive")
    entry(R.string.settings_goal_max_tokens, R.string.settings_goal_max_tokens_desc, SettingsSection.General, "")
    entry(R.string.settings_general_session, null, SettingsSection.General, "")
    entry(R.string.settings_sidebar_session_groups, R.string.settings_sidebar_session_groups_desc, SettingsSection.General, "")
    entry(R.string.settings_delete_external_workspace_sessions, R.string.settings_delete_external_workspace_sessions_desc, SettingsSection.General, "")
    entry(R.string.settings_startup_session, null, SettingsSection.General, "")
    entry(R.string.settings_general_reply, null, SettingsSection.General, "")
    entry(R.string.settings_enter_to_send, R.string.settings_enter_to_send_desc, SettingsSection.General, "")
    entry(R.string.settings_super_island, R.string.settings_super_island_desc, SettingsSection.SuperIsland, "超级岛 状态 思考 工具 super island status")
    entry(R.string.settings_floating_window, R.string.settings_floating_window_desc, SettingsSection.SuperIsland, "悬浮窗 小狐狸 流体云 floating window fox")
    entry(R.string.settings_live_update_permission, R.string.settings_live_update_permission_desc, SettingsSection.SuperIsland, "流体云 实时更新 权限 OPPO fluid cloud live updates")
    entry(R.string.settings_floating_window_size, R.string.settings_floating_window_size_desc, SettingsSection.SuperIsland, "悬浮窗 大小 图标 floating size")
    entry(R.string.settings_floating_window_opacity, null, SettingsSection.SuperIsland, "悬浮窗 透明度 floating opacity")
    entry(R.string.settings_floating_window_only_background, R.string.settings_floating_window_only_background_desc, SettingsSection.SuperIsland, "悬浮窗 后台 floating background")
    entry(R.string.settings_floating_window_edge_dock, R.string.settings_floating_window_edge_dock_desc, SettingsSection.SuperIsland, "悬浮窗 贴边 收起 floating edge dock")
    entry(R.string.settings_floating_window_show_text, R.string.settings_floating_window_show_text_desc, SettingsSection.SuperIsland, "悬浮窗 文案 floating text")
    entry(R.string.settings_floating_window_show_status_dot, R.string.settings_floating_window_show_status_dot_desc, SettingsSection.SuperIsland, "悬浮窗 状态点 floating status dot")
    entry(R.string.settings_floating_window_show_context_info, R.string.settings_floating_window_show_context_info_desc, SettingsSection.SuperIsland, "悬浮窗 小狐狸 上下文 信息 floating context info")
    entry(R.string.settings_floating_window_show_ssh_info, R.string.settings_floating_window_show_ssh_info_desc, SettingsSection.SuperIsland, "悬浮窗 小狐狸 SSH 连接 信息 floating ssh info")
    entry(R.string.settings_floating_window_show_remote_stats_info, R.string.settings_floating_window_show_remote_stats_info_desc, SettingsSection.SuperIsland, "悬浮窗 小狐狸 负载 内存 CPU 信息 floating remote stats info")
    entry(R.string.settings_notification_permission, R.string.settings_notification_permission_desc, SettingsSection.SuperIsland, "通知 权限 超级岛 notification permission")
    entry(R.string.settings_vivo_atomic_island, R.string.settings_vivo_atomic_island_desc, SettingsSection.SuperIsland, "vivo iqoo 原子岛 atomic island")
    entry(R.string.settings_xiaomi_focus_notification, R.string.settings_xiaomi_focus_notification_desc, SettingsSection.SuperIsland, "小米 redmi poco 焦点通知 超级岛 xiaomi focus")
    entry(R.string.settings_floating_window_permission, R.string.settings_floating_window_permission_desc, SettingsSection.SuperIsland, "悬浮窗 权限 上层 overlay permission")
    entry(R.string.settings_general_tools, null, SettingsSection.General, "")
    entry(R.string.settings_auto_expand_reasoning, R.string.settings_auto_expand_reasoning_desc, SettingsSection.General, "思考 卡片 展开 reasoning")
    entry(R.string.settings_auto_collapse_reasoning_done, R.string.settings_auto_collapse_reasoning_done_desc, SettingsSection.General, "思考 收回 折叠 reasoning collapse")
    entry(R.string.settings_loop_detection_enabled, R.string.settings_loop_detection_enabled_desc, SettingsSection.General, "循环 检测 重复思考 loop detection")
    entry(R.string.settings_loop_detection_mode, R.string.settings_loop_detection_mode_desc, SettingsSection.General, "循环 检测 模式 loop mode")
    entry(R.string.settings_loop_judge_model, R.string.settings_loop_judge_model_desc, SettingsSection.General, "循环 辅助模型 判定 loop judge model")
    entry(R.string.settings_loop_judge_log, R.string.settings_loop_judge_log_desc, SettingsSection.General, "循环 判定 日志 loop judge log")
    entry(R.string.settings_auto_remove_stale_models, R.string.settings_auto_remove_stale_models_desc, SettingsSection.General, "")
    entry(R.string.settings_stream_idle_timeout, R.string.settings_stream_idle_timeout_desc, SettingsSection.General, "")
    entry(R.string.settings_default_session_mode, null, SettingsSection.General, "")
    entry(R.string.settings_goal_pro_mode, R.string.settings_goal_pro_mode_desc, SettingsSection.General, "目标 pro 自动重试 goal retry")
    entry(R.string.settings_goal_max_turns, R.string.settings_goal_max_turns_desc, SettingsSection.General, "")
    entry(R.string.settings_general_models, null, SettingsSection.General, "")
    entry(R.string.settings_general_goal, null, SettingsSection.General, "")
    entry(R.string.settings_general_loop_guard, null, SettingsSection.General, "循环防护 深度思考 防循环 复读 循环 辅助模型 判定 频率惩罚 存在惩罚 frequency presence penalty loop judge")
    entry(R.string.settings_reasoning_max_duration, R.string.settings_reasoning_max_duration_desc, SettingsSection.General, "思考 时长 超时 reasoning timeout")
    entry(R.string.settings_reasoning_max_tokens, R.string.settings_reasoning_max_tokens_desc, SettingsSection.General, "思考 token 上限 reasoning budget")
    entry(R.string.settings_tool_loop_repeat_limit, R.string.settings_tool_loop_repeat_limit_desc, SettingsSection.General, "工具 重复 循环 tool loop")
    entry(R.string.settings_general_network, null, SettingsSection.General, "")
    entry(R.string.settings_compaction_threshold, R.string.settings_compaction_threshold_desc, SettingsSection.General, "")
    entry(R.string.settings_compaction_memory, R.string.settings_compaction_memory_desc, SettingsSection.General, "压缩 记忆 自动存入 compaction memory yasuo jiyi yasuojiyi")
    entry(R.string.settings_general_input, null, SettingsSection.General, "")
    entry(R.string.settings_run_message_delivery, R.string.settings_run_message_delivery_desc, SettingsSection.General, "运行中 发送 排队 插入 对话 queue interject message while running")
    entry(R.string.settings_general_remote, null, SettingsSection.General, "远端系统负载 远端 系统负载 系统 负载 轮询 polling remote system load")
    entry(R.string.settings_retry_base_delay, R.string.settings_retry_base_delay_desc, SettingsSection.General, "")
    entry(R.string.settings_retry_max_delay, R.string.settings_retry_max_delay_desc, SettingsSection.General, "")
    entry(R.string.settings_max_network_retries, R.string.settings_max_network_retries_desc, SettingsSection.General, "")
    entry(R.string.settings_first_byte_timeout, R.string.settings_first_byte_timeout_desc, SettingsSection.General, "")
    entry(R.string.im_bridge_reply_mode_qq, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_allowlist_title, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_typing_hint, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_reply_mode_weixin, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_reply_mode_wecom, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_wecom_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_reply_mode_telegram, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_telegram_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_reply_mode_discord, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_discord_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_slack_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_dingtalk_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_wecombots_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_matrix_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_feishu_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_whatsapp_credentials, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_accounts_title, null, SettingsSection.ImBridge, "")
    entry(R.string.im_bridge_general_title, null, SettingsSection.ImBridge, "")
    entry(R.string.mcp_add_from_json, R.string.mcp_add_from_json_desc, SettingsSection.Mcp, "")
    entry(R.string.mcp_add_manual, R.string.mcp_add_manual_desc, SettingsSection.Mcp, "")
    entry(R.string.perm_safety_group, null, SettingsSection.Permissions, "")
    entry(R.string.perm_rules_group, null, SettingsSection.Permissions, "")
    entry(R.string.perm_disable_safety_interception, R.string.perm_disable_safety_interception_desc, SettingsSection.Permissions, "安全 拦截 safety")
    entry(R.string.perm_tool_management_group, R.string.perm_tool_management_desc, SettingsSection.Permissions, "工具 管理 开关 tool management")
    entry(R.string.provider_multi_key_list, null, SettingsSection.Providers, "")
    entry(R.string.provider_multi_key_strategy, null, SettingsSection.Providers, "")
    entry(R.string.provider_section_basic, null, SettingsSection.Providers, "")
    entry(R.string.provider_multi_key_failover, null, SettingsSection.Providers, "")
    entry(R.string.settings_push_webhook_type, null, SettingsSection.Push, "企业微信 钉钉 飞书 通用 wecom dingtalk feishu generic webhook")
    entry(R.string.settings_push_on_failure, R.string.settings_push_on_failure_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_on_complete, R.string.settings_push_on_complete_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_webhook_title, null, SettingsSection.Push, "")
    entry(R.string.settings_push_smtp_security, null, SettingsSection.Push, "ssl tls starttls 不加密 加密 security")
    entry(R.string.settings_push_webhook_enable, R.string.settings_push_webhook_enable_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_enable, R.string.settings_push_enable_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_email_enable, R.string.settings_push_email_enable_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_events_title, null, SettingsSection.Push, "")
    entry(R.string.settings_push_on_approval, R.string.settings_push_on_approval_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_email_title, null, SettingsSection.Push, "")
    entry(R.string.skills_add_from_zip, R.string.skills_add_from_zip_desc, SettingsSection.Skills, "")
    entry(R.string.skills_add_from_file, R.string.skills_add_from_file_desc, SettingsSection.Skills, "")
    entry(R.string.skills_editor_basic, null, SettingsSection.Skills, "")
    entry(R.string.skills_add_manual, R.string.skills_add_manual_desc, SettingsSection.Skills, "")
    entry(R.string.sponsor_users_header, null, SettingsSection.Sponsor, "")
    entry(R.string.sponsor_methods_header, null, SettingsSection.Sponsor, "爱发电 微信 afdian wechat sponsor")
    entry(R.string.storage_section_breakdown, null, SettingsSection.Storage, "")
    entry(R.string.settings_subagent_max_running, R.string.settings_subagent_max_running_desc, SettingsSection.SubAgentSettings, "")
    entry(R.string.settings_subagent_tiers_header, R.string.settings_subagent_tiers_desc, SettingsSection.SubAgentSettings, "轻量 均衡 强力 档位 light balanced strong tier")
    entry(R.string.settings_subagent_runtime_header, null, SettingsSection.SubAgentSettings, "")
    entry(R.string.subagent_editor_basic, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_tools_allow, R.string.subagent_editor_tools_allow_hint, SettingsSection.SubAgents, "")
    entry(R.string.subagent_tools, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_tools_deny, R.string.subagent_editor_tools_deny_hint, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_effort, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_model, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_inject, null, SettingsSection.SubAgents, "基线 通用规则 技能清单 记忆摘要 项目规则 inject baseline memory skills")
    entry(R.string.subagent_editor_mode, null, SettingsSection.SubAgents, "")
    entry(R.string.appearance_pack_title, R.string.appearance_pack_entry_desc, SettingsSection.Appearance, "主题包 个性化 theme pack")
    entry(R.string.theme_dynamic_color, R.string.theme_dynamic_color_desc, SettingsSection.Appearance, "动态取色 壁纸 配色 dynamic color wallpaper")
    entry(R.string.settings_background_image_alpha, null, SettingsSection.Appearance, "背景 透明度 不透明度 background opacity alpha")
    entry(R.string.settings_token_stats_provider, null, SettingsSection.TokenStats, "")
    entry(R.string.settings_token_stats_model, null, SettingsSection.TokenStats, "")
    entry(R.string.settings_token_stats_trend, null, SettingsSection.TokenStats, "")
    entry(R.string.settings_token_stats_health_timeline, null, SettingsSection.TokenStats, "")
    entry(R.string.settings_token_stats_recent_calls, null, SettingsSection.TokenStats, "")
    entry(R.string.settings_token_stats_recent_activity, null, SettingsSection.TokenStats, "")

    // 页内设置项补登记（此前菜单/页面里有、搜索搜不到的项）
    entry(R.string.about_version, null, SettingsSection.About, "版本 version")
    entry(R.string.font_mode_custom, null, SettingsSection.Appearance, "字体 自定义 font custom")
    entry(R.string.font_clear_custom, R.string.font_clear_custom_desc, SettingsSection.Appearance, "字体 清除 font clear")
    entry(R.string.appearance_pack_editor_builtin, null, SettingsSection.ThemePacks, "主题包 编辑器 theme pack editor")
    entry(R.string.appearance_pack_icons_builtin, null, SettingsSection.ThemePacks, "主题包 图标 theme pack icons")
    entry(R.string.appearance_pack_background_personal, null, SettingsSection.ThemePacks, "主题包 背景 个人背景图 隐藏个人背景图 隐藏 theme pack background")
    entry(R.string.container_env_vars, null, SettingsSection.Container, "容器 环境变量 执行模式 本地容器 远程ssh 插件后端 execution env variables")
    entry(R.string.container_extra_bindings, null, SettingsSection.Container, "容器 绑定 挂载 bindings mount")
    entry(R.string.container_extra_proot_args, null, SettingsSection.Container, "容器 proot 参数 args")
    entry(R.string.im_bridge_reply_modes_title, R.string.im_bridge_reply_modes_hint, SettingsSection.ImBridge, "桥接 回复模式 整段回传 边跑边推 仅结论 reply mode stream summary")
    entry(R.string.im_bridge_qq_credentials, null, SettingsSection.ImBridge, "qq 凭据 credentials")
    entry(R.string.im_bridge_weixin_login_qr, null, SettingsSection.ImBridge, "微信 扫码 登录 weixin qr login")
    entry(R.string.im_bridge_qq_bind_qr, null, SettingsSection.ImBridge, "qq 扫码 绑定 qr bind")
    entry(R.string.im_bridge_fixed_session, null, SettingsSection.ImBridge, "桥接 固定会话 fixed session")
    entry(R.string.im_bridge_add_account, null, SettingsSection.ImBridge, "桥接 添加账号 add account")
    entry(R.string.perm_project_rules_untrusted_title, R.string.perm_project_rules_untrusted_desc, SettingsSection.Permissions, "项目 规则 信任 project rules trust")
    entry(R.string.provider_section_type, null, SettingsSection.Providers, "上游 格式 协议 upstream format protocol")
    entry(R.string.provider_vendor_preset, null, SettingsSection.Providers, "厂商 预设 vendor preset")
    entry(R.string.provider_cache_anthropic_title, null, SettingsSection.Providers, "缓存 anthropic cache")
    entry(R.string.provider_cache_openai_chat_title, null, SettingsSection.Providers, "缓存 openai cache")
    entry(R.string.provider_full_url, R.string.provider_full_url_desc, SettingsSection.Providers, "完整 url full url")
    entry(R.string.provider_headers_title, null, SettingsSection.Providers, "请求头 headers")
    entry(R.string.provider_script_params_title, null, SettingsSection.Providers, "脚本 参数 script params")
    entry(R.string.provider_response_websocket_title, null, SettingsSection.Providers, "websocket 响应 responses")
    entry(R.string.provider_multi_key_title, null, SettingsSection.Providers, "多 key 密钥 multi key")
    entry(R.string.provider_multi_key_manage, null, SettingsSection.Providers, "多 key 管理 multi key manage")
    entry(R.string.settings_permission_notification_title, null, SettingsSection.BackgroundRun, "通知 权限 notification permission")
    entry(R.string.settings_approval_channel_blocked, null, SettingsSection.BackgroundRun, "审批 通知 渠道 approval channel")
    entry(R.string.subagent_inherit_parent, null, SettingsSection.SubAgents, "子代理 继承 父 subagent inherit parent")

    // ── 页内设置项补登记二轮：此前整页/字段层搜不到的分区与字段 ──
    // 外观主题：明暗/配色/导航栏/个性化/字体（选项值并入父条目 keywords）
    entry(R.string.theme_mode_section, null, SettingsSection.Appearance, "主题模式 明暗 深色 浅色 自动 跟随系统 dark light auto appearance mode zhutimoshi ztms")
    entry(R.string.theme_follow_system, R.string.theme_mode_section, SettingsSection.Appearance, "明暗 跟随系统 自动 follow system", focus = false)
    entry(R.string.theme_preset_section, null, SettingsSection.Appearance, "配色 预设 默认蓝 咖啡 石墨 森林 自定义 主色 强调色 色值 color preset palette custom hex")
    entry(R.string.theme_preset_custom, R.string.theme_custom_desc, SettingsSection.Appearance, "自定义配色 主色 强调色 点缀色 背景色 十六进制 色值 取色 custom color primary accent hex")
    entry(R.string.appearance_personalization_section, null, SettingsSection.Appearance, "个性化调节 卡片透明度 导航栏透明度 背景模糊 卡片圆角 personalization transparency blur corner")
    entry(R.string.appearance_card_transparency, R.string.appearance_card_transparency_desc, SettingsSection.Appearance, "卡片 透明度 不透明度 card transparency alpha opacity")
    entry(R.string.appearance_nav_bar_transparency, null, SettingsSection.Appearance, "导航栏 透明度 navigation bar transparency alpha")
    entry(R.string.appearance_background_blur, null, SettingsSection.Appearance, "背景图 模糊 background blur")
    entry(R.string.appearance_card_corner, null, SettingsSection.Appearance, "卡片 圆角 card corner radius")
    entry(R.string.appearance_liquid_glass_global, R.string.appearance_liquid_glass_global_desc, SettingsSection.Appearance, "全局 液态玻璃 毛玻璃 卡片 弹层 liquid glass frosted")
    entry(R.string.appearance_miui_global, R.string.appearance_miui_global_desc, SettingsSection.Appearance, "全局 MIUI 小米 卡片 导航 抽屉 分段 miui xiaomi")
    entry(R.string.appearance_popup_menu_material, R.string.appearance_popup_menu_material_desc, SettingsSection.Appearance, "弹出菜单 材质 下拉菜单 玻璃 默认 popup menu dropdown material glass")
    entry(R.string.nav_bar_style_section, null, SettingsSection.Appearance, "导航栏 风格 默认 液态玻璃 miui navigation bar liquid glass")
    entry(R.string.appearance_customization_section, null, SettingsSection.Appearance, "个性化 主题包 customization")
    entry(R.string.font_settings_section, null, SettingsSection.Appearance, "字体 font")
    entry(R.string.font_mode_system, R.string.font_mode_system_desc, SettingsSection.Appearance, "字体 跟随系统 font follow system", focus = false)
    entry(R.string.font_mode_sans_serif, null, SettingsSection.Appearance, "字体 无衬线 sans serif", focus = false)
    entry(R.string.font_mode_serif, null, SettingsSection.Appearance, "字体 衬线 serif", focus = false)
    entry(R.string.font_mode_monospace, null, SettingsSection.Appearance, "字体 等宽 monospace", focus = false)
    // 字号/行高标题带格式符（字号 %1$d%%），用自定义标题登记，只跳分区
    customEntry(if (args.pluginLanguageTag.startsWith("zh")) "字号" else "Font size", SettingsSection.Appearance, "字体 大小 字号 font size scale")
    customEntry(if (args.pluginLanguageTag.startsWith("zh")) "行高" else "Line height", SettingsSection.Appearance, "字体 行高 line height")
    // 主题包槽位
    entry(R.string.appearance_pack_slot_app, null, SettingsSection.ThemePacks, "主题包 app配色 colors", focus = false)
    entry(R.string.appearance_pack_slot_icons, null, SettingsSection.ThemePacks, "主题包 图标 icons", focus = false)
    entry(R.string.appearance_pack_slot_terminal, null, SettingsSection.ThemePacks, "主题包 终端配色 terminal colors", focus = false)
    entry(R.string.appearance_pack_slot_editor, null, SettingsSection.ThemePacks, "主题包 编辑器配色 editor colors", focus = false)
    entry(R.string.appearance_pack_slot_background, null, SettingsSection.ThemePacks, "主题包 背景图 background", focus = false)
    entry(R.string.appearance_pack_slot_personalization, null, SettingsSection.ThemePacks, "主题包 个性化调节 卡片透明度 导航栏透明度 背景模糊 卡片圆角 液态玻璃 导航栏风格 自定义配色 theme pack personalization transparency blur corner liquid glass", focus = false)
    entry(R.string.appearance_pack_personalization_default, null, SettingsSection.ThemePacks, "主题包 默认个性化 恢复默认 personalization default", focus = false)
    entry(R.string.appearance_pack_current_preview, null, SettingsSection.ThemePacks, "主题包 当前外观 预览 preview", focus = false)
    entry(R.string.appearance_pack_reset_title, null, SettingsSection.ThemePacks, "恢复默认外观 重置 还原 reset appearance", focus = false)

    // AI 供应商字段层（编辑页/添加模型/多 Key/预设分组）
    entry(R.string.provider_add, null, SettingsSection.Providers, "添加供应商 厂商 add vendor provider", focus = false)
    entry(R.string.provider_edit, null, SettingsSection.Providers, "编辑供应商 厂商 edit vendor provider", focus = false)
    entry(R.string.provider_custom, null, SettingsSection.Providers, "自定义供应商 custom vendor", focus = false)
    entry(R.string.provider_group_free, null, SettingsSection.Providers, "免费额度 免注册 free quota", focus = false)
    entry(R.string.provider_group_domestic, null, SettingsSection.Providers, "国内厂商 domestic vendor", focus = false)
    entry(R.string.provider_group_international, null, SettingsSection.Providers, "国外厂商 international vendor", focus = false)
    entry(R.string.provider_group_local, null, SettingsSection.Providers, "本地运行 无需key ollama lm studio local", focus = false)
    entry(R.string.provider_group_aggregator, null, SettingsSection.Providers, "聚合 中转 aggregator relay", focus = false)
    entry(R.string.provider_api_key, null, SettingsSection.Providers, "api key 密钥 api-key", focus = false)
    entry(R.string.provider_base_url, null, SettingsSection.Providers, "base url 接口地址 endpoint", focus = false)
    entry(R.string.proxy_title, null, SettingsSection.Providers, "供应商代理 单独代理 provider proxy", focus = false)
    entry(R.string.provider_section_options, null, SettingsSection.Providers, "选项 options", focus = false)
    entry(R.string.provider_max_concurrent_requests, R.string.provider_max_concurrent_requests_desc, SettingsSection.Providers, "最大并发 请求上限 concurrent limit", focus = false)
    entry(R.string.provider_interactions_api, null, SettingsSection.Providers, "interactions api gemini", focus = false)
    entry(R.string.provider_response_api, null, SettingsSection.Providers, "response api responses openai", focus = false)
    entry(R.string.provider_section_dashboard, null, SettingsSection.Providers, "自定义面板 dashboard", focus = false)
    entry(R.string.provider_dashboard_script, null, SettingsSection.Providers, "面板脚本 余额 dashboard script balance", focus = false)
    entry(R.string.provider_fetch_models, null, SettingsSection.Providers, "拉取模型 模型列表 fetch models", focus = false)
    entry(R.string.provider_add_model, null, SettingsSection.Providers, "添加模型 add model", focus = false)
    entry(R.string.provider_edit_model, null, SettingsSection.Providers, "编辑模型 edit model", focus = false)
    entry(R.string.provider_model_name, null, SettingsSection.Providers, "模型名称 model name", focus = false)
    entry(R.string.provider_model_context_total, null, SettingsSection.Providers, "总上下文窗口 token context window", focus = false)
    entry(R.string.provider_model_context_input, null, SettingsSection.Providers, "输入窗口 token input window", focus = false)
    entry(R.string.provider_model_context_output, null, SettingsSection.Providers, "输出窗口 token output window", focus = false)
    entry(R.string.provider_model_section_price, null, SettingsSection.Providers, "模型价格 定价 pricing price", focus = false)
    entry(R.string.provider_model_price_input, null, SettingsSection.Providers, "输入价格 price input", focus = false)
    entry(R.string.provider_model_price_output, null, SettingsSection.Providers, "输出价格 price output", focus = false)
    entry(R.string.provider_model_price_cache_read, null, SettingsSection.Providers, "缓存读取价格 cache read price", focus = false)
    entry(R.string.provider_model_price_cache_write, null, SettingsSection.Providers, "缓存写入价格 cache write price", focus = false)
    entry(R.string.provider_model_capabilities, null, SettingsSection.Providers, "模型能力 图片输入 图片输出 工具调用 推理 vision tools reasoning", focus = false)
    entry(R.string.provider_model_section_reasoning, null, SettingsSection.Providers, "思考档位 不思考 极低 最高 reasoning effort levels", focus = false)
    entry(R.string.provider_multi_key_add, null, SettingsSection.Providers, "多key 添加密钥 add key", focus = false)
    entry(R.string.provider_multi_key_status_codes, null, SettingsSection.Providers, "自动切换 状态码 401 402 403 429 status codes failover", focus = false)
    entry(R.string.provider_multi_key_cooldown, R.string.provider_multi_key_cooldown_desc, SettingsSection.Providers, "冷却时长 cooldown", focus = false)
    entry(R.string.provider_multi_key_weight, null, SettingsSection.Providers, "调度权重 weight", focus = false)
    entry(R.string.provider_multi_key_base_url, null, SettingsSection.Providers, "自定义base url 中转 反代 relay", focus = false)

    // MCP 字段层
    entry(R.string.mcp_add_sheet_title, null, SettingsSection.Mcp, "添加mcp服务器 add server", focus = false)
    entry(R.string.mcp_add_github_preset, R.string.mcp_add_github_preset_desc, SettingsSection.Mcp, "github 官方 mcp 预设 preset oauth", focus = false)
    entry(R.string.mcp_scope_label, null, SettingsSection.Mcp, "作用域 全局 项目 scope global project", focus = false)
    entry(R.string.mcp_basic_settings, null, SettingsSection.Mcp, "基础设置 basic", focus = false)
    entry(R.string.mcp_enabled, null, SettingsSection.Mcp, "是否启用 启用 enabled", focus = false)
    entry(R.string.mcp_transport_type, null, SettingsSection.Mcp, "传输类型 远程http 本地stdio transport", focus = false)
    entry(R.string.mcp_server_url, null, SettingsSection.Mcp, "服务器地址 url endpoint", focus = false)
    entry(R.string.mcp_http_mode, null, SettingsSection.Mcp, "传输方式 streamable sse transport", focus = false)
    entry(R.string.mcp_custom_headers, null, SettingsSection.Mcp, "自定义请求头 headers authorization", focus = false)
    entry(R.string.mcp_command, null, SettingsSection.Mcp, "启动命令 npx command stdio", focus = false)
    entry(R.string.mcp_args, null, SettingsSection.Mcp, "命令参数 arguments args", focus = false)
    entry(R.string.mcp_env_vars, null, SettingsSection.Mcp, "环境变量 env variables", focus = false)
    entry(R.string.mcp_auth_enable, R.string.mcp_auth_desc, SettingsSection.Mcp, "oauth 认证 登录授权 authentication", focus = false)
    entry(R.string.mcp_auth_status_label, null, SettingsSection.Mcp, "授权状态 登录状态 authorization status", focus = false)
    entry(R.string.mcp_auth_advanced, null, SettingsSection.Mcp, "高级认证 client_id 授权服务器 oauth advanced", focus = false)
    entry(R.string.mcp_refresh_tools, null, SettingsSection.Mcp, "刷新工具 refresh tools", focus = false)
    entry(R.string.mcp_view_logs, null, SettingsSection.Mcp, "查看日志 mcp日志 logs", focus = false)
    entry(R.string.mcp_json_import_title, null, SettingsSection.Mcp, "粘贴配置 导入 json import", focus = false)

    // 凭证管理（整页此前零 entry；自动注入/提交署名设置入口隐藏，不登记）
    entry(R.string.credential_add, null, SettingsSection.Credentials, "添加凭据 凭证 add credential", focus = false)
    entry(R.string.credential_add_by_platform, null, SettingsSection.Credentials, "按平台 github gitee gitlab gitcode bitbucket coding gitea platform", focus = false)
    entry(R.string.generic_credential_section, null, SettingsSection.Credentials, "通用凭证 凭据 general credentials", focus = false)
    entry(R.string.generic_credential_add, null, SettingsSection.Credentials, "添加通用凭证 add credential", focus = false)
    entry(R.string.generic_credential_type, null, SettingsSection.Credentials, "凭证类型 密码 令牌 api密钥 ssh密钥 type password token", focus = false)
    entry(R.string.credential_quick_auth, null, SettingsSection.Credentials, "一键授权 快捷授权 oauth quick authorization", focus = false)
    entry(R.string.credential_device_title, R.string.credential_device_subtitle, SettingsSection.Credentials, "github 授权登录 设备码 device flow", focus = false)
    entry(R.string.credential_host, null, SettingsSection.Credentials, "远程主机 域名 host domain", focus = false)
    entry(R.string.credential_auth_type, null, SettingsSection.Credentials, "鉴权方式 令牌 ssh密钥 快捷授权 auth method token", focus = false)
    entry(R.string.credential_token_label, null, SettingsSection.Credentials, "访问令牌 token pat", focus = false)
    entry(R.string.credential_ssh_generate, null, SettingsSection.Credentials, "生成密钥对 ssh generate key pair", focus = false)
    entry(R.string.credential_ssh_import, null, SettingsSection.Credentials, "导入私钥 ssh import private key", focus = false)
    entry(R.string.credential_ssh_public_key, null, SettingsSection.Credentials, "公钥 ssh public key", focus = false)
    entry(R.string.credential_test_connection, null, SettingsSection.Credentials, "测试连接 test connection", focus = false)
    entry(R.string.credential_set_default, null, SettingsSection.Credentials, "设为默认 default", focus = false)
    entry(R.string.credential_reverify, null, SettingsSection.Credentials, "重新验证 verify", focus = false)

    // IM 桥接通道与字段
    entry(R.string.im_bridge_kind_qq, null, SettingsSection.ImBridge, "qq 官方机器人 通道 channel bot", focus = false)
    entry(R.string.im_bridge_kind_weixin, null, SettingsSection.ImBridge, "微信 通道 wechat weixin channel", focus = false)
    entry(R.string.im_bridge_kind_wecom, null, SettingsSection.ImBridge, "企业微信 出站 wecom channel", focus = false)
    entry(R.string.im_bridge_kind_telegram, null, SettingsSection.ImBridge, "telegram bot 通道 channel", focus = false)
    entry(R.string.im_bridge_kind_discord, null, SettingsSection.ImBridge, "discord bot 通道 channel", focus = false)
    entry(R.string.im_bridge_kind_slack, null, SettingsSection.ImBridge, "slack 应用 通道 channel", focus = false)
    entry(R.string.im_bridge_kind_dingtalk, null, SettingsSection.ImBridge, "钉钉 stream 机器人 dingtalk channel", focus = false)
    entry(R.string.im_bridge_kind_wecombots, null, SettingsSection.ImBridge, "企业微信智能机器人 wecom smart bot", focus = false)
    entry(R.string.im_bridge_kind_matrix, null, SettingsSection.ImBridge, "matrix 通道 channel", focus = false)
    entry(R.string.im_bridge_kind_feishu, null, SettingsSection.ImBridge, "飞书 应用 feishu lark channel", focus = false)
    entry(R.string.im_bridge_kind_whatsapp, null, SettingsSection.ImBridge, "whatsapp 出站 channel", focus = false)
    entry(R.string.im_bridge_allow_all, null, SettingsSection.ImBridge, "允许所有来源 聊天 allow all", focus = false)
    entry(R.string.im_bridge_app_id, null, SettingsSection.ImBridge, "appid qq 机器人", focus = false)
    entry(R.string.im_bridge_wecom_corp_id, null, SettingsSection.ImBridge, "企业id corpid 企业微信", focus = false)
    entry(R.string.im_bridge_wecom_agent_id, null, SettingsSection.ImBridge, "agentid 企业微信", focus = false)
    entry(R.string.im_bridge_wecom_target, null, SettingsSection.ImBridge, "发送目标 userid 企业微信 target", focus = false)
    entry(R.string.im_bridge_wecom_webhook, null, SettingsSection.ImBridge, "群机器人 webhook 企业微信", focus = false)
    entry(R.string.im_bridge_account_name, null, SettingsSection.ImBridge, "账号名称 改名 account name rename", focus = false)
    entry(R.string.im_bridge_error_title, null, SettingsSection.ImBridge, "桥接错误 errors", focus = false)

    // AI 群聊设置页（聊天页专属群设置不登记）
    entry(R.string.group_chat_settings_global, null, SettingsSection.GroupChat, "群聊 全局设置 最大并发 并发 concurrent global qunliao ql", focus = false)
    entry(R.string.group_chat_settings_default_model, null, SettingsSection.GroupChat, "群聊默认模型 跟随全局 default model", focus = false)
    entry(R.string.group_chat_settings_reply_mode, R.string.group_chat_settings_reply_mode_desc, SettingsSection.GroupChat, "回复模式 指挥官 自由发言 仅@回复 reply mode commander free mention", focus = false)
    entry(R.string.group_chat_settings_max_rounds, R.string.group_chat_settings_max_rounds_desc, SettingsSection.GroupChat, "最大协作轮次 最大并发 concurrent max rounds", focus = false)
    entry(R.string.group_chat_settings_show_avatar, R.string.group_chat_settings_show_avatar_desc, SettingsSection.GroupChat, "显示头像昵称 avatar nickname", focus = false)
    entry(R.string.group_chat_settings_agents, R.string.group_chat_settings_agents_desc, SettingsSection.GroupChat, "智能体 头像 昵称 性格 agents", focus = false)
    entry(R.string.group_chat_new_agent, null, SettingsSection.GroupChat, "新建智能体 new agent", focus = false)
    entry(R.string.group_chat_edit_agent, null, SettingsSection.GroupChat, "编辑智能体 edit agent", focus = false)

    // 插件（整页此前零 entry）
    entry(R.string.plugins_tab_installed, null, SettingsSection.Plugins, "已安装插件 installed", focus = false)
    entry(R.string.plugins_tab_store, null, SettingsSection.Plugins, "插件商店 官方 趋势 推荐 beta 测试版 商店源 store market chajian cj", focus = false)
    entry(R.string.plugins_tab_dev, null, SettingsSection.Plugins, "开发中 开发者侧载 开发者 侧载 自定义插件 dev sideload chajian cj", focus = false)
    entry(R.string.plugins_import, null, SettingsSection.Plugins, "导入插件 zip import", focus = false)
    entry(R.string.plugins_settings_title, null, SettingsSection.Plugins, "插件设置 第三方插件源 自定义插件源 商店源 插件源 beta 测试版 settings sources chajian cj", focus = false)
    entry(R.string.plugins_enable, R.string.plugins_enable_hint, SettingsSection.Plugins, "启用插件 停用 enable disable", focus = false)
    entry(R.string.plugins_capability_section, null, SettingsSection.Plugins, "高危能力授权 capability grants", focus = false)
    entry(R.string.plugins_permissions_section, null, SettingsSection.Plugins, "插件权限 permissions", focus = false)
    entry(R.string.plugins_model_access_section, R.string.plugins_model_access_desc, SettingsSection.Plugins, "模型调用 供应商用量 model access", focus = false)
    entry(R.string.plugins_backup_section, null, SettingsSection.Plugins, "备份与还原事件 backup restore events", focus = false)
    entry(R.string.plugins_section_capabilities, null, SettingsSection.Plugins, "插件能力 capabilities", focus = false)
    entry(R.string.plugins_section_language_servers, null, SettingsSection.Plugins, "语言服务器 lsp language servers", focus = false)
    entry(R.string.plugins_section_dependencies, null, SettingsSection.Plugins, "依赖环境 dependencies", focus = false)
    entry(R.string.plugins_uninstall, null, SettingsSection.Plugins, "卸载插件 uninstall remove", focus = false)

    // 技能/提示词/子代理编辑层
    entry(R.string.skills_add, null, SettingsSection.Skills, "添加技能 add skill", focus = false)
    entry(R.string.skills_editor_new, null, SettingsSection.Skills, "新建技能 new skill", focus = false)
    entry(R.string.skills_description, R.string.skills_description_hint, SettingsSection.Skills, "技能描述 description", focus = false)
    entry(R.string.skills_instructions, null, SettingsSection.Skills, "指令正文 markdown instructions", focus = false)
    entry(R.string.skills_enable, null, SettingsSection.Skills, "是否启用技能 enable", focus = false)
    entry(R.string.skills_group_plugin, null, SettingsSection.Skills, "插件提供技能 from plugins", focus = false)
    entry(R.string.prompts_add_prompt, null, SettingsSection.Prompts, "添加片段 add fragment", focus = false)
    entry(R.string.prompts_editor_new, null, SettingsSection.Prompts, "新建提示词 new prompt", focus = false)
    entry(R.string.prompts_field_number, null, SettingsSection.Prompts, "编号 number", focus = false)
    entry(R.string.prompts_field_title, null, SettingsSection.Prompts, "提示词名称 name", focus = false)
    entry(R.string.prompts_field_content, null, SettingsSection.Prompts, "片段内容 content", focus = false)
    entry(R.string.prompts_reset_custom, null, SettingsSection.Prompts, "重置自定义提示词 还原 reset", focus = false)
    entry(R.string.subagent_add, null, SettingsSection.SubAgents, "新建子代理 add subagent", focus = false)
    entry(R.string.subagent_editor_description, null, SettingsSection.SubAgents, "用途描述 description", focus = false)
    entry(R.string.subagent_prompt, null, SettingsSection.SubAgents, "agent提示词 角色 prompt", focus = false)
    entry(R.string.subagent_enable, R.string.subagent_enable_hint, SettingsSection.SubAgents, "启用子代理 enable", focus = false)
    entry(R.string.subagent_source_file, null, SettingsSection.SubAgents, "定义文件 source file", focus = false)

    // 记忆管理
    entry(R.string.memory_mgmt_add_global, null, SettingsSection.MemoryManagement, "新增全局记忆 add global memory", focus = false)
    entry(R.string.memory_mgmt_add_session, null, SettingsSection.MemoryManagement, "新增会话记忆 项目记忆 add session memory", focus = false)
    entry(R.string.memory_mgmt_new_title, null, SettingsSection.MemoryManagement, "新增记忆 new memory", focus = false)
    entry(R.string.memory_mgmt_edit_title, null, SettingsSection.MemoryManagement, "编辑记忆 edit memory", focus = false)
    entry(R.string.memory_mgmt_orphan_title, R.string.memory_mgmt_orphan_desc, SettingsSection.MemoryManagement, "孤儿记忆库 orphan stores", focus = false)
    entry(R.string.memory_mgmt_field_name, null, SettingsSection.MemoryManagement, "记忆名称 name", focus = false)
    entry(R.string.memory_mgmt_field_description, null, SettingsSection.MemoryManagement, "记忆描述 摘要 description", focus = false)
    entry(R.string.memory_mgmt_field_content, null, SettingsSection.MemoryManagement, "记忆正文 markdown content", focus = false)
    entry(R.string.memory_mgmt_delete_title, null, SettingsSection.MemoryManagement, "删除记忆 delete memory", focus = false)

    // 容器与下载镜像
    entry(R.string.container_switch_image, null, SettingsSection.Container, "切换容器 镜像 switch image", focus = false)
    entry(R.string.container_add_image, null, SettingsSection.Container, "添加镜像 add image", focus = false)
    entry(R.string.container_custom_image, null, SettingsSection.Container, "自定义镜像 custom image", focus = false)
    entry(R.string.container_restore_builtin, null, SettingsSection.Container, "恢复内置 alpine 还原 restore builtin", focus = false)
    entry(R.string.container_plugin_backends, null, SettingsSection.Container, "执行模式 插件执行后端 插件后端 本地容器 远程ssh 远程 ssh 本地 远程 execution plugin backends rongqi rq", focus = false)
    entry(R.string.container_experimental_tawcroot, R.string.container_experimental_tawcroot_desc, SettingsSection.Container, "tawcroot 运行时 proot runtime", focus = false)
    entry(R.string.container_set_as_default, R.string.container_default_desc, SettingsSection.Container, "设为默认容器 default container", focus = false)
    entry(R.string.container_ssh_channel, null, SettingsSection.Container, "ssh连接通道 channel", focus = false)
    entry(R.string.container_remote_workspace_path, null, SettingsSection.Container, "远程工作区路径 remote workspace path", focus = false)
    entry(R.string.container_shell_path, null, SettingsSection.Container, "shell 路径", focus = false)
    entry(R.string.container_add_binding, null, SettingsSection.Container, "添加挂载 绑定 mount binding", focus = false)
    entry(R.string.container_add_env_var, null, SettingsSection.Container, "添加环境变量 env variable", focus = false)
    entry(R.string.container_announcement_title, null, SettingsSection.Container, "常见问题 faq", focus = false)
    entry(R.string.container_download_current_source_title, null, SettingsSection.ContainerDownloads, "选择下载源 镜像源 source mirror", focus = false)
    entry(R.string.container_download_delete_title, null, SettingsSection.ContainerDownloads, "删除下载镜像 delete image", focus = false)
    entry(R.string.container_download_redownload, null, SettingsSection.ContainerDownloads, "重新下载 redownload", focus = false)
    entry(R.string.container_download_import, null, SettingsSection.ContainerDownloads, "导入镜像 import image", focus = false)

    // 代理字段
    entry(R.string.proxy_host, null, SettingsSection.Proxy, "服务器地址 主机 host address", focus = false)
    entry(R.string.proxy_port, null, SettingsSection.Proxy, "端口 port", focus = false)
    entry(R.string.proxy_username, null, SettingsSection.Proxy, "账号 用户名 username account", focus = false)
    entry(R.string.proxy_password, null, SettingsSection.Proxy, "密码 password", focus = false)
    entry(R.string.proxy_no_proxy, R.string.proxy_no_proxy_hint, SettingsSection.Proxy, "不走代理 直连 no proxy bypass", focus = false)
    entry(R.string.proxy_git_oauth_direct_fallback, R.string.proxy_git_oauth_direct_fallback_desc, SettingsSection.Proxy, "git 一键授权 直连重试 绕代理 真实ip oauth direct fallback gitee gitlab", focus = false)
    entry(R.string.proxy_test_url_label, null, SettingsSection.Proxy, "测试地址 test url", focus = false)
    entry(R.string.proxy_test, null, SettingsSection.Proxy, "测试代理 test proxy", focus = false)
    entry(R.string.github_mirror_retest, null, SettingsSection.Proxy, "重新测速 github镜像 retest speed", focus = false)

    // 远程服务器（整页此前零 entry）
    entry(R.string.remote_workspace_title, null, SettingsSection.RemoteServers, "连接与同步 connections sync", focus = false)
    entry(R.string.remote_tab_connections, null, SettingsSection.RemoteServers, "连接配置 ssh sftp ftp connections", focus = false)
    entry(R.string.remote_tab_mounts, null, SettingsSection.RemoteServers, "挂载目录 同步 mounts", focus = false)
    entry(R.string.remote_tab_ftp, null, SettingsSection.RemoteServers, "内置 ftp 服务器 用户名 密码 username password ftp server", focus = false)
    entry(R.string.ssh_host_key_settings_title, null, SettingsSection.RemoteServers, "ssh主机密钥 指纹 host keys fingerprint", focus = false)
    entry(R.string.sync_settings_title, null, SettingsSection.RemoteServers, "同步设置 sync settings", focus = false)
    entry(R.string.remote_add_connection, null, SettingsSection.RemoteServers, "添加连接通道 add connection", focus = false)
    entry(R.string.remote_add_workspace, null, SettingsSection.RemoteServers, "添加挂载目录 add mount", focus = false)
    entry(R.string.remote_host_address, null, SettingsSection.RemoteServers, "主机地址 host address", focus = false)
    entry(R.string.remote_login_key, null, SettingsSection.RemoteServers, "登录密钥 私钥 login key", focus = false)
    entry(R.string.remote_test_connection, null, SettingsSection.RemoteServers, "测试连通性 test connection", focus = false)
    entry(R.string.sync_follow_gitignore, R.string.sync_gitignore_desc, SettingsSection.RemoteServers, "遵循gitignore 同步忽略 ignore", focus = false)
    entry(R.string.sync_max_batch_size, R.string.sync_batch_size_desc, SettingsSection.RemoteServers, "单次同步队列上限 batch size", focus = false)
    entry(R.string.sync_upload_full, null, SettingsSection.RemoteServers, "强制全量上传 upload full", focus = false)
    entry(R.string.sync_clear_index, null, SettingsSection.RemoteServers, "清除同步记录 clear sync record", focus = false)
    entry(R.string.ftp_config_title, null, SettingsSection.RemoteServers, "ftp 服务参数配置 用户名 密码 username password service configuration", focus = false)
    entry(R.string.ftp_listen_port, null, SettingsSection.RemoteServers, "ftp监听端口 listen port", focus = false)
    entry(R.string.ftp_allow_anonymous, R.string.ftp_anonymous_desc, SettingsSection.RemoteServers, "允许匿名访问 ftp anonymous", focus = false)
    entry(R.string.ftp_auto_start, R.string.ftp_auto_start_desc, SettingsSection.RemoteServers, "ftp自启 自动启动 auto start", focus = false)
    entry(R.string.ssh_login_key_add, null, SettingsSection.RemoteServers, "添加登录密钥 ssh add key", focus = false)

    // 推送字段
    entry(R.string.settings_push_webhook_url, R.string.settings_push_webhook_url_desc, SettingsSection.Push, "webhook地址 企业微信 钉钉 飞书 机器人 url", focus = false)
    entry(R.string.settings_push_smtp_host, null, SettingsSection.Push, "smtp服务器 邮件 mail server", focus = false)
    entry(R.string.settings_push_smtp_port, null, SettingsSection.Push, "smtp端口 port", focus = false)
    entry(R.string.settings_push_smtp_username, null, SettingsSection.Push, "smtp用户名 username", focus = false)
    entry(R.string.settings_push_smtp_password, null, SettingsSection.Push, "smtp密码 授权码 password", focus = false)
    entry(R.string.settings_push_smtp_from, null, SettingsSection.Push, "发件人 from sender", focus = false)
    entry(R.string.settings_push_smtp_to, null, SettingsSection.Push, "收件人 to recipient", focus = false)
    entry(R.string.settings_push_test, null, SettingsSection.Push, "发送测试推送 test push", focus = false)

    // 会话管理（整页此前零 entry）
    entry(R.string.chat_batch_select, null, SettingsSection.SessionManagement, "批量选择 批量删除 batch select", focus = false)
    entry(R.string.chat_pin_session, null, SettingsSection.SessionManagement, "置顶会话 pin", focus = false)
    entry(R.string.chat_export_session, null, SettingsSection.SessionManagement, "导出会话 export session", focus = false)
    entry(R.string.chat_move_to_workspace, null, SettingsSection.SessionManagement, "移动到工作区 move workspace", focus = false)
    entry(R.string.chat_rename_session, null, SettingsSection.SessionManagement, "重命名会话 rename session", focus = false)
    entry(R.string.chat_delete_session, null, SettingsSection.SessionManagement, "删除会话 delete session", focus = false)
    entry(R.string.session_mgmt_view_content, null, SettingsSection.SessionManagement, "查看会话内容 messages", focus = false)
    entry(R.string.session_mgmt_open_in_chat, null, SettingsSection.SessionManagement, "在聊天中打开 open in chat", focus = false)

    // Token 统计
    entry(R.string.settings_token_stats_overview_tab, null, SettingsSection.TokenStats, "概览 总消耗 overview", focus = false)
    entry(R.string.settings_token_stats_calls_tab, null, SettingsSection.TokenStats, "请求日志 类型 状态 筛选 request log filter", focus = false)
    entry(R.string.settings_token_stats_analysis_tab, null, SettingsSection.TokenStats, "分析 analysis", focus = false)
    entry(R.string.settings_token_stats_total, null, SettingsSection.TokenStats, "总消耗 total usage", focus = false)
    entry(R.string.settings_token_stats_requests, null, SettingsSection.TokenStats, "请求次数 requests", focus = false)
    entry(R.string.settings_token_stats_cost, null, SettingsSection.TokenStats, "费用 成本 cost", focus = false)
    entry(R.string.settings_token_stats_cache_hit_rate, null, SettingsSection.TokenStats, "缓存命中率 cache hit rate", focus = false)
    entry(R.string.settings_token_stats_output_rate, null, SettingsSection.TokenStats, "平均输出速率 output rate", focus = false)
    entry(R.string.settings_token_stats_avg_ttfb, null, SettingsSection.TokenStats, "平均首字节 ttfb", focus = false)
    entry(R.string.settings_token_stats_reset_title, null, SettingsSection.TokenStats, "重置token统计 清空 reset", focus = false)

    // 存储分类与清理
    entry(R.string.storage_total_title, null, SettingsSection.Storage, "应用占用 总占用 used", focus = false)
    entry(R.string.storage_category_chat, null, SettingsSection.Storage, "聊天记录占用 chat history", focus = false)
    entry(R.string.storage_category_container, null, SettingsSection.Storage, "容器占用 container", focus = false)
    entry(R.string.storage_category_container_images, null, SettingsSection.Storage, "容器镜像包占用 images", focus = false)
    entry(R.string.storage_category_workspaces, null, SettingsSection.Storage, "工作区占用 workspaces", focus = false)
    entry(R.string.storage_category_ai_config, null, SettingsSection.Storage, "ai配置 产物 config artifacts", focus = false)
    entry(R.string.storage_category_checkpoints, null, SettingsSection.Storage, "检查点占用 checkpoints", focus = false)
    entry(R.string.storage_category_logs, null, SettingsSection.Storage, "日志占用 logs", focus = false)
    entry(R.string.storage_category_caches, null, SettingsSection.Storage, "缓存占用 caches", focus = false)
    entry(R.string.storage_category_update_packages, null, SettingsSection.Storage, "更新安装包占用 update packages", focus = false)
    entry(R.string.storage_clean_caches, R.string.storage_clean_caches_desc, SettingsSection.Storage, "清理缓存文件 clean caches", focus = false)
    entry(R.string.storage_clean_logs, R.string.storage_clean_logs_desc, SettingsSection.Storage, "清理运行日志 clean logs", focus = false)
    entry(R.string.storage_clean_tool_output, R.string.storage_clean_tool_output_desc, SettingsSection.Storage, "清理工具输出存档 tool output", focus = false)
    entry(R.string.storage_clean_vision, R.string.storage_clean_vision_desc, SettingsSection.Storage, "清理识图会话缓存 vision cache", focus = false)
    entry(R.string.storage_clean_update_packages, R.string.storage_clean_update_packages_desc, SettingsSection.Storage, "清理更新安装包 apk update packages", focus = false)
    entry(R.string.storage_refresh, null, SettingsSection.Storage, "重新统计 刷新 rescan refresh", focus = false)

    // 备份与恢复（整页此前零 entry；还原/恢复同义词互通）
    entry(R.string.backup_tab_local, null, SettingsSection.Backup, "本地备份 local backup", focus = false)
    entry(R.string.backup_net_section, null, SettingsSection.Backup, "网络备份 云端 webdav s3 cloud", focus = false)
    entry(R.string.backup_export_title, R.string.backup_export_subtitle, SettingsSection.Backup, "导出备份 口令加密 export backup", focus = false)
    entry(R.string.backup_import_title, R.string.backup_import_subtitle, SettingsSection.Backup, "导入备份 还原 恢复 import restore", focus = false)
    entry(R.string.backup_sessions_export_title, R.string.backup_sessions_export_subtitle, SettingsSection.Backup, "导出所有会话 export sessions", focus = false)
    entry(R.string.backup_sessions_import_title, R.string.backup_sessions_import_subtitle, SettingsSection.Backup, "导入会话包 还原 import sessions restore", focus = false)
    entry(R.string.backup_select_data, null, SettingsSection.Backup, "选择导出数据 供应商 聊天记录 工作区 技能 记忆 提示词 插件 select data", focus = false)
    // 备份导出新类别逐项登记，搜类别名（如「外观素材」「模型参数」）能直达备份页。
    entry(R.string.backup_data_remote, null, SettingsSection.Backup, "连接与同步 remote sync", focus = false)
    entry(R.string.backup_data_chat_history, null, SettingsSection.Backup, "聊天记录 chat history", focus = false)
    entry(R.string.backup_data_mcp, null, SettingsSection.Backup, "mcp 服务器 servers", focus = false)
    entry(R.string.backup_data_permissions, null, SettingsSection.Backup, "授权规则 permissions", focus = false)
    entry(R.string.backup_data_app_settings, null, SettingsSection.Backup, "应用设置 app settings", focus = false)
    entry(R.string.backup_data_workspace, null, SettingsSection.Backup, "工作区文件 workspace files", focus = false)
    entry(R.string.backup_data_group_chat, null, SettingsSection.Backup, "ai 群聊 group chat", focus = false)
    entry(R.string.backup_data_appearance_assets, null, SettingsSection.Backup, "外观素材 背景图 自定义字体 appearance assets background font", focus = false)
    entry(R.string.backup_data_backup_targets, null, SettingsSection.Backup, "网络备份目标 webdav s3 targets", focus = false)
    entry(R.string.backup_data_ssh_keys, null, SettingsSection.Backup, "ssh 主机指纹 登录私钥 host keys", focus = false)
    entry(R.string.backup_data_im_bridge, null, SettingsSection.Backup, "im 桥接配置 bridge", focus = false)
    entry(R.string.backup_data_session_attachments, null, SettingsSection.Backup, "会话附件文件 attachments", focus = false)
    entry(R.string.backup_data_backup_settings, null, SettingsSection.Backup, "自动备份设置 自动备份口令 明文风险 上次备份 auto backup settings", focus = false)
    entry(R.string.backup_data_model_parameters, null, SettingsSection.Backup, "模型参数 自定义能力 model parameters", focus = false)
    entry(R.string.backup_data_skills, null, SettingsSection.Backup, "技能 子代理定义 skills subagents", focus = false)
    entry(R.string.backup_data_memory, null, SettingsSection.Backup, "记忆 全局 私有项目 memory", focus = false)
    entry(R.string.backup_data_prompts, null, SettingsSection.Backup, "自定义提示词 prompts", focus = false)
    entry(R.string.backup_data_plugins, null, SettingsSection.Backup, "插件配置 plugins", focus = false)
    entry(R.string.backup_data_include_secrets, R.string.backup_data_include_secrets_hint, SettingsSection.Backup, "包含密钥 api key ssh密码 secrets", focus = false)
    entry(R.string.backup_data_credentials, R.string.backup_data_credentials_hint, SettingsSection.Backup, "包含凭证 凭据 credentials", focus = false)
    entry(R.string.backup_auto_backup_section, null, SettingsSection.Backup, "自动备份 自动备份口令 口令 明文风险 明文 风险 上次备份 automatic backup beifen bf", focus = false)
    entry(R.string.backup_auto_backup_enabled, null, SettingsSection.Backup, "启用自动备份 自动备份口令 明文风险 上次备份 enable auto backup", focus = false)
    entry(R.string.backup_auto_backup_frequency, null, SettingsSection.Backup, "备份周期 每天 每周 frequency daily weekly", focus = false)
    entry(R.string.backup_auto_backup_keep, null, SettingsSection.Backup, "保留份数 keep files", focus = false)
    entry(R.string.backup_auto_backup_directory, null, SettingsSection.Backup, "备份目录 directory folder", focus = false)
    entry(R.string.backup_auto_backup_run_now, null, SettingsSection.Backup, "立即自动备份 run now", focus = false)
    entry(R.string.backup_net_add_target, null, SettingsSection.Backup, "添加备份目标 webdav s3 add target", focus = false)
    entry(R.string.backup_net_targets, null, SettingsSection.Backup, "备份目标 targets", focus = false)
    entry(R.string.backup_net_remote_list_title, null, SettingsSection.Backup, "云端备份 恢复 还原 cloud restore", focus = false)
    entry(R.string.backup_net_endpoint, null, SettingsSection.Backup, "备份服务器地址 webdav s3 endpoint url", focus = false)
    entry(R.string.backup_net_bucket, null, SettingsSection.Backup, "存储桶 s3 bucket", focus = false)
    entry(R.string.backup_net_region, null, SettingsSection.Backup, "区域 s3 region", focus = false)
    entry(R.string.backup_restore_categories, null, SettingsSection.Backup, "选择还原内容 恢复 restore categories", focus = false)
    entry(R.string.backup_restore_conflict_policy, null, SettingsSection.Backup, "冲突 覆盖 合并 还原 conflict overwrite merge", focus = false)

    // 日志（整页此前零 entry）
    entry(R.string.log_source_app, null, SettingsSection.Log, "应用日志 app logs", focus = false)
    entry(R.string.log_source_ai, null, SettingsSection.Log, "ai请求日志 request logs", focus = false)
    entry(R.string.log_source_crash, null, SettingsSection.Log, "崩溃追踪 crash traces", focus = false)
    entry(R.string.log_level, null, SettingsSection.Log, "日志等级 debug verbose level", focus = false)
    entry(R.string.log_files, null, SettingsSection.Log, "日志文件 files", focus = false)
    entry(R.string.log_search_hint, null, SettingsSection.Log, "搜索日志 过滤 search filter", focus = false)
    entry(R.string.log_share, null, SettingsSection.Log, "分享日志 share logs", focus = false)
    entry(R.string.log_share_all_zip, null, SettingsSection.Log, "打包全部诊断日志 zip export logs", focus = false)
    entry(R.string.log_path_info, null, SettingsSection.Log, "日志存储路径 paths", focus = false)
    entry(R.string.log_clear_current, null, SettingsSection.Log, "清空当前分类日志 clear", focus = false)
    entry(R.string.log_clear_all, null, SettingsSection.Log, "清空全部日志 clear all", focus = false)
    entry(R.string.log_wrap_lines, null, SettingsSection.Log, "折行 wrap", focus = false)
    entry(R.string.log_follow_latest, null, SettingsSection.Log, "实时滚动 follow live", focus = false)

    // 其余零散补登记
    entry(R.string.settings_category_system_permissions, null, SettingsSection.AppPermissions, "系统权限 system permissions", focus = false)
    entry(R.string.settings_super_island_system_group, null, SettingsSection.SuperIsland, "系统超级岛 流体云 system island fluid cloud", focus = false)
    entry(R.string.perm_tool_add, null, SettingsSection.Permissions, "添加要禁止的工具 禁用工具 deny tool", focus = false)
    entry(R.string.about_check_update, null, SettingsSection.About, "检查更新 check update", focus = false)

    // 动态供应商/模型名：供应商名与模型名都可搜，点击跳供应商分区
    run {
        val providersTitle = resolveString(SettingsSection.Providers.titleRes)
        val seenProviders = HashSet<String>()
        val modelProviders = LinkedHashMap<String, MutableList<String>>()
        args.providers.forEach { provider ->
            val name = provider.name.trim()
            val models = (provider.models + provider.defaultModel + provider.selectedModel)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (name.isNotEmpty() && seenProviders.add(name.lowercase())) {
                items += SettingsSearchItem(
                    title = name,
                    subtitle = listOf(providersTitle, models.take(6).joinToString("、"))
                        .filter { it.isNotBlank() }.joinToString(" · "),
                    keywords = "$name ${provider.type.name} 供应商 厂商 provider vendor ${models.joinToString(" ")}",
                    onClick = { onOpen(SettingsSection.Providers, null) }
                )
            }
            models.forEach { model ->
                val owners = modelProviders.getOrPut(model) { ArrayList() }
                if (name.isNotEmpty() && name !in owners) owners += name
            }
        }
        modelProviders.forEach { (model, owners) ->
            items += SettingsSearchItem(
                title = model,
                subtitle = listOf(providersTitle, owners.joinToString("、"))
                    .filter { it.isNotBlank() }.joinToString(" · "),
                keywords = "$model 模型 model ${owners.joinToString(" ")}",
                onClick = { onOpen(SettingsSection.Providers, null) }
            )
        }
    }

    // 插件设置页入口（按槽位归属分组）
    args.pluginPages.forEach { page ->
        val slotSection = when (page.slot) {
            PluginUiSlots.SETTINGS_GENERAL -> SettingsSection.General
            PluginUiSlots.SETTINGS_AI -> SettingsSection.Providers
            PluginUiSlots.SETTINGS_ENVIRONMENT -> SettingsSection.Container
            PluginUiSlots.SETTINGS_PERMISSIONS -> SettingsSection.Permissions
            PluginUiSlots.SETTINGS_DATA -> SettingsSection.Backup
            PluginUiSlots.SETTINGS_HELP -> SettingsSection.About
            else -> SettingsSection.Plugins
        }
        val title = page.title.resolve(args.pluginLanguageTag)
        items += SettingsSearchItem(
            title = title,
            subtitle = resolveString(slotSection.titleRes),
            keywords = "$title 插件 plugin ${resolveString(slotSection.titleRes)}",
            onClick = { args.onOpenPluginPage(page) }
        )
    }
    return items
}
