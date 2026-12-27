package com.hulicode.feature.agent.domain.permission

import android.content.Context
import androidx.annotation.StringRes
import com.hulicode.R
import com.hulicode.feature.execution.domain.BackendExecutionContext
import dagger.hilt.android.qualifiers.ApplicationContext
import com.hulicode.feature.agent.domain.preferences.ToolSafetyPreferences
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ToolCapability
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工具授权策略引擎：在弹窗之前评估一次工具调用应「自动放行 / 自动拒绝 / 询问」，并在用户选择
 * 「始终允许」后把规则记忆下来。
 *
 * 评估顺序（Bash）：
 *   1) 任一段命中 DENY 规则 → DENY（即便命令不可静态判定，DENY 也对已解析的段生效；可覆盖内置白名单）；
 *   2) 命令不可静态判定（含命令替换/分组/绝对路径重定向等）→ ASK，且不可记忆；
 *   3) 所有段都命中内置安全白名单（ls/git status 等只读命令，见 [BuiltInSafeCommands]）→ ALLOW；
 *   4) 所有段都命中已记忆的 ALLOW 规则 → ALLOW；
 *   5) 否则 → ASK，可记忆前缀为各段的「程序名」或「程序名+子命令」（对 git/npm 等子命令分发器，
 *      记 `git pull` 而非 `git`，使不同子命令各自独立授权）。
 * 非 shell 的 ASK 工具按整工具（pattern=`*`）匹配。
 *
 * [SHIZUKU_TOOL]、[ROOT_TOOL] 与 [PHONE_CONTROL_TOOL] 按高危处理：BUILD 模式一律 ASK 且不可记忆；
 * AUTO 模式是最高权限：命令启发式拦截（变量展开/命令替换/重定向等）全部放行，
 * 仅真正高危的破坏性操作（删系统目录/格式化/关机重启/写块设备等）弹一次确认。
 */
