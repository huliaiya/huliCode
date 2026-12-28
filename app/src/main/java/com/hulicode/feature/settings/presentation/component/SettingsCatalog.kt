package com.hulicode.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.hulicode.R
import com.hulicode.core.plugin.PluginPage
import com.hulicode.core.plugin.PluginUiSlots

/** 设置搜索索引条目：标题、说明与关键词全部参与匹配；点击后跳转到对应分区或弹层。 */
internal data class SettingsSearchItem(
    val title: String,
    val subtitle: String,
    val keywords: String,
    /** 跳转后在目标页要高亮定位的设置行标题；分区/弹层入口为 null。 */
    val focusTitle: String? = null,
    val onClick: () -> Unit
) {
    fun matches(query: String): Boolean {
        if (query.isEmpty()) return false
        // 去全部空白（含全角空格/制表符），支持「运行中 发送」这类多词查询。
        val normalized = query.replace(Regex("\\s"), "")
        if (normalized.isEmpty()) return false
        if (title.contains(query, ignoreCase = true) ||
            subtitle.contains(query, ignoreCase = true) ||
            keywords.contains(query, ignoreCase = true)
        ) return true
        // 拼接匹配仅对足够长的查询启用，避免单字/双字查询泛滥命中。
        return normalized.length >= 2 &&
            "$title$subtitle$keywords".replace(Regex("\\s"), "").contains(normalized, ignoreCase = true)
    }
}

internal data class SettingsCatalogArgs(
    val onOpenTerminalSettingsSheet: () -> Unit,
    val onOpenBackgroundSheet: () -> Unit,
    val onOpenLanguageSheet: () -> Unit,
    val onOpenManual: () -> Unit,
    val onRerunOnboarding: () -> Unit,
    val pluginPages: List<PluginPage>,
    val pluginLanguageTag: String,
    val onOpenPluginPage: (PluginPage) -> Unit,
    /** 打开分区；第二个参数非空时表示要聚焦高亮的设置行标题（来自搜索命中具体设置项）。 */
    val onOpen: (SettingsSection, String?) -> Unit
)

/**
 * 设置目录单一数据源：菜单与搜索共用同一份条目，避免「菜单有、搜索搜不到」。
 * 页面内具体设置项也进入索引，点击跳转到其所属分区；插件设置页动态追加。
 */