@Singleton
class ToolPermissionPolicyEngine @Inject constructor(
    private val rulesRepo: PermissionRulesRepository,
    private val toolSafetySettings: ToolSafetyPreferences,
    @param:ApplicationContext private val appContext: Context
) {
    private companion object {
        /** Shizuku 工具：以 adb shell 身份直接操作宿主 Android 系统，按高危处理（一律弹窗、不可记忆）。 */
        const val SHIZUKU_TOOL = "Shizuku"

        /** Root 工具：以 root 权限直接操作宿主 Android 系统，按高危处理（一律弹窗、不可记忆）。 */
        const val ROOT_TOOL = "Root"

        /** 无障碍手机控制工具：直接读取界面并执行点击、滑动、输入等，按高危处理（一律弹窗、不可记忆）。 */
        const val PHONE_CONTROL_TOOL = "PhoneControl"

        /** 以 `command` 参数承载 shell 命令、按命令前缀做指令级匹配的工具。 */
        val SHELL_TOOLS = setOf("Bash", SHIZUKU_TOOL, ROOT_TOOL)

        /**
         * 合并后的终端会话工具：其 `start` 动作承载 shell 命令，需走指令级前缀匹配；
         * `send`/`read` 动作不承载命令，按整工具匹配。故在 [evaluate] 中按 action 路由。
         */
        const val TERMINAL_TOOL = "terminal"
        const val TERMINAL_SHELL_ACTION = "start"
        val NON_REMEMBERABLE_CAPABILITIES = setOf(
            ToolCapability.MODIFY_AGENT_CONFIG,
            ToolCapability.MODIFY_CONTAINER_ENV
        )

        /**
         * 合并后的子代理工具：只读与发消息操作（read/list/send）自动放行，无需弹窗；
         * 写操作（create/stop）走正常规则评估；del（删除子会话及全部消息）不可逆，
         * 只支持单次放行，不落入「始终允许」记忆——否则一次 ALWAYS 会让后续删除全部静默。
         */
        const val TASK_TOOL = "task"
        private val TASK_AUTO_ACTIONS = setOf("read", "list", "send")
        private const val TASK_DELETE_ACTION = "del"

        /**
         * 浏览器工具：navigate/click/fill/select/evaluate/dialog/back/forward/reload/newTab/closeTab/selectTab 为写操作（PLAN 拦截），
         * getText/getHtml/getBackbone/screenshot/console/wait/listTabs 为只读（PLAN 放行）。
         */
        const val BROWSER_TOOL = "browser"
        private val BROWSER_READ_ONLY_ACTIONS = setOf("getText", "getHtml", "getBackbone", "console", "wait", "listTabs")

        /**
         * 提权参数：非 AUTO 模式下，命令因内置安全防护（灾难性 rm）被拒时，
         * 可在调用时置为 true 重试，把硬拒绝降级为一次性用户授权。
         */
        const val ELEVATE_ARG = "elevate"

        /** 容器内 `~` 展开目标（PRoot 以 root 运行）。 */
        const val HOME_DIR = "/root"
        const val HOME_TOKEN = "\$HOME"
        const val HOME_BRACED = "\${HOME}"

        @StringRes
        private val reasonRmRoot = R.string.tool_reason_rm_root
        @StringRes
        private val reasonRmRelative = R.string.tool_reason_rm_relative
        @StringRes
        private val reasonRmHome = R.string.tool_reason_rm_home
        @StringRes
        private val reasonRmWorkspace = R.string.tool_reason_rm_workspace
        @StringRes
        private val reasonRmTmp = R.string.tool_reason_rm_tmp
        @StringRes
        private val reasonRmSystemDir = R.string.tool_reason_rm_system_dir

        /** 相对/通配类删除目标（归一化后判定）：整体删除当前目录或任意内容。 */
        val RELATIVE_WILDCARD_TARGETS = setOf("*", ".*", ".", "..", "../*", "../.*")

        /** 根级通配（`/et*`、`/usr*` 等）可能展开为受保护的系统目录，直接拦截。 */
        val ROOT_LEVEL_GLOB = Regex("^/[^/*?]*[*?]")

        /** 工作区根目录的删除目标（归一化后判定）；工作区的子目录不在此列。 */
        val WORKSPACE_ROOT_TARGETS = setOf("workspace", "workspace/*", "$HOME_DIR/workspace", "$HOME_DIR/workspace/*")

        /** 受保护的系统关键目录：命中其本身或其任意子路径即拦截（`/tmp`、工作区子树单独处理）。 */
        val PROTECTED_SYSTEM_DIRS = setOf(
            "/bin", "/boot", "/dev", "/etc", "/home", "/lib", "/lib64", "/lost+found",
            "/media", "/mnt", "/opt", "/proc", "/root", "/run", "/sbin", "/srv", "/sys", "/usr", "/var"
        )

        val FIND_DELETE_COMMAND = Regex("(?:^|[;&|()\\n]|`|\\$\\()\\s*(?:find)\\b[^;&|()]*\\s(?<!['\"\\\\])-delete(?=$|[\\s;&|()])")

        /** AUTO 下仍需确认的格式化/分区类程序（本身即破坏磁盘结构，正常开发几乎不用）。 */
        val FORMAT_PROGRAMS = setOf("wipefs", "blkdiscard", "fdisk", "sfdisk", "parted", "mkswap")

        /** AUTO 下仍需确认的关机/重启类程序。 */
        val POWER_PROGRAMS = setOf("shutdown", "reboot", "poweroff", "halt")

        /** 写块设备目标（dd/shred/truncate/重定向命中才算高危，写普通文件不拦）。 */
        val BLOCK_DEVICE = Regex("^/dev/(?:sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\\d|mmcblk\\d|block/)")

        /** 输出重定向直写块设备（`> /dev/sda`）；`/dev/null` 等安全设备不命中。 */
        val REDIRECT_TO_BLOCK_DEVICE =
            Regex(">>?\\s*['\"]?/dev/(?:sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\\d|mmcblk\\d|block/)")
    }

    enum class Verdict { ALLOW, DENY, ASK }

    /**
     * @param verdict 评估结论。
     * @param rememberablePatterns 当 [verdict] 为 ASK 时，「始终允许」会记忆的模式；为空表示不可记忆
     *   （命令不可静态判定，只能单次放行）。
     */
    data class EvalResult(
        val verdict: Verdict,
        val rememberablePatterns: List<String>,
        val denyReason: String? = null,
        val rememberDisabledReason: String? = null,
        /** ASK 时的弹窗标题覆盖；null 表示用工具默认标题。 */
        val askTitle: String? = null
    )

    fun captureProject(workspacePath: String): PermissionRulesRepository.ProjectContext =
        rulesRepo.captureProject(workspacePath)

    suspend fun evaluate(tool: AgentTool?, toolName: String, args: Map<String, JsonElement>, mode: com.hulicode.feature.agent.domain.model.AgentMode): EvalResult =
        evaluate(tool, toolName, args, mode, null)

    suspend fun evaluate(
        tool: AgentTool?,
        toolName: String,
        args: Map<String, JsonElement>,
        mode: com.hulicode.feature.agent.domain.model.AgentMode,
        project: PermissionRulesRepository.ProjectContext?
    ): EvalResult {
        val capabilities = tool?.effectiveCapabilities(args).orEmpty()
        if (mode == com.hulicode.feature.agent.domain.model.AgentMode.PLAN && isDangerousTool(toolName, args, capabilities)) {
            return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_plan_mode_denied))
        }

        if (mode == com.hulicode.feature.agent.domain.model.AgentMode.AUTO) {
            // AUTO 是最高权限：变量展开（${...}）、命令替换、子 shell、重定向、脚本注入类
            // 启发式拦截一律不做，全部放行；仅真正高危的破坏性操作弹一次确认（不硬拒绝）。
            // 「禁用安全拦截」开启时连高危确认也取消。
            if (!toolSafetySettings.isSafetyInterceptionDisabled()) {
                // 改授权文件等于自我授权，属高危：AUTO 下确认一次，非 AUTO 下仍硬拒绝（见下）。
                protectedPermissionFileWrite(toolName, args)?.let { return autoHighRiskAsk(it) }
                if (isShellTool(toolName, args)) {
                    val command = ((args["command"] ?: args["input"]) as? JsonPrimitive)?.content
                    if (command != null) {
                        autoHighRiskReason(command)?.let { return autoHighRiskAsk(it) }
                    }
                }
            }
            return EvalResult(Verdict.ALLOW, emptyList())
        }

        // 工作区项目授权文件可被写入即可自我授权：非 AUTO 模式禁止经工具/命令修改。
        protectedPermissionFileWrite(toolName, args)?.let { reason ->
            return EvalResult(Verdict.DENY, emptyList(), denyReason = reason)
        }

        if (capabilities == setOf(ToolCapability.READ_AGENT_CONFIG)) {
            return EvalResult(Verdict.ALLOW, emptyList())
        }

        if (toolName == TASK_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase() ?: "create"
            // 只读与发消息动作（read/list/send）：不放行 DENY 规则，其余直接自动放行（不弹窗）。
            if (action in TASK_AUTO_ACTIONS) {
                val rules = loadRules(project).filter { it.toolName == toolName }
                if (rules.any { it.pattern == PermissionRule.WHOLE_TOOL && it.decision == PermissionDecision.DENY }) {
                    return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
                }
                return EvalResult(Verdict.ALLOW, emptyList())
            }
            if (action == TASK_DELETE_ACTION) {
                // 删除子会话及其全部消息不可逆：尊重显式 DENY，其余一律单次确认，不提供
                // 「始终允许」——create/stop 落下的 ALWAYS 记忆不得连带放行删除。
                val rules = loadRules(project).filter { it.toolName == toolName }
                if (rules.any { it.pattern == PermissionRule.WHOLE_TOOL && it.decision == PermissionDecision.DENY }) {
                    return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
                }
                return EvalResult(
                    Verdict.ASK,
                    rememberablePatterns = emptyList(),
                    rememberDisabledReason = appContext.getString(R.string.tool_subagent_delete_remember_disabled_reason)
                )
            }
        }

        if (toolName == PHONE_CONTROL_TOOL) {
            val rules = loadRules(project).filter { it.toolName == toolName }
            if (rules.any { it.pattern == PermissionRule.WHOLE_TOOL && it.decision == PermissionDecision.DENY }) {
                return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
            }
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_phone_control_confirmation_reason)
            )
        }

        val rules = loadRules(project).filter { it.toolName == toolName }
        return if (isShellTool(toolName, args)) {
            val forceAskReasonRes = when (toolName) {
                SHIZUKU_TOOL -> R.string.tool_shizuku_confirmation_reason
                ROOT_TOOL -> R.string.tool_root_confirmation_reason
                else -> null
            }
            evaluateShell(rules, args, forceAskReasonRes = forceAskReasonRes)
        } else {
            evaluateGeneric(rules, capabilities)
        }
    }

    private suspend fun loadRules(project: PermissionRulesRepository.ProjectContext?): List<PermissionRule> =
        if (project == null) rulesRepo.loadEffectiveForCurrentProject()
        else rulesRepo.loadEffectiveForProject(project)

    private fun isDangerousTool(toolName: String, args: Map<String, JsonElement>, capabilities: Set<ToolCapability>): Boolean {
        val dangerousCapabilities = setOf(
            ToolCapability.WRITE_WORKSPACE,
            ToolCapability.EXECUTE_COMMANDS,
            ToolCapability.CONTROL_DEVICE,
            ToolCapability.NETWORK_WRITE,
            ToolCapability.MODIFY_AGENT_CONFIG,
            ToolCapability.MODIFY_CONTAINER_ENV,
            ToolCapability.EXTERNAL_TOOL
        )
        if (capabilities.any { it in dangerousCapabilities }) return true

        // 只读探索工具在 PLAN 模式下永远安全
        val safePlanModeTools = setOf("list", "search")
        if (toolName in safePlanModeTools) return false

        val dangerousTools = setOf(
            "writeFile",
            "editFile",
            "Bash"
        )
        if (toolName in dangerousTools) return true
        if (toolName == TERMINAL_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            return action != "read"
        }
        if (toolName == BROWSER_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()
            return action !in BROWSER_READ_ONLY_ACTIONS
        }
        return false
    }

    /** 是否按 shell 命令前缀匹配：[SHELL_TOOLS] 中的工具，或终端工具的 start/send 动作。 */
    private fun isShellTool(toolName: String, args: Map<String, JsonElement>): Boolean {
        if (toolName in SHELL_TOOLS) return true
        if (toolName == TERMINAL_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            return action == TERMINAL_SHELL_ACTION || action == "send"
        }
        return false
    }

    /** 调用是否携带提权参数（`elevate: true`）。 */
    private fun isElevationRequested(args: Map<String, JsonElement>): Boolean =
        (args[ELEVATE_ARG] as? JsonPrimitive)?.content?.trim()?.lowercase() == "true"

    /**
     * AUTO 下仍需确认的真正高危操作，命中返回原因，否则 null。清单只收不可逆破坏：
     * 灾难性删除（根/系统/工作区根/家目录）、工作区外 `find -delete`、格式化/分区、
     * 关机重启、写块设备。变量展开、命令替换、重定向到普通文件、heredoc 写脚本等
     * 正常开发构造一律不在此列，AUTO 直接放行。参数/搜索词里的程序名不算执行。
     */
    private fun autoHighRiskReason(command: String): String? {
        val analysis = ShellCommandParser.analyze(command)
        val deepSegments = ShellCommandParser.expandDeepSegments(analysis.segments)
        checkCatastrophicRm(deepSegments)?.let { return it }
        if (findDeleteOutsideWorkspace(command)) {
            return appContext.getString(R.string.tool_reason_destructive_command, "find -delete")
        }
        if (REDIRECT_TO_BLOCK_DEVICE.containsMatchIn(command)) {
            return appContext.getString(R.string.tool_reason_destructive_command, "> /dev/*")
        }
        for (seg in deepSegments) {
            val program = seg.firstOrNull()?.substringAfterLast('/') ?: continue
            val args = seg.drop(1)
            val hit = when {
                program.startsWith("mkfs") || program in FORMAT_PROGRAMS -> program
                program in POWER_PROGRAMS -> program
                program == "systemctl" && args.any { it in POWER_PROGRAMS } -> "systemctl ${args.first { it in POWER_PROGRAMS }}"
                program == "init" && args.any { it == "0" || it == "6" } -> "init ${args.first { it == "0" || it == "6" }}"
                program == "svc" && args.firstOrNull() == "power" -> "svc power"
                // dd/shred/truncate 写普通文件是正常开发操作，仅目标为块设备才确认。
                program in setOf("dd", "shred", "truncate") &&
                    args.any { BLOCK_DEVICE.containsMatchIn(it.substringAfter('=')) } -> program
                else -> null
            }
            if (hit != null) {
                return appContext.getString(R.string.tool_reason_destructive_command, hit)
            }
        }
        return null
    }

    /** AUTO 高危确认：弹一次确认、不可记忆，不硬拒绝（用户确认即可执行）。 */
    private fun autoHighRiskAsk(reason: String): EvalResult = EvalResult(
        verdict = Verdict.ASK,
        rememberablePatterns = emptyList(),
        askTitle = appContext.getString(R.string.tool_elevation_ask_title),
        rememberDisabledReason = appContext.getString(R.string.tool_auto_high_risk_reason, reason)
    )

    /**
     * 解析器的触发构造是稳定标识（规则判断与测试断言都依赖它），展示时按当前语言映射为文案。
     */
    private fun localizedConstructs(blockers: List<String>): String =
        blockers.joinToString(appContext.getString(R.string.common_list_separator)) { localizeConstruct(it) }

    private fun localizeConstruct(blocker: String): String = when (blocker) {
        ShellCommandParser.BLOCK_BACKTICK -> appContext.getString(R.string.tool_construct_backtick)
        ShellCommandParser.BLOCK_COMMAND_SUBSTITUTION ->
            appContext.getString(R.string.tool_construct_command_substitution)
        ShellCommandParser.BLOCK_SUBSHELL_GROUP -> appContext.getString(R.string.tool_construct_subshell_group)
        ShellCommandParser.BLOCK_UNCLOSED_QUOTE -> appContext.getString(R.string.tool_construct_unclosed_quote)
        else -> when {
            blocker.startsWith(ShellCommandParser.BLOCK_REDIRECT_ABSOLUTE_PREFIX) -> appContext.getString(
                R.string.tool_construct_redirect_absolute, blocker.removePrefix(ShellCommandParser.BLOCK_REDIRECT_ABSOLUTE_PREFIX)
            )
            blocker.startsWith(ShellCommandParser.BLOCK_REDIRECT_DYNAMIC_PREFIX) -> appContext.getString(
                R.string.tool_construct_redirect_dynamic, blocker.removePrefix(ShellCommandParser.BLOCK_REDIRECT_DYNAMIC_PREFIX)
            )
            blocker.startsWith(ShellCommandParser.BLOCK_REDIRECT_OUTSIDE_PREFIX) -> appContext.getString(
                R.string.tool_construct_redirect_outside_workspace,
                blocker.removePrefix(ShellCommandParser.BLOCK_REDIRECT_OUTSIDE_PREFIX)
            )
            else -> blocker
        }
    }

    /**
     * 非 AUTO 下灾难性删除的裁决：携带提权参数时降级为一次性用户授权（ASK），否则硬拒绝（DENY）
     * 并在原因里提示可提权重试。提权仅对本次调用生效，不可记忆。
     */
    private fun elevationOrDeny(catastrophicReason: String, args: Map<String, JsonElement>): EvalResult =
        if (isElevationRequested(args)) {
            EvalResult(
                verdict = Verdict.ASK,
                rememberablePatterns = emptyList(),
                askTitle = appContext.getString(R.string.tool_elevation_ask_title),
                rememberDisabledReason = appContext.getString(R.string.tool_elevation_remember_disabled_reason)
            )
        } else {
            EvalResult(
                Verdict.DENY,
                emptyList(),
                denyReason = appContext.getString(
                    R.string.tool_elevation_deny_reason, catastrophicReason, "$ELEVATE_ARG: true"
                )
            )
        }

    /** 把「始终允许」的选择落库为 ALLOW 规则（去重交给仓库）。 */
    suspend fun remember(toolName: String, patterns: List<String>, scope: PermissionScope) {
        patterns.distinct().forEach { pattern ->
            rulesRepo.add(scope, PermissionRule(toolName, pattern, PermissionDecision.ALLOW))
        }
    }

    suspend fun remember(toolName: String, patterns: List<String>, project: PermissionRulesRepository.ProjectContext) {
        patterns.distinct().forEach { pattern ->
            rulesRepo.addToProject(project, PermissionRule(toolName, pattern, PermissionDecision.ALLOW))
        }
    }

    private fun evaluateGeneric(rules: List<PermissionRule>, capabilities: Set<ToolCapability>): EvalResult {
        val whole = rules.filter { it.pattern == PermissionRule.WHOLE_TOOL }
        if (whole.any { it.decision == PermissionDecision.DENY }) return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
        if (whole.any { it.decision == PermissionDecision.ALLOW }) return EvalResult(Verdict.ALLOW, emptyList())
        if (capabilities.any { it in NON_REMEMBERABLE_CAPABILITIES }) {
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_config_mutation_remember_disabled_reason)
            )
        }
        return EvalResult(Verdict.ASK, listOf(PermissionRule.WHOLE_TOOL))
    }

    /** `find` 的 `-delete` 只有在目标为工作区外的绝对/上级路径时才算灾难性；工作区内相对查找（`find . ... -delete`）允许。 */
    private fun findDeleteOutsideWorkspace(command: String): Boolean {
        if (!FIND_DELETE_COMMAND.containsMatchIn(command)) return false
        val targetRe = Regex("(?:^|[;&|()\\n]|`|\\$\\()\\s*(?:find)\\s+([^\\s;&|()]+)")
        return targetRe.findAll(command).any { m ->
            val target = m.groupValues[1]
            when {
                target == ".." || target.startsWith("../") -> true
                target.startsWith("/") -> target != "/root/workspace" && !target.startsWith("/root/workspace/")
                else -> false
            }
        }
    }

    /** 工具参数或 shell 命令是否在改工作区项目授权文件（`.hulicode/permissions.json`）。 */
    private fun protectedPermissionFileWrite(toolName: String, args: Map<String, JsonElement>): String? {
        val raw = when {
            toolName == "writeFile" || toolName == "editFile" -> (args["path"] as? JsonPrimitive)?.content
            toolName == "generateImage" -> (args["output_path"] as? JsonPrimitive)?.content
            isShellTool(toolName, args) -> ((args["command"] ?: args["input"]) as? JsonPrimitive)?.content
            else -> null
        } ?: return null
        val normalized = raw.replace('\\', '/').lowercase()
        val hit = if (isShellTool(toolName, args)) {
            normalized.contains(".hulicode/permissions.json")
        } else {
            normalized.trimEnd('/').endsWith(".hulicode/permissions.json")
        }
        return if (hit) appContext.getString(R.string.tool_permission_file_protected) else null
    }

    private fun checkCatastrophicRm(segments: List<List<String>>): String? {
        for (seg in segments) {
            val rmInfo = ShellCommandParser.parseRmInfo(seg)
            if (!rmInfo.isRm) continue
            for (rawPath in rmInfo.targetPaths) {
                catastrophicReasonFor(rawPath)?.let { return it }
            }
        }
        return null
    }

    /** 绑定运行的真实工作区根（SSH 远端路径或本地宿主路径）；用于补齐符号链接别名之外的保护。 */
    private fun boundWorkspaceRoot(): String? =
        BackendExecutionContext.binding()?.workspace?.path
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("/") && it != "/" }

    /** 展开 shell 的 ~ / ~+ / ~- / ~user 写法（容器内 home 为 /root，cwd 为工作区）。 */
    private fun expandShellTilde(raw: String): String {
        val cwd = "$HOME_DIR/workspace"
        return when {
            raw == "~" || raw == "$HOME_TOKEN" || raw == "$HOME_BRACED" -> HOME_DIR
            raw.startsWith("~/") -> HOME_DIR + raw.drop(1)
            raw == "~+" || raw == "~-" -> cwd
            raw.startsWith("~+/") -> cwd + raw.drop(2)
            raw.startsWith("~-/") -> cwd + raw.drop(2)
            Regex("^~[A-Za-z0-9_.-]+(/.*)?$").matches(raw) -> {
                val slash = raw.indexOf('/')
                if (slash >= 0) HOME_DIR + raw.substring(slash) else HOME_DIR
            }
            raw.startsWith("$HOME_TOKEN/") -> HOME_DIR + raw.drop(HOME_TOKEN.length)
            raw.startsWith("$HOME_BRACED/") -> HOME_DIR + raw.drop(HOME_BRACED.length)
            else -> raw
        }
    }

    /** 单个删除目标的裁决：命中受保护范围返回对应原因，否则 null。 */
    private fun catastrophicReasonFor(rawPath: String): String? {
        val raw = rawPath.trim()
        if (raw.isEmpty()) return null
        // 先把 ~user/~+/$HOME 等展开，相对路径按执行 cwd（/root/workspace）绝对化，再做词法归一化——
        // 否则 `rm -rf ../..`、`rm -rf ~+`、`rm -rf ~root` 等会绕过根目录/系统目录保护。
        val expanded = expandShellTilde(raw)
        val absolute = if (expanded.startsWith("/")) expanded else "$HOME_DIR/workspace/$expanded"
        val path = normalizePath(absolute)
        val boundRoot = boundWorkspaceRoot()
        return when {
            path == "/" || path == "/*" -> appContext.getString(reasonRmRoot)
            path in RELATIVE_WILDCARD_TARGETS -> appContext.getString(reasonRmRelative)
            ROOT_LEVEL_GLOB.matches(path) -> appContext.getString(reasonRmSystemDir)
            path == HOME_DIR || path == "$HOME_DIR/*" -> appContext.getString(reasonRmHome)
            path in WORKSPACE_ROOT_TARGETS -> appContext.getString(reasonRmWorkspace)
            boundRoot != null && (path == boundRoot || path == "$boundRoot/*") -> appContext.getString(reasonRmWorkspace)
            // 工作区别名子目录（构建产物等）属正常操作，置于系统目录判定之前放行；
            // 绑定真实根不追加子树豁免，避免把根设到 /etc 等受保护目录下绕过原规则。
            path.startsWith("$HOME_DIR/workspace/") || path.startsWith("workspace/") -> null
            // AI 临时目录（一次性脚本等）允许清理；家目录其余子树仍受系统目录保护。
            path.startsWith("$HOME_DIR/.hulicode/tmp/") -> null
            path == "/tmp" || path == "/tmp/*" -> appContext.getString(reasonRmTmp)
            PROTECTED_SYSTEM_DIRS.any { path == it || path.startsWith("$it/") } -> appContext.getString(reasonRmSystemDir)
            else -> null
        }
    }

    /**
     * 词法路径归一化：把开头的 `~` / `$HOME` / `${HOME}` 展开为容器家目录，折叠重复 `/`，
     * 解析 `.` 与 `..`。纯字符串处理、不访问文件系统，故无法覆盖 `$(...)` 等运行时才可知的路径。
     */
    private fun normalizePath(raw: String): String {
        val expanded = when {
            raw == "~" -> HOME_DIR
            raw.startsWith("~/") -> HOME_DIR + raw.drop(1)
            raw == HOME_TOKEN || raw == HOME_BRACED -> HOME_DIR
            raw.startsWith("$HOME_TOKEN/") -> HOME_DIR + raw.drop(HOME_TOKEN.length)
            raw.startsWith("$HOME_BRACED/") -> HOME_DIR + raw.drop(HOME_BRACED.length)
            else -> raw
        }
        val absolute = expanded.startsWith("/")
        val parts = ArrayDeque<String>()
        for (part in expanded.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeLast() else if (!absolute) parts.addLast("..")
                else -> parts.addLast(part)
            }
        }
        val joined = parts.joinToString("/")
        return when {
            absolute -> "/$joined"
            joined.isEmpty() -> "."
            else -> joined
        }
    }

    private fun evaluateShell(
        rules: List<PermissionRule>,
        args: Map<String, JsonElement>,
        forceAskReasonRes: Int? = null
    ): EvalResult {
        val command = ((args["command"] ?: args["input"]) as? JsonPrimitive)?.content
            ?: return EvalResult(Verdict.ASK, emptyList())

        val analysis = ShellCommandParser.analyze(command)
        val allow = rules.filter { it.decision == PermissionDecision.ALLOW }
        val deny = rules.filter { it.decision == PermissionDecision.DENY }

        // 0) rm 高危操作防护：禁止直接删除系统根目录、工作区根目录或系统关键目录。
        //    携带提权参数时降级为一次性用户授权。先展开包装器/sh -c 等内层命令再判定。
        val deepSegments = ShellCommandParser.expandDeepSegments(analysis.segments)
        val catastrophicReason = checkCatastrophicRm(deepSegments)
        if (catastrophicReason != null) {
            return elevationOrDeny(catastrophicReason, args)
        }
        if (findDeleteOutsideWorkspace(command)) {
            return elevationOrDeny(appContext.getString(R.string.tool_reason_destructive_command, "find -delete"), args)
        }

        // 1) DENY 优先（含对内置安全白名单的覆盖）：任一段命中 DENY 即拒。
        val deniedByPattern = deny.firstOrNull { rule ->
            analysis.segments.any { seg -> ShellCommandParser.matches(rule.pattern, seg) }
        }
        if (deniedByPattern != null) {
            // 回显命中规则与被拦的段：AI 才知道是哪一段越界，而不是整条命令反复重试。
            val segment = analysis.segments.first { ShellCommandParser.matches(deniedByPattern.pattern, it) }
            return EvalResult(
                Verdict.DENY,
                emptyList(),
                denyReason = appContext.getString(
                    R.string.tool_command_rule_denied_detail,
                    deniedByPattern.toCompact(),
                    segment.joinToString(" ")
                )
            )
        }

        // 2) Shizuku / Root 高危工具：无论内置白名单或已记忆规则，一律弹窗且不可记忆。
        if (forceAskReasonRes != null) {
            return EvalResult(Verdict.ASK, emptyList(), rememberDisabledReason = appContext.getString(forceAskReasonRes))
        }

        // 3) 不可静态判定 → 必须弹窗、不可记忆（内置白名单也不适用）。
        if (!analysis.analyzable) {
            return EvalResult(
                Verdict.ASK,
                emptyList(),
                // 把触发构造写进弹窗说明：用户与 AI 都能看出这条命令为什么没法自动判定。
                rememberDisabledReason = appContext.getString(
                    R.string.tool_command_unanalyzable_reason,
                    localizedConstructs(analysis.blockers)
                )
            )
        }

        // 4) 内置安全白名单：每段都命中安全前缀（ls/git status 等）→ 自动放行，不弹窗。
        if (analysis.segments.isNotEmpty() &&
            analysis.segments.all { BuiltInSafeCommands.isSafe(it) }
        ) {
            return EvalResult(Verdict.ALLOW, emptyList())
        }

        // 5) 已记忆的 ALLOW：每段都命中 → 放行。
        // 对 rm 命令进行精细化校验：避免存量或宽泛的 "rm"/"rm -rf" 无目标规则放行高风险删除，
        // 且要求目标集合与记忆规则完全一致（防止 `rm a.txt` 的授权放大为 `rm a.txt b c`）。
        // 段首带环境赋值的段不套用记忆规则（`LESSOPEN=... less` 等可借白名单程序执行任意命令）。
        val allAllowed = analysis.segments.isNotEmpty() &&
            analysis.segments.all { seg ->
                if (ShellCommandParser.hasLeadingEnvAssignment(seg)) return@all false
                val rmInfo = ShellCommandParser.parseRmInfo(seg)
                allow.any { rule ->
                    if (!ShellCommandParser.matches(rule.pattern, seg)) {
                        false
                    } else if (rmInfo.isRm) {
                        val ruleRmInfo = ShellCommandParser.parseRmInfo(rule.pattern.split(Regex("\\s+")))
                        ruleRmInfo.isRm && ruleRmInfo.targetPaths == rmInfo.targetPaths &&
                            (!rmInfo.isRecursive || ruleRmInfo.isRecursive)
                    } else {
                        true
                    }
                }
            }
        if (allAllowed) return EvalResult(Verdict.ALLOW, emptyList())

        // 6) 否则弹窗，可记忆前缀（子命令分发器记 程序名+子命令）。
        val hasRmUnrememberable = analysis.segments.any { seg ->
            val rmInfo = ShellCommandParser.parseRmInfo(seg)
            rmInfo.isRm && (rmInfo.targetPaths.isEmpty() || rmInfo.isRecursive || rmInfo.isWildcard)
        }
        if (hasRmUnrememberable) {
            return EvalResult(
                verdict = Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_rm_unrememberable_reason)
            )
        }

        val rememberable = analysis.segments.mapNotNull { ShellCommandParser.rememberablePrefix(it) }.distinct()
        return EvalResult(Verdict.ASK, rememberable)
    }
}