@Composable
internal fun settingsSearchItems(args: SettingsCatalogArgs): List<SettingsSearchItem> {
    val onOpen = args.onOpen
    val items = ArrayList<SettingsSearchItem>()

    @Composable fun section(titleRes: Int, section: SettingsSection, keywords: String = "") {
        val title = stringResource(titleRes)
        items += SettingsSearchItem(
            title = title,
            subtitle = "",
            keywords = "$title $keywords",
            onClick = { if (section == SettingsSection.Menu) Unit else onOpen(section, null) }
        )
    }

    @Composable fun entry(titleRes: Int, descRes: Int?, section: SettingsSection, keywords: String = "") {
        val title = stringResource(titleRes)
        val desc = descRes?.let { stringResource(it) }.orEmpty()
        val sectionTitle = stringResource(section.titleRes)
        items += SettingsSearchItem(
            title = title,
            subtitle = listOf(sectionTitle, desc).filter { it.isNotBlank() }.joinToString(" · "),
            keywords = "$title $desc $sectionTitle $keywords",
            focusTitle = title,
            onClick = { onOpen(section, title) }
        )
    }

    // 一级分区入口（含分组标题，保证按分组名也能搜到）
    section(R.string.settings_general, SettingsSection.General, "通用 偏好 设置 general")
    section(R.string.settings_memory_management, SettingsSection.MemoryManagement, "记忆 全局 会话 项目 memory global session project")
    section(R.string.settings_super_island, SettingsSection.SuperIsland, "超级岛 流体云 悬浮窗 小狐狸 super island fluid cloud floating fox")
    section(R.string.settings_theme_title, SettingsSection.Appearance, "主题 外观 深色 动态颜色 字体 字号 行高 theme appearance font")
    section(R.string.settings_providers, SettingsSection.Providers, "供应商 api key provider model")
    section(R.string.settings_default_models, SettingsSection.DefaultModels, "默认模型 default model")
    section(R.string.settings_mcp, SettingsSection.Mcp, "mcp 工具 server")
    section(R.string.settings_credentials_management, SettingsSection.Credentials, "凭证 凭据 git github gitlab gitee 一键授权 credential token")
    section(R.string.settings_im_bridge, SettingsSection.ImBridge, "qq 微信 飞书 钉钉 桥接 bridge")
    section(R.string.settings_group_chat, SettingsSection.GroupChat, "ai 群聊 智能体 默认模型 group chat")
    section(R.string.settings_skills, SettingsSection.Skills, "技能 skill")
    section(R.string.settings_subagents, SettingsSection.SubAgents, "子代理 subagent")
    section(R.string.settings_subagent_settings, SettingsSection.SubAgentSettings, "子代理 设置 subagent")
    section(R.string.settings_plugins, SettingsSection.Plugins, "插件 plugin")
    section(R.string.prompts_title, SettingsSection.Prompts, "提示词 prompt")
    section(R.string.settings_container, SettingsSection.Container, "容器 镜像 container image instabox")
    section(R.string.proxy_title, SettingsSection.Proxy, "代理 网络 proxy github 镜像")
    section(R.string.settings_remote_servers, SettingsSection.RemoteServers, "远程 服务器 ssh sftp ftp remote server")
    section(R.string.settings_permissions, SettingsSection.Permissions, "权限 permission 工具 授权")
    section(R.string.settings_app_permissions, SettingsSection.AppPermissions, "应用 权限 app permission")
    section(R.string.settings_category_background, SettingsSection.BackgroundRun, "后台 运行 保活 通知 background")
    section(R.string.settings_push_title, SettingsSection.Push, "推送 通知 push notification webhook smtp")
    section(R.string.settings_session_management, SettingsSection.SessionManagement, "会话 管理 session")
    section(R.string.settings_token_stats_title, SettingsSection.TokenStats, "token 统计 用量 usage")
    section(R.string.settings_storage, SettingsSection.Storage, "存储 空间 storage")
    section(R.string.settings_backup, SettingsSection.Backup, "备份 恢复 backup")
    section(R.string.settings_log, SettingsSection.Log, "")
    section(R.string.settings_sponsor, SettingsSection.Sponsor, "赞助 爱发电 sponsor")
    section(R.string.settings_about, SettingsSection.About, "关于 更新 about update")
    section(R.string.appearance_pack_title, SettingsSection.ThemePacks, "主题包 图标 theme pack")
    section(R.string.container_download_image, SettingsSection.ContainerDownloads, "下载 镜像 image download")

    // 弹层/动作入口（分组名已通过各分区条目的 subtitle 参与匹配）
    items += SettingsSearchItem(title = stringResource(R.string.terminal_settings_title), subtitle = stringResource(R.string.settings_category_general), keywords = "终端 terminal", onClick = args.onOpenTerminalSettingsSheet)
    items += SettingsSearchItem(title = stringResource(R.string.settings_background_image), subtitle = stringResource(R.string.settings_category_general), keywords = "背景 图片 background", onClick = args.onOpenBackgroundSheet)
    items += SettingsSearchItem(title = stringResource(R.string.settings_language), subtitle = stringResource(R.string.settings_category_general), keywords = "语言 language", onClick = args.onOpenLanguageSheet)
    items += SettingsSearchItem(title = stringResource(R.string.settings_user_guide), subtitle = stringResource(R.string.settings_category_help), keywords = "使用 手册 文档 guide manual", onClick = args.onOpenManual)
    items += SettingsSearchItem(title = stringResource(R.string.settings_rerun_onboarding), subtitle = stringResource(R.string.settings_category_help), keywords = "引导 onboarding", onClick = args.onRerunOnboarding)

    // 页内所有具体设置项（含说明文案，保证搜描述也能命中）
    entry(R.string.memory_mgmt_global_title, R.string.memory_mgmt_global_desc, SettingsSection.MemoryManagement, "全局 记忆 global memory")
    entry(R.string.memory_mgmt_sessions_title, R.string.memory_mgmt_sessions_desc, SettingsSection.MemoryManagement, "会话 项目 记忆 session project memory")
    entry(R.string.prompts_field_basic, null, SettingsSection.Prompts, "")
    entry(R.string.prompts_disable_builtin, R.string.prompts_disable_builtin_hint, SettingsSection.Prompts, "")
    entry(R.string.skills_summary, null, SettingsSection.Prompts, "")
    entry(R.string.prompts_field_summary, null, SettingsSection.Prompts, "")
    entry(R.string.settings_network_github_title, null, SettingsSection.Proxy, "")
    entry(R.string.settings_github_mirror, R.string.settings_github_mirror_desc, SettingsSection.Proxy, "github 镜像 加速 mirror")
    entry(R.string.proxy_type, null, SettingsSection.Proxy, "")
    entry(R.string.proxy_enable, R.string.proxy_enable_subtitle, SettingsSection.Proxy, "")
    entry(R.string.proxy_test_title, null, SettingsSection.Proxy, "")
    entry(R.string.about_github_repo, R.string.about_star_prompt_desc, SettingsSection.About, "")
    entry(R.string.about_license, null, SettingsSection.About, "")
    entry(R.string.about_star_prompt, R.string.about_star_prompt_desc, SettingsSection.About, "")
    entry(R.string.about_update_channel, null, SettingsSection.About, "")
    entry(R.string.agreement_terms, null, SettingsSection.About, "")
    entry(R.string.about_auto_check_update, R.string.about_auto_check_update_desc, SettingsSection.About, "")
    entry(R.string.agreement_privacy, null, SettingsSection.About, "")
    entry(R.string.settings_agent_sound_title, R.string.settings_agent_sound_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_root, null, SettingsSection.AppPermissions, "")
    entry(R.string.settings_shizuku, null, SettingsSection.AppPermissions, "")
    entry(R.string.settings_network_guide_title, R.string.settings_network_guide_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_keepalive_title, R.string.settings_keepalive_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_apk_install, R.string.settings_permission_apk_install_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_live_notification_title, R.string.settings_live_notification_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_screen_on_title, R.string.settings_screen_on_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_battery, R.string.settings_permission_battery_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_approval_notification_title, R.string.settings_approval_notification_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_accessibility, R.string.settings_permission_accessibility_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_overlay, R.string.settings_permission_overlay_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_autostart_title, R.string.settings_autostart_subtitle, SettingsSection.AppPermissions, "")
    entry(R.string.settings_permission_storage, R.string.settings_permission_storage_desc, SettingsSection.AppPermissions, "")
    entry(R.string.settings_compaction_model, null, SettingsSection.DefaultModels, "")
    entry(R.string.settings_title_model, null, SettingsSection.DefaultModels, "")
    entry(R.string.settings_image_gen_model, null, SettingsSection.DefaultModels, "")
    entry(R.string.settings_vision_model, null, SettingsSection.DefaultModels, "")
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
    entry(R.string.settings_max_iterations_per_run, R.string.settings_max_iterations_per_run_desc, SettingsSection.General, "迭代 上限 轮次 iterations limit")
    entry(R.string.settings_auto_remove_stale_models, R.string.settings_auto_remove_stale_models_desc, SettingsSection.General, "")
    entry(R.string.settings_stream_idle_timeout, R.string.settings_stream_idle_timeout_desc, SettingsSection.General, "")
    entry(R.string.settings_default_session_mode, null, SettingsSection.General, "")
    entry(R.string.settings_goal_pro_mode, R.string.settings_goal_pro_mode_desc, SettingsSection.General, "目标 pro 自动重试 goal retry")
    entry(R.string.settings_goal_max_turns, R.string.settings_goal_max_turns_desc, SettingsSection.General, "")
    entry(R.string.settings_general_models, null, SettingsSection.General, "")
    entry(R.string.settings_general_goal, null, SettingsSection.General, "")
    entry(R.string.settings_general_loop_guard, null, SettingsSection.General, "深度思考 防循环 复读 循环 辅助模型 判定 loop judge")
    entry(R.string.settings_reasoning_max_duration, R.string.settings_reasoning_max_duration_desc, SettingsSection.General, "思考 时长 超时 reasoning timeout")
    entry(R.string.settings_reasoning_max_tokens, R.string.settings_reasoning_max_tokens_desc, SettingsSection.General, "思考 token 上限 reasoning budget")
    entry(R.string.settings_tool_loop_repeat_limit, R.string.settings_tool_loop_repeat_limit_desc, SettingsSection.General, "工具 重复 循环 tool loop")
    entry(R.string.settings_general_network, null, SettingsSection.General, "")
    entry(R.string.settings_compaction_threshold, R.string.settings_compaction_threshold_desc, SettingsSection.General, "")
    entry(R.string.settings_general_input, null, SettingsSection.General, "")
    entry(R.string.settings_run_message_delivery, R.string.settings_run_message_delivery_desc, SettingsSection.General, "运行中 发送 排队 插入 对话 queue interject message while running")
    entry(R.string.settings_general_remote, null, SettingsSection.General, "")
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
    entry(R.string.settings_push_webhook_type, null, SettingsSection.Push, "")
    entry(R.string.settings_push_on_failure, R.string.settings_push_on_failure_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_on_complete, R.string.settings_push_on_complete_desc, SettingsSection.Push, "")
    entry(R.string.settings_push_webhook_title, null, SettingsSection.Push, "")
    entry(R.string.settings_push_smtp_security, null, SettingsSection.Push, "")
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
    entry(R.string.sponsor_methods_header, null, SettingsSection.Sponsor, "")
    entry(R.string.storage_section_breakdown, null, SettingsSection.Storage, "")
    entry(R.string.settings_subagent_max_running, R.string.settings_subagent_max_running_desc, SettingsSection.SubAgentSettings, "")
    entry(R.string.settings_subagent_tiers_header, null, SettingsSection.SubAgentSettings, "")
    entry(R.string.settings_subagent_runtime_header, null, SettingsSection.SubAgentSettings, "")
    entry(R.string.subagent_editor_basic, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_tools_allow, R.string.subagent_editor_tools_allow_hint, SettingsSection.SubAgents, "")
    entry(R.string.subagent_tools, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_tools_deny, R.string.subagent_editor_tools_deny_hint, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_effort, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_model, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_inject, null, SettingsSection.SubAgents, "")
    entry(R.string.subagent_editor_mode, null, SettingsSection.SubAgents, "")
    entry(R.string.appearance_pack_title, null, SettingsSection.Appearance, "")
    entry(R.string.theme_dynamic_color, null, SettingsSection.Appearance, "")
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
    entry(R.string.appearance_pack_background_personal, null, SettingsSection.ThemePacks, "主题包 背景 theme pack background")
    entry(R.string.container_env_vars, null, SettingsSection.Container, "容器 环境变量 env variables")
    entry(R.string.container_extra_bindings, null, SettingsSection.Container, "容器 绑定 挂载 bindings mount")
    entry(R.string.container_extra_proot_args, null, SettingsSection.Container, "容器 proot 参数 args")
    entry(R.string.im_bridge_reply_modes_title, null, SettingsSection.ImBridge, "桥接 回复模式 reply mode")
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
    entry(R.string.settings_permission_notification_title, null, SettingsSection.AppPermissions, "通知 权限 notification permission")
    entry(R.string.settings_approval_channel_blocked, null, SettingsSection.AppPermissions, "审批 通知 渠道 approval channel")
    entry(R.string.subagent_inherit_parent, null, SettingsSection.SubAgents, "子代理 继承 父 subagent inherit parent")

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
            subtitle = stringResource(slotSection.titleRes),
            keywords = "$title 插件 plugin ${stringResource(slotSection.titleRes)}",
            onClick = { args.onOpenPluginPage(page) }
        )
    }
    return items
}
