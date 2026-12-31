package com.hulicode.feature.agent.domain.permission

import android.content.Context
import androidx.annotation.StringRes
import com.hulicode.R
import com.hulicode.feature.execution.domain.BackendExecutionContext
import dagger.hilt.android.qualifiers.ApplicationContext
import com.hulicode.feature.agent.domain.preferences.ToolSafetyPreferences
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.AppControlActions
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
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
    @param:ApplicationContext private val appContext: Context,
    // 浏览器当前页 URL 查询（私网页面读取确认用）；Lazy 避免构造期拉起 WebView，
    // 单测可不传。
    private val browserManager: dagger.Lazy<com.hulicode.feature.agent.domain.tool.browser.BrowserManager>? = null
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

        /** 配置/凭据/设备类工具：AUTO 下写操作仍逐次确认，且永不落「始终允许」记忆。 */
        val SENSITIVE_TOOLS = SensitiveToolArguments.IMMUTABLE_TOOLS

        /** 敏感工具中只读、可在 AUTO 下直接放行的 action。 */
        val SENSITIVE_READ_ACTIONS = mapOf(
            "manageCredentials" to setOf("list"),
            "githubRepo" to setOf("status"),
            // set_disabled_tools 只收窄某 server 的工具面（不新增执行/联网面），
            // AUTO 直接放行；add/import/update/remove/启用仍逐次确认。
            "manageMcp" to setOf("list", "set_disabled_tools"),
            // fetch_model_config 带密钥发网络请求，不是纯只读：AUTO 下也逐次确认。
            "appControl" to (AppControlActions.READ_ONLY - "fetch_model_config"),
            // androidCli 的 install/skills_add/skills_update 会下载并执行官方脚本/
            // 改技能目录，AUTO 下仍逐次确认。preview_list/preview_render 经 Gradle
            // 执行工作区构建脚本——与 AUTO 下 Bash 直接跑 gradle 同级，属普通开发
            // 操作，不再单独弹窗；skills_find/docs_search 只是把 query 发往官方
            // 文档检索（不带凭据），与 webSearch 同级放行。
            // status/skills_list/analyze（工作区内相对路径，见 isSensitiveWrite）
            // 只执行受信安装路径的 android 二进制。
            "androidCli" to setOf(
                "status", "skills_list", "analyze",
                "preview_list", "preview_render", "skills_find", "docs_search"
            )
        )

        /** 永不记忆「始终允许」的程序：本身可写盘/联网/提权/杀进程，记前缀等于长期放行。 */
        val NEVER_REMEMBER_PROGRAMS = setOf(
            "sudo", "su", "doas", "curl", "wget", "nc", "ncat", "socat", "ssh", "scp", "rsync",
            "chmod", "chown", "chgrp", "kill", "killall", "pkill", "dd", "shred", "truncate",
            "mount", "umount", "iptables", "nft", "crontab", "systemctl", "service", "reboot",
            "shutdown", "poweroff", "halt", "mkfs", "wipefs", "fdisk", "parted", "eval", "exec",
            // 可借参数执行命令/任意写盘：sed -i 与 e 命令、awk system()、tar --to-command、
            // make/ninja/cmake 执行构建脚本、openssl/gpg 写文件、zip/unzip 覆盖解压。
            "sed", "awk", "gawk", "mawk", "tar", "make", "ninja", "cmake", "openssl",
            "gpg", "zip", "unzip", "7z", "ln", "install", "tee"
        )

        /** 记忆规则命中时仍须弹窗的可执行/写盘选项（git --output、rg --pre 等）。 */
        val REMEMBERED_DANGEROUS_FLAGS = setOf(
            "--output", "--ext-diff", "--open-files-in-pager", "--pre", "--pre-glob",
            "--hostname-bin", "--pager", "--to-command", "--checkpoint-action"
        )

        /** 子命令分发器中永不记忆的危险子命令（推送/发布/删除类）。 */
        val NEVER_REMEMBER_SUBCOMMANDS = setOf(
            "git push", "git clean", "git reset", "npm publish", "yarn publish", "pnpm publish",
            "docker rm", "docker rmi", "docker prune", "kubectl delete", "kubectl apply",
            "adb shell", "adb install", "adb uninstall", "gh release", "terraform apply",
            "terraform destroy", "apt install", "apt remove", "apt purge", "brew install",
            "brew uninstall", "pip install", "pip uninstall"
        )

        /**
         * 合并后的子代理工具：只读与发消息操作（read/list/send）自动放行，无需弹窗；
         * 写操作（create/stop）走正常规则评估；del（删除子会话及全部消息）不可逆，
         * 只支持单次放行，不落入「始终允许」记忆——否则一次 ALWAYS 会让后续删除全部静默。
         */
        /** 只读但可读任意路径的工具：指向工作区外/敏感路径时强制 ASK。 */
        val SENSITIVE_READ_TOOLS = setOf(
            "readFile", "list", "search", "glob", "sendFile", "viewImage"
        )
        /** search 读隐藏/被忽略文件（.env 等）的 rg 开关。 */
        val SEARCH_HIDDEN_FLAGS = setOf(
            "--hidden", "--no-ignore", "--no-ignore-vcs", "--no-ignore-parent",
            "--no-ignore-global", "--no-ignore-dot", "--unrestricted"
        )

        const val TASK_TOOL = "task"
        // send 是向子代理注入新指令（可唤醒已完成子代理继续执行写操作），不是只读：
        // 此前与 read/list 一起自动放行，等于免确认派活。只放行 read/list。
        private val TASK_AUTO_ACTIONS = setOf("read", "list")
        private const val TASK_DELETE_ACTION = "del"

        /**
         * 浏览器工具：navigate/click/fill/select/evaluate/dialog/back/forward/reload/newTab/closeTab/selectTab 为写操作（PLAN 拦截），
         * getText/getHtml/getBackbone/screenshot/console/wait/listTabs 为只读（PLAN 放行）。
         */
        const val BROWSER_TOOL = "browser"
        private val BROWSER_READ_ONLY_ACTIONS = setOf("getText", "getHtml", "getBackbone", "console", "wait", "listTabs")

        /**
         * 浏览器高危写动作：逐次确认、不可记忆。evaluate 任意 JS、fill 填表、
         * dialog 处理对话框、click/press/select 可提交表单或触发删除类按钮、
         * screenshot 可截取已登录页面——记 action 等于长期放行同类操作。
         */
        private val BROWSER_NEVER_REMEMBER_ACTIONS =
            setOf("evaluate", "fill", "dialog", "click", "press", "select", "screenshot")

        /** 终端/远程连接的不可记忆动作：key 可回车执行已输入命令、close 杀进程、
         *  use/use_local 切换执行环境到远程服务器。 */
        private val ACTION_NEVER_REMEMBER = mapOf(
            TERMINAL_TOOL to setOf("key", "close"),
            "remoteConnection" to setOf("use", "use_local"),
            // androidCli 执行面动作不可记忆：批准一次 preview/install
            // 不得长期放行后续工作区构建脚本执行或脚本下载。
            "androidCli" to setOf(
                "preview_list", "preview_render", "install", "skills_add", "skills_update"
            )
        )

        /**
         * 多 action 工具：「始终允许」按 action 分别记忆（pattern=`action:<action>`），
         * 整工具旧规则不再跨 action 放行——批准 task create 不得连带 stop，
         * 批准 browser navigate 不得连带 evaluate。
         */
        private val ACTION_SCOPED_TOOLS = setOf(BROWSER_TOOL, TASK_TOOL, "remoteConnection", "planMode", TERMINAL_TOOL, "androidCli")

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

        /** AUTO 下仍需确认的格式化/分区类程序（本身即破坏磁盘结构，正常开发几乎不用）。 */
        val FORMAT_PROGRAMS = setOf(
            "wipefs", "blkdiscard", "fdisk", "sfdisk", "parted", "mkswap",
            "mke2fs", "cryptsetup", "lvremove", "vgremove", "pvremove"
        )

        /** AUTO 下仍需确认的关机/重启类程序。 */
        val POWER_PROGRAMS = setOf("shutdown", "reboot", "poweroff", "halt", "telinit")

        /** 写块设备目标（dd/shred/truncate/重定向命中才算高危，写普通文件不拦）。 */
        val BLOCK_DEVICE = Regex("^/dev/(?:sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\\d|mmcblk\\d|block/)")

        /** 输出重定向直写块设备（`> /dev/sda`）；`/dev/null` 等安全设备不命中。 */
        val REDIRECT_TO_BLOCK_DEVICE =
            Regex(">>?\\s*['\"]?/dev/(?:sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\\d|mmcblk\\d|block/)")

        // 管道把下载/解码内容直接喂给解释器执行（curl … | sh、base64 -d | bash）：
        // 远程代码执行，确认一次。sudo/env/command/exec/busybox 等包装器不改变
        // 语义（curl | env sh、curl | sudo -u root bash 同样命中）。
        // 普通管道进解释器（echo '{}' | python3 -m json.tool、cat x | node app.js）
        // 是日常开发构造，左侧不是下载/解码程序时不命中，AUTO 直接放行——
        // 此前任意 `| python3/node` 都弹窗，是「很多还要手动确认」的来源之一。
        val PIPE_TO_SHELL = Regex(
            """(?:^|[;&|]\s*)(?:[^\s|]*/)?(?:curl|wget|base64|xxd)\b[^|]*""" +
                """\|\s*(?:(?:sudo|doas)(?:\s+-\S+(?:\s+[^-]\S*)?)*\s+)?""" +
                """(?:env(?:\s+(?:-\S+|[A-Za-z_][A-Za-z0-9_]*=\S*))*\s+)?""" +
                """(?:tee\s+(?:-\S+\s+)*\S+\s*\|\s*)?""" +
                """(?:command\s+|exec\s+|busybox\s+)?(?:[^\s|]*/)?""" +
                """(?:sh|bash|zsh|dash|ash|python3?|perl|ruby|node)\b"""
        )

        // 下载内容经命令替换/进程替换直接执行（eval "$(curl …)"、bash <(curl …)、
        // bash -c "$(curl …)"、sh -c '`wget …`'）。
        val DOWNLOAD_EXEC = Regex(
            """(?:\b(?:eval|source)\b[^;&|]*\$\(\s*(?:curl|wget)\b|""" +
                """(?:^|[;&|]\s*)(?:[^\s;|]*/)?(?:sh|bash|zsh|dash|ash|source|\.)\s+<\(\s*(?:curl|wget)\b|""" +
                """\b(?:sh|bash|zsh|dash|ash)\s+-[a-z]*c[a-z]*\s+['"][^'"]*(?:\$\(\s*(?:curl|wget)\b|`\s*(?:curl|wget)\b))"""
        )

        /** 解释器代码直写系统文件（open('/etc/passwd','w')、fs.writeFileSync('/etc/…')）。 */
        val INTERPRETER_SYSTEM_WRITE = Regex(
            """(?:open|writeFileSync|writeFile|createWriteStream|Path|write_text|write_bytes|os\.open|fopen)\s*\(\s*['"](?:/etc/|/boot/|/usr/(?:local/)?(?:bin|sbin|lib)/|/root/\.ssh/|~/\.ssh/)"""
        )

        /** 输出重定向直写系统配置目录或 SSH 授权键文件。 */
        val REDIRECT_TO_SYSTEM_CONFIG =
            Regex(""">>?\s*['"]?(?:/etc(?:/|\s|$)|/boot/|/usr/(?:local/)?(?:bin|sbin|lib)/|~/\.ssh/|\${'$'}HOME/\.ssh/|/root/\.ssh/)""")

        /** 解释器代码直接递归删受保护路径（shutil.rmtree('/') 等字符串形态）。 */
        val INTERPRETER_DESTRUCTIVE = Regex(
            """(?:rmtree|removedirs)\s*\(\s*['"](?:/|/etc|/root|/usr|/var|~|\${'$'}HOME)"""
        )

        /** 写系统配置/SSH/块设备的目标路径（tee/cp/mv/install/ln/dd 的目标参数判定）。 */
        val SYSTEM_WRITE_TARGET =
            Regex("""^(?:/etc(?:/|$)|/boot/|/usr/(?:local/)?(?:bin|sbin|lib)/|~/\.ssh/|\${'$'}HOME/\.ssh/|/root/\.ssh/|/dev/(?:sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\d|mmcblk\d|block/))""")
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
        val askTitle: String? = null,
        // 强确认：Shizuku/Root/凭据/高危操作只能在 App 内看完详情批准，
        // 通知栏按钮与消息桥接不得盲批（拒绝不受限）。
        val requiresInAppConfirmation: Boolean = false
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
        val effective = loadRules(project)
        // 权限文件损坏 fail-closed：DENY 规则可能已丢失，任何模式都不放行工具执行
        // （模式切换等基础设施工具除外，否则用户会被锁在当前模式里无法自救）。
        if (effective.loadFailed && toolName !in setOf("planMode", "goalStatus", "messageParent")) {
            return EvalResult(
                Verdict.DENY, emptyList(),
                denyReason = appContext.getString(R.string.tool_permission_file_corrupt)
            )
        }
        // 显式 DENY 规则在所有模式（含 AUTO）最先执行：AUTO 是免确认，不是无视用户禁令。
        denyByRule(effective.rules, toolName, args)?.let { return it }

        if (mode == com.hulicode.feature.agent.domain.model.AgentMode.PLAN && isDangerousTool(toolName, args, capabilities)) {
            return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_plan_mode_denied))
        }

        // 仓库远端写（建仓/加 remote/推送上传）是改远端共享状态：此前 AUTO
        // 下 Bash 里 git push、gh repo create 直接放行，AI 没经同意就建仓
        // 绑定上传。现全模式逐次强确认、不可记忆，也不被「禁用安全拦截」
        // 取消（与凭据强确认同级）；本地 git init/clone/commit 不在此列。
        repoRemoteWriteReason(toolName, args)?.let { operation ->
            return EvalResult(
                verdict = Verdict.ASK,
                rememberablePatterns = emptyList(),
                askTitle = appContext.getString(R.string.tool_elevation_ask_title),
                rememberDisabledReason = appContext.getString(
                    R.string.tool_repo_remote_write_reason, operation
                ),
                requiresInAppConfirmation = true
            )
        }

        // 「禁用安全拦截」必须真正生效：此前开关只在 AUTO 分支里被读、且只用来
        // 跳过高危确认，默认 BUILD 模式完全不读它，敏感写判定又排在开关之前——
        // 用户在工具权限里开启禁用后，普通操作仍大量弹窗。现口径：
        // - AUTO：最高权限，普通工具/命令/文件操作直接放行，仅真正高危
        //   （删系统目录/格式化/关机重启等）与强确认面（凭据、敏感配置、
        //   宿主操控、全局记忆）确认一次；
        // - BUILD + 禁用安全拦截：等同 AUTO 的普通放行与高危确认一次
        //   （不再硬拒绝灾难性删除，改弹一次确认）；
        // - AUTO + 禁用安全拦截：连高危确认与宿主操控确认也取消（设置页
        //   文案承诺），但显式 DENY、凭据/敏感配置强确认、全局记忆仍保留。
        val safetyDisabled = toolSafetySettings.isSafetyInterceptionDisabled()
        val autoLike = mode == com.hulicode.feature.agent.domain.model.AgentMode.AUTO ||
            (mode == com.hulicode.feature.agent.domain.model.AgentMode.BUILD && safetyDisabled)
        if (autoLike) {
            // 全局记忆是跨项目持久指令：静默删除/覆盖等于改写所有未来会话的
            // 长期偏好，逐次强确认且不可记忆，也不被「禁用安全拦截」取消。
            // 项目级记忆随工作区走、影响面限于本项目，仍可静默维护。
            if (isGlobalMemoryWrite(toolName, args)) {
                return autoHighRiskAsk(
                    appContext.getString(R.string.tool_memory_global_auto_reason)
                )
            }
            // 凭据/敏感配置/宿主操控类写操作仍逐次确认（见 isSensitiveWrite
            // 的收窄口径：普通 appControl 设置、androidCli 预览等不再弹窗）。
            // 宿主操控（Shizuku/Root/PhoneControl）仅在 AUTO + 禁用安全拦截
            // 时免确认，与设置页确认框文案一致；BUILD 下仍逐次确认。
            val hostControlExempt = safetyDisabled &&
                mode == com.hulicode.feature.agent.domain.model.AgentMode.AUTO
            if (isSensitiveWrite(toolName, args, hostControlExempt)) {
                return autoHighRiskAsk(appContext.getString(R.string.tool_sensitive_tool_auto_reason, toolName))
            }
            // 启发式拦截一律不做（变量展开/命令替换/子 shell/重定向/脚本注入
            // 全部放行）；仅真正高危的破坏性操作弹一次确认（不硬拒绝）。
            // AUTO + 禁用安全拦截时连高危确认也取消（DENY 规则与强确认除外）。
            if (!hostControlExempt) {
                // 改授权文件等于自我授权，属高危：确认一次（BUILD 未禁用时
                // 仍硬拒绝，见下）。
                protectedPermissionFileWrite(toolName, args, capabilities)?.let { return autoHighRiskAsk(it) }
                // 写工具直写系统/敏感路径（writeFile ~/.ssh/authorized_keys、
                // editFile /etc/passwd）与 shell 重定向同级：确认一次。
                // 仅工作区外普通路径（/sdcard/Download、~/notes 等）不再弹窗——
                // AUTO 下 Bash 重定向写同一路径本就不拦，写工具不应更严。
                if (isSensitiveWritePath(toolName, args, capabilities, systemOnly = true)) {
                    return autoHighRiskAsk(
                        appContext.getString(R.string.tool_reason_destructive_command, toolName)
                    )
                }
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
        protectedPermissionFileWrite(toolName, args, capabilities)?.let { reason ->
            return EvalResult(Verdict.DENY, emptyList(), denyReason = reason)
        }

        if (capabilities == setOf(ToolCapability.READ_AGENT_CONFIG) && toolName != "loadSkill") {
            // 配置读取可枚举凭据元数据/末 4 位、全局记忆、MCP/远程连接：
            // 引擎无法区分桥接非所有者与本地所有者，统一逐次强确认不可记忆，
            // 桥接 allowAll 不得自动批准（rememberablePatterns 为空即信号）。
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_sensitive_read_reason),
                requiresInAppConfirmation = true
            )
        }

        // 只读工具（readFile/list/search/sendFile 等 AUTO_APPROVE）指向工作区外或
        // 敏感路径时强制逐次确认且不可记忆：此前 AUTO_APPROVE 在管线层绕过引擎 ASK，
        // 桥接等非所有者驱动的会话可直接读任意文件。此 ASK 不得被桥接自动批准
        // （rememberablePatterns 为空即信号）。
        if (isSensitiveRead(toolName, args)) {
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_sensitive_read_reason),
                requiresInAppConfirmation = true
            )
        }

        // 写工具指向敏感/工作区外路径：存量整工具 ALLOW 不得连带放行，
        // 逐次确认且不可记忆（与敏感读同口径）。
        if (isSensitiveWritePath(toolName, args, capabilities)) {
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_sensitive_read_reason),
                requiresInAppConfirmation = true
            )
        }

        if (toolName == TASK_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase() ?: "create"
            // 只读与发消息动作（read/list/send）：DENY 已在上方统一处理，其余直接放行。
            if (action in TASK_AUTO_ACTIONS) {
                return EvalResult(Verdict.ALLOW, emptyList())
            }
            if (action == TASK_DELETE_ACTION) {
                // 删除子会话及其全部消息不可逆：一律单次确认，不提供「始终允许」——
                // create/stop 落下的 ALWAYS 记忆不得连带放行删除。
                return EvalResult(
                    Verdict.ASK,
                    rememberablePatterns = emptyList(),
                    rememberDisabledReason = appContext.getString(R.string.tool_subagent_delete_remember_disabled_reason)
                )
            }
        }

        if (toolName == PHONE_CONTROL_TOOL) {
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_phone_control_confirmation_reason),
                requiresInAppConfirmation = true
            )
        }

        if (toolName == BROWSER_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()
            // 只读动作直接放行；写动作（navigate/click/evaluate/fill 等）必须询问——
            // 此前 BrowserTool 默认 AUTO_APPROVE，引擎整工具放行，写操作从不弹窗。
            // 例外：当前页是私网/本地管理页时读取同样逐次确认不可记忆，
            // 防 navigate 私网后 getText 免确认读走内网页面（读取型 SSRF）。
            if (action in BROWSER_READ_ONLY_ACTIONS) {
                val tabId = (args["tab_id"] as? JsonPrimitive)?.content
                    ?: (args["tabId"] as? JsonPrimitive)?.content
                val currentUrl = runCatching { browserManager?.get()?.getUrl(tabId) }
                    .getOrNull().orEmpty()
                if (currentUrl.isNotBlank() && isLocalOrSensitiveBrowserUrl(currentUrl)) {
                    return EvalResult(
                        Verdict.ASK,
                        rememberablePatterns = emptyList(),
                        rememberDisabledReason = appContext.getString(R.string.tool_browser_write_remember_disabled_reason),
                        requiresInAppConfirmation = true
                    )
                }
                return EvalResult(Verdict.ALLOW, emptyList())
            }
            if (action in BROWSER_NEVER_REMEMBER_ACTIONS) {
                return EvalResult(
                    Verdict.ASK,
                    rememberablePatterns = emptyList(),
                    rememberDisabledReason = appContext.getString(R.string.tool_browser_write_remember_disabled_reason),
                    requiresInAppConfirmation = true
                )
            }
            // navigate/newTab 到本地文件/特殊协议：随后 getText 只读自动放行即可读任意
            // 文件（file:///root/.ssh/id_rsa），故逐次确认且不可记忆；普通 http(s)
            // 导航仍可按 action 记忆。
            if (action == "navigate" || action == "newTab") {
                val url = (args["url"] as? JsonPrimitive)?.content?.trim().orEmpty()
                if (isLocalOrSensitiveBrowserUrl(url)) {
                    return EvalResult(
                        Verdict.ASK,
                        rememberablePatterns = emptyList(),
                        rememberDisabledReason = appContext.getString(R.string.tool_browser_write_remember_disabled_reason),
                        requiresInAppConfirmation = true
                    )
                }
            }
        }

        // 终端 send：目标标签可能是 SSH/REPL/密码提示，按本地 shell 审批
        // （安全白名单/记忆规则）会误放行。非 AUTO 一律逐次确认不可记忆。
        // terminal read full=true 读完整历史、省略 tab_id 列全部标签同样逐次确认。
        if (toolName == TERMINAL_TOOL) {
            val terminalAction = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            val fullRead = terminalAction == "read" && (
                (args["full"] as? JsonPrimitive)?.content?.trim()?.lowercase() == "true" ||
                    (args["tab_id"] as? JsonPrimitive)?.content.isNullOrBlank()
                )
            if (terminalAction == "send" || fullRead) {
                return EvalResult(
                    Verdict.ASK,
                    rememberablePatterns = emptyList(),
                    rememberDisabledReason = appContext.getString(R.string.tool_action_remember_disabled_reason),
                    requiresInAppConfirmation = true
                )
            }
        }

        val actionName = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        if (actionName != null && actionName in ACTION_NEVER_REMEMBER[toolName].orEmpty()) {
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_action_remember_disabled_reason)
            )
        }

        val rules = effective.rules.filter { it.toolName == toolName }
        val untrusted = effective.untrustedProjectAllow.filter { it.toolName == toolName }
        val autoApprove = tool?.permissionPolicy == ToolPermissionPolicy.AUTO_APPROVE
        return if (isShellTool(toolName, args)) {
            val forceAskReasonRes = when (toolName) {
                SHIZUKU_TOOL -> R.string.tool_shizuku_confirmation_reason
                ROOT_TOOL -> R.string.tool_root_confirmation_reason
                else -> null
            }
            evaluateShell(rules, args, forceAskReasonRes = forceAskReasonRes, untrustedAllow = untrusted)
        } else {
            evaluateGeneric(toolName, rules, capabilities, untrusted, autoApprove, args)
        }
    }

    private suspend fun loadRules(
        project: PermissionRulesRepository.ProjectContext?
    ): PermissionRulesRepository.EffectiveRules =
        if (project == null) rulesRepo.loadEffectiveRulesForCurrentProject()
        else rulesRepo.loadEffectiveRulesForProject(project)

    /** 浏览器导航目标是否为本地文件/特殊协议/私网地址/敏感路径。 */
    private fun isLocalOrSensitiveBrowserUrl(url: String): Boolean {
        if (url.isEmpty()) return false
        val lower = url.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            // 私网/本地管理页（路由器、NAS、云 metadata、localhost 服务）
            // 导航与读取都逐次确认不可记忆，防读取型 SSRF。
            return isPrivateOrLocalHost(browserHostOf(lower))
        }
        // file:/javascript:/data:/intent:/about:/chrome:/blob:/view-source: 等特殊协议，
        // 以及裸容器路径（/etc/...、~/...、./...、../...）。
        if (Regex("^[a-z][a-z0-9+.-]*:").containsMatchIn(lower)) return true
        if (url.startsWith("/") || url.startsWith("~") ||
            url.startsWith("./") || url.startsWith("../")
        ) {
            return true
        }
        return BuiltInSafeCommands.isOutsideOrSensitiveArg(url)
    }

    /** 从 http(s) URL 提取 host（去 userinfo/端口/IPv6 括号）。 */
    private fun browserHostOf(lowerUrl: String): String {
        val authority = lowerUrl.substringAfter("://")
            .substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@')
        return if (authority.startsWith("[")) {
            authority.substringBefore(']').trim('[', ']')
        } else {
            authority.substringBefore(':')
        }.trimEnd('.')
    }

    /** host 是否私网/本地/链路本地/metadata（含十进制/十六进制/八进制数字 IP 变体）。 */
    private fun isPrivateOrLocalHost(host: String): Boolean {
        if (host.isBlank()) return true
        if (host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host.endsWith(".internal") ||
            host.endsWith(".lan") || host.endsWith(".home") ||
            host == "metadata.google.internal"
        ) {
            return true
        }
        if (host == "::1" || host == "::" ||
            host.startsWith("fe80:") || host.startsWith("fc") && host.contains(':') ||
            host.startsWith("fd") && host.contains(':')
        ) {
            return true
        }
        val ipv4 = parseIpv4Variant(host) ?: return false
        val (a, b) = ipv4
        return a == 0 || a == 10 || a == 127 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127) ||
            a >= 224
    }

    /** 解析点分/单整数/十六进制/八进制 IPv4 变体，返回前两段。 */
    private fun parseIpv4Variant(host: String): Pair<Int, Int>? {
        fun partValue(part: String): Long? = when {
            part.startsWith("0x") -> part.drop(2).toLongOrNull(16)
            part.length > 1 && part.startsWith("0") && part.all { it.isDigit() } ->
                part.toLongOrNull(8)
            part.all { it.isDigit() } && part.isNotEmpty() -> part.toLongOrNull()
            else -> null
        }
        val parts = host.split('.')
        if (parts.size == 1) {
            val value = partValue(parts[0]) ?: return null
            if (value !in 0..0xFFFFFFFFL) return null
            return ((value shr 24) and 0xFF).toInt() to ((value shr 16) and 0xFF).toInt()
        }
        if (parts.size !in 2..4) return null
        val values = parts.map { partValue(it) ?: return null }
        if (values.any { it !in 0..0xFFFFFFFFL }) return null
        val first = values[0].toInt()
        val second = if (parts.size == 2) {
            ((values[1] shr 16) and 0xFF).toInt()
        } else {
            values[1].toInt()
        }
        if (first !in 0..255 || second !in 0..255) return null
        return first to second
    }

    /**
     * 全局记忆写操作：memory 工具 save/edit/delete 且 scope=global。
     * 解析口径与 MemoryTool 一致（trim + 小写；省略 scope 默认 project，
     * 非法 scope 工具侧直接报错，不会落到全局）。
     */
    private fun isGlobalMemoryWrite(toolName: String, args: Map<String, JsonElement>): Boolean {
        if (toolName != "memory") return false
        val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        if (action !in setOf("save", "edit", "delete")) return false
        val scope = (args["scope"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        return scope == "global"
    }

    /**
     * 敏感工具中真正需要逐次确认的写操作。口径收窄（此前 8 个工具的全部
     * 写 action 一刀切弹窗，普通设置/预览/收窄工具面也要手动确认）：
     * - manageCredentials 写、githubRepo create（改远端共享状态）：恒确认；
     * - appControl：仅 [AppControlActions.isSensitiveWrite] 判敏感的调用确认
     *   （凭据/端点/插件/敏感设置键/关禁止截屏等强确认面），普通设置、
     *   会话改名/置顶/模式/目标、关闭工具/技能等直接放行；
     * - manageMcp：新增/导入/改配置/删除/启用确认，list 与
     *   set_disabled_tools（只收窄工具面）、set_enabled=false 直接放行；
     * - androidCli：install/skills_add/skills_update（下载执行脚本）确认，
     *   预览/检索/状态等普通开发操作放行（analyze 工作区外路径除外）；
     * - Shizuku/Root/PhoneControl：宿主操控恒确认，除非 AUTO 已禁用安全
     *   拦截（[hostControlExempt]，与设置页文案承诺一致）。
     */
    private fun isSensitiveWrite(
        toolName: String,
        args: Map<String, JsonElement>,
        hostControlExempt: Boolean = false
    ): Boolean {
        if (toolName !in SENSITIVE_TOOLS) return false
        if (toolName == SHIZUKU_TOOL || toolName == ROOT_TOOL || toolName == PHONE_CONTROL_TOOL) {
            return !hostControlExempt
        }
        if (toolName == "appControl") return AppControlActions.isSensitiveWrite(args)
        val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
        if (toolName == "manageMcp" && action == "set_enabled") {
            // 关闭 server 只收窄执行面；启用等于执行其 command/连其端点，确认。
            val enabled = (args["enabled"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            return enabled != "false"
        }
        val readActions = SENSITIVE_READ_ACTIONS[toolName] ?: return true
        if (action !in readActions) return true
        // analyze 绝对路径/~/.. 可读工作区外任意文件（解析器报错与
        // 元数据都可能带出内容）：自动放行只限工作区内相对
        // 路径，其余逐次确认。判定与工具审批文案共用一份。
        if (toolName == "androidCli" && action == "analyze") {
            val path = (args["path"] as? JsonPrimitive)?.content.orEmpty()
            return !com.hulicode.feature.agent.domain.tool.android.AndroidCliCommands
                .isWorkspaceRelativePath(path)
        }
        return false
    }

    /**
     * 仓库远端写判定：命中返回操作名（如 `git push`），否则 null。
     * 覆盖 shell 里的 git push/send-pack、git remote add/set-url、
     * git config 改 remote.*.url、gh/glab repo create/delete/fork、
     * gh/glab api 写 repos 端点、curl/wget 带数据打建仓 API，以及
     * MCP/插件的建仓/推送类工具名。git init/clone/commit/pull/fetch
     * 是本地或只读远端操作，不命中；git push --dry-run 不写远端，
     * 不命中。命令经深度段展开，sh -c / 命令替换包裹同样识别。
     */
    private fun repoRemoteWriteReason(
        toolName: String,
        args: Map<String, JsonElement>
    ): String? {
        if (toolName.startsWith("mcp__") || toolName.startsWith("plugin__")) {
            val normalized = toolName.lowercase()
            val hit = listOf(
                "create_repository", "create_repo", "push_files",
                "create_or_update_file", "delete_repository", "fork_repository"
            ).firstOrNull { it in normalized }
            if (hit != null) return hit
        }
        if (!isShellTool(toolName, args)) return null
        val command = ((args["command"] ?: args["input"]) as? JsonPrimitive)?.content
            ?: return null
        val deepSegments = ShellCommandParser.expandDeepSegments(
            ShellCommandParser.analyze(command).segments
        )
        for (seg in deepSegments) {
            val program = seg.firstOrNull()?.substringAfterLast('/') ?: continue
            val rest = seg.drop(1)
            val hit = when (program) {
                "git" -> gitRemoteWriteOp(rest)
                "gh", "glab" -> hostCliRemoteWriteOp(program, rest)
                "curl", "wget" -> repoApiWriteOp(program, rest)
                else -> null
            }
            if (hit != null) return hit
        }
        return null
    }

    /** git 子命令判定：跳过全局选项（-C/-c 带值、--git-dir= 等）取子命令。 */
    private fun gitRemoteWriteOp(args: List<String>): String? {
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg in setOf("-C", "-c", "--git-dir", "--work-tree", "--namespace") -> i += 2
                arg.startsWith("-") -> i += 1
                else -> break
            }
        }
        val sub = args.getOrNull(i) ?: return null
        val subArgs = args.drop(i + 1)
        return when (sub) {
            "push", "send-pack", "http-push" -> {
                // --dry-run=false / --no-dry-run 后置覆盖先前 dry-run，
                // 按最后一个相关参数判定，不能见 --dry-run 就放行。
                var dryRun = false
                for (arg in subArgs) {
                    when {
                        arg == "--dry-run" || arg == "-n" -> dryRun = true
                        arg == "--no-dry-run" || arg.startsWith("--dry-run=") ->
                            dryRun = arg.substringAfter('=', "false")
                                .lowercase() in setOf("true", "yes", "on", "1")
                    }
                }
                if (dryRun) null else "git $sub"
            }
            "remote" -> when (subArgs.firstOrNull { !it.startsWith("-") }) {
                "add", "set-url" -> "git remote ${subArgs.first { !it.startsWith("-") }}"
                else -> null
            }
            "config" -> {
                // git config remote.origin.url <url> 等价于绑定远程，同样确认；
                // 只读查询（无值、--get/--list）不命中。
                val positional = subArgs.filter { !it.startsWith("-") }
                val key = positional.firstOrNull()?.lowercase().orEmpty()
                if (key.startsWith("remote.") && (key.endsWith(".url") || key.endsWith(".pushurl")) &&
                    positional.size >= 2
                ) {
                    "git config $key"
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /** gh/glab 判定：repo create/delete/fork 与 api 写 repos 端点。 */
    private fun hostCliRemoteWriteOp(program: String, args: List<String>): String? {
        // 跳过带值全局 flag（如 --hostname x），否则 positional 首项变成主机名漏检。
        val cleaned = mutableListOf<String>()
        var skipNext = false
        for (arg in args) {
            if (skipNext) { skipNext = false; continue }
            if (arg in setOf("--hostname", "--host", "-R", "--repo")) { skipNext = true; continue }
            cleaned.add(arg)
        }
        val positional = cleaned.filter { !it.startsWith("-") }
        if (positional.size >= 2 && positional[0] == "repo" &&
            positional[1] in setOf("create", "delete", "fork")
        ) {
            return "$program repo ${positional[1]}"
        }
        if (positional.firstOrNull() == "api") {
            val writes = args.indices.any { idx ->
                val arg = args[idx]
                (arg in setOf("-X", "--method") &&
                    args.getOrNull(idx + 1)?.uppercase() in
                    setOf("POST", "PUT", "PATCH", "DELETE")) ||
                    arg.startsWith("--method=") &&
                    arg.substringAfter('=').uppercase() in
                    setOf("POST", "PUT", "PATCH", "DELETE") ||
                    arg in setOf("-f", "-F", "--field", "--raw-field", "--input")
            }
            if (writes && args.any { "repos" in it }) return "$program api"
        }
        return null
    }

    /** curl/wget 带数据打建仓 API（GitHub/Gitee/GitLab）判定。 */
    private fun repoApiWriteOp(program: String, args: List<String>): String? {
        val joined = args.joinToString(" ").lowercase()
        val repoEndpoint = "api.github.com" in joined && "/repos" in joined ||
            "gitee.com/api" in joined && "/repos" in joined ||
            "/api/v4/projects" in joined
        if (!repoEndpoint) return null
        val writes = args.indices.any { idx ->
            val arg = args[idx]
            arg in setOf(
                "-d", "--data", "--data-raw", "--data-binary", "--data-urlencode",
                "-F", "--form", "--post-data", "--post-file", "-T", "--upload-file",
                "--json", "--body-data", "--body-file"
            ) || arg.startsWith("--data") || arg.startsWith("--json=") ||
                arg.startsWith("--body-data=") || arg.startsWith("--body-file=") || arg.startsWith("-d") && arg.length > 2 ||
                (arg in setOf("-X", "--request", "--method") &&
                    args.getOrNull(idx + 1)?.uppercase() in
                    setOf("POST", "PUT", "PATCH", "DELETE"))
        }
        return if (writes) "$program repo api" else null
    }

    /**
     * 写能力工具的目标路径是否敏感/系统/工作区外。只看路径状参数键
     * （content 等正文不扫，避免误判）；符号链接 canonical 一并判定。
     */
    private fun isSensitiveWritePath(
        toolName: String,
        args: Map<String, JsonElement>,
        capabilities: Set<ToolCapability>,
        systemOnly: Boolean = false
    ): Boolean {
        if (isShellTool(toolName, args)) return false
        val writeCapable = toolName in setOf("writeFile", "editFile", "generateImage") ||
            toolName.startsWith("mcp__") || toolName.startsWith("plugin__") ||
            capabilities.any {
                it in setOf(
                    ToolCapability.WRITE_WORKSPACE, ToolCapability.EXTERNAL_TOOL,
                    ToolCapability.MODIFY_AGENT_CONFIG, ToolCapability.MODIFY_CONTAINER_ENV,
                    ToolCapability.CONTROL_DEVICE
                )
            }
        if (!writeCapable) return false
        val pathKeys = listOf(
            "path", "paths", "file_path", "filePath", "output_path", "outputPath",
            "file", "files", "destination", "dest", "target", "target_path",
            "filename", "file_name", "filepath", "uri", "url", "source", "src",
            "input_path", "inputPath", "directory", "dir", "folder", "location"
        )
        val keyed = pathKeys.flatMap { collectStrings(args[it]) }
        // MCP/插件工具的参数名不可控：路径状字符串（无空白、含分隔符）全扫，
        // 与 protectedPermissionFileWrite 同口径，防 filename/uri 等清单外键名漏检。
        val external = if (toolName.startsWith("mcp__") || toolName.startsWith("plugin__")) {
            args.values.flatMap { collectStrings(it) }
                .filter { it.none { c -> c.isWhitespace() } && (it.contains('/') || it.contains('\\')) }
        } else {
            emptyList()
        }
        val candidates = (keyed + external).map { it.trim() }.filter { it.isNotEmpty() }
        return candidates.any { raw ->
            // 先折叠 /./ 与重复斜杠再判定：长填充路径此前被 512 字符过滤
            // 直接丢弃，~/.ssh/././…/authorized_keys 可绕过敏感写判定。
            // 折叠后仍超长的路径状参数按敏感处理（fail-closed），不丢弃。
            val candidate = collapseDotSegments(raw)
            if (systemOnly) {
                // AUTO / 禁用安全拦截口径：只拦系统配置/SSH/块设备与凭据类
                // 敏感文件，工作区外普通路径不弹窗（Bash 写同一路径本就不拦）。
                candidate.length > 4096 ||
                    SYSTEM_WRITE_TARGET.containsMatchIn(candidate) ||
                    isSensitiveFilePath(candidate)
            } else {
                candidate.length > 4096 ||
                    SYSTEM_WRITE_TARGET.containsMatchIn(candidate) ||
                    BuiltInSafeCommands.isOutsideOrSensitiveArg(candidate) ||
                    rulesRepo.canonicalOutsideOrSensitive(candidate)
            }
        }
    }

    /**
     * 凭据类敏感文件路径（词法判定）：SSH/GPG/AWS 目录、.env、私钥、
     * 授权文件等。.env.example/.sample/.template 模板不算。
     */
    private fun isSensitiveFilePath(candidate: String): Boolean {
        val lower = candidate.lowercase()
        if (lower.endsWith(".env.example") || lower.endsWith(".env.sample") ||
            lower.endsWith(".env.template")
        ) {
            return false
        }
        return listOf(
            "/.ssh/", "/.gnupg/", "/.aws/", "/.env", "id_rsa", "id_ed25519",
            "/credentials", "credentials-private", "host-private",
            "permissions.json", "permission-trust.json", "mcp-project-trust.json",
            ".pem", ".key", "keystore", "/.netrc", "git-credentials",
            "credential-env", "mcp-oauth", "generic-credentials",
            "authorized_keys"
        ).any { lower.contains(it) } ||
            lower == ".env" || lower.startsWith(".env.") ||
            lower.startsWith("~/.ssh") || lower.startsWith(".ssh/")
    }

    /** 折叠路径中的 . 段与重复斜杠（保留前导 ~/ 与绝对路径语义），供敏感判定。 */
    private fun collapseDotSegments(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'')
        if (!trimmed.contains('/')) return trimmed
        val prefix = when {
            trimmed.startsWith("~/") -> "~/"
            trimmed.startsWith("/") -> "/"
            else -> ""
        }
        val body = trimmed.removePrefix(prefix)
        val parts = body.split('/').filter { it.isNotEmpty() && it != "." }
        return prefix + parts.joinToString("/")
    }

    /**
     * 显式 DENY 规则判定（所有模式最先执行）：整工具 DENY 直接命中；
     * shell 工具按段（含包装器/内层命令展开的深度段）匹配 DENY 前缀。
     */
    private fun denyByRule(
        rules: List<PermissionRule>,
        toolName: String,
        args: Map<String, JsonElement>
    ): EvalResult? {
        val deny = rules.filter { it.toolName == toolName && it.decision == PermissionDecision.DENY }
        if (deny.isEmpty()) return null
        if (deny.any { it.pattern == PermissionRule.WHOLE_TOOL }) {
            return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
        }
        val actionPattern = actionPatternOf(toolName, args)
        if (actionPattern != null && deny.any { it.pattern == actionPattern }) {
            return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
        }
        if (!isShellTool(toolName, args)) return null
        val command = ((args["command"] ?: args["input"]) as? JsonPrimitive)?.content ?: return null
        val analysis = ShellCommandParser.analyze(command)
        val segments = analysis.segments + ShellCommandParser.expandDeepSegments(analysis.segments)
        val hit = deny.firstOrNull { rule -> segments.any { ShellCommandParser.matchesDeny(rule.pattern, it) } }
            ?: return null
        val segment = segments.first { ShellCommandParser.matchesDeny(hit.pattern, it) }
        return EvalResult(
            Verdict.DENY,
            emptyList(),
            denyReason = appContext.getString(
                R.string.tool_command_rule_denied_detail,
                hit.toCompact(),
                segment.joinToString(" ")
            )
        )
    }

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
        // PLAN 能力一致性：task 的 create/send/stop/del 可派生子代理执行写操作，
        // PLAN 下只放行只读动作（read/list）。
        if (toolName == TASK_TOOL) {
            val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            return action !in setOf("read", "list")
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
    // 目标路径（按 cwd 解析相对路径后）是否落在系统目录/SSH/块设备：
    // 工作区子树与 /tmp 是正常开发区，不算；家目录其余部分（.ssh/.hulicode 等）算。
    private fun isSystemWritePath(raw: String, cwd: String): Boolean {
        val value = raw.substringAfter('=').trim('"', '\'')
        if (value.isBlank() || value.startsWith("-")) return false
        if (SYSTEM_WRITE_TARGET.containsMatchIn(value)) return true
        val resolved = resolveAgainstCwd(value, cwd)
        if (resolved == "$HOME_DIR/workspace" || resolved.startsWith("$HOME_DIR/workspace/")) {
            return false
        }
        if (resolved == "/tmp" || resolved.startsWith("/tmp/")) return false
        return PROTECTED_SYSTEM_DIRS.any { resolved == it || resolved.startsWith("$it/") }
    }

    private fun autoHighRiskReason(command: String): String? {
        val analysis = ShellCommandParser.analyze(command)
        val deepSegments = ShellCommandParser.expandDeepSegments(analysis.segments)
        checkCatastrophicRm(deepSegments)?.let { return it }
        if (findDeleteOutsideWorkspace(deepSegments)) {
            return appContext.getString(R.string.tool_reason_destructive_command, "find -delete")
        }
        if (REDIRECT_TO_BLOCK_DEVICE.containsMatchIn(command)) {
            return appContext.getString(R.string.tool_reason_destructive_command, "> /dev/*")
        }
        // 下载内容直接管道进 shell 执行（curl | sh、base64 -d | bash）：远程代码执行，确认一次。
        if (PIPE_TO_SHELL.containsMatchIn(command) || DOWNLOAD_EXEC.containsMatchIn(command) ||
            INTERPRETER_DESTRUCTIVE.containsMatchIn(command) ||
            INTERPRETER_SYSTEM_WRITE.containsMatchIn(command)
        ) {
            return appContext.getString(R.string.tool_reason_destructive_command, "| sh")
        }
        // cd 进系统目录后相对重定向写文件（cd /etc && echo x > passwd）。
        if (cdThenRelativeRedirectToSystem(command)) {
            return appContext.getString(R.string.tool_reason_destructive_command, "> /etc/*")
        }
        // 重定向直写系统配置/SSH 授权键：持久化后门形态，确认一次。
        if (REDIRECT_TO_SYSTEM_CONFIG.containsMatchIn(command)) {
            return appContext.getString(R.string.tool_reason_destructive_command, "> /etc/*")
        }
        var cwd = "$HOME_DIR/workspace"
        val downloadedFiles = mutableSetOf<String>()
        for (seg in deepSegments) {
            val program = seg.firstOrNull()?.substringAfterLast('/') ?: continue
            if (program == "cd" || program == "pushd") {
                cwd = resolveCdTarget(cdTargetOf(seg), cwd)
                continue
            }
            val args = seg.drop(1)
            // curl -o x && sh x：下载落盘后执行同一文件，远程代码执行确认一次。
            if (program in setOf("curl", "wget")) {
                downloadOutputOf(program, args)?.let {
                    downloadedFiles += resolveAgainstCwd(it, cwd)
                }
            }
            if (program in setOf("sh", "bash", "zsh", "dash", "ash", "source", ".") ||
                seg.firstOrNull()?.startsWith("./") == true ||
                seg.firstOrNull()?.startsWith("/") == true
            ) {
                val executed = when {
                    program in setOf("sh", "bash", "zsh", "dash", "ash", "source", ".") ->
                        args.firstOrNull { !it.startsWith("-") }
                    else -> seg.firstOrNull()
                }
                if (executed != null &&
                    resolveAgainstCwd(executed, cwd) in downloadedFiles
                ) {
                    return appContext.getString(
                        R.string.tool_reason_destructive_command, "curl -o; sh"
                    )
                }
            }
            val hit = when {
                program.startsWith("mkfs") || program in FORMAT_PROGRAMS -> program
                program in POWER_PROGRAMS -> program
                program == "systemctl" && args.any { it in POWER_PROGRAMS } -> "systemctl ${args.first { it in POWER_PROGRAMS }}"
                program == "init" && args.any { it == "0" || it == "6" } -> "init ${args.first { it == "0" || it == "6" }}"
                program == "svc" && args.firstOrNull() == "power" -> "svc power"
                // dd/shred/truncate 写工作区普通文件是正常开发操作；目标为块设备或
                // 系统文件（truncate -s 0 /etc/passwd、shred ~/.ssh/id_rsa、
                // cd /etc && shred passwd）是不可逆破坏，确认一次。
                program in setOf("shred", "truncate") &&
                    args.any { isSystemWritePath(it, cwd) } -> program
                program == "dd" && args.any {
                    it.startsWith("of=") && isSystemWritePath(it, cwd)
                } -> program
                // 递归改权限/属主作用于根/系统/家目录：可把整个系统改成全员可写。
                program in setOf("chmod", "chown", "chgrp") &&
                    args.any { it == "-R" || it == "--recursive" || (it.startsWith("-") && it.contains('R')) } &&
                    args.any { catastrophicReasonFor(it) != null || it == "/" || it == "~" } -> "$program -R"
                // kill -1 / killall 全部进程。
                program == "kill" && args.any { it == "-1" } -> "kill -1"
                program in setOf("killall", "pkill") && args.isEmpty() -> program
                // git clean 强制删未跟踪文件（含忽略文件）不可恢复。
                program == "git" && args.firstOrNull() == "clean" &&
                    args.any { it.startsWith("-") && it.contains('f') && it.contains('x') } -> "git clean -fx"
                program == "docker" && args.take(2) == listOf("system", "prune") -> "docker system prune"
                program == "crontab" && args.any { it == "-r" } -> "crontab -r"
                // telinit/init 切运行级别关机重启；loginctl poweroff/reboot 同理。
                program == "telinit" && args.any { it == "0" || it == "6" } -> "telinit ${args.first { it == "0" || it == "6" }}"
                program == "loginctl" && args.any { it in POWER_PROGRAMS } -> "loginctl ${args.first { it in POWER_PROGRAMS }}"
                // tee/cp/mv/install/ln 直写系统配置、SSH 目录或块设备：与重定向直写同级，
                // 此前 `echo x | tee /etc/cron.d/x` 在 AUTO 下静默放行。
                program == "tee" && args.any { isSystemWritePath(it, cwd) } -> program
                // cp/mv/install/ln -t/--target-directory 指定目标目录（cp -t /etc x）。
                program in setOf("cp", "mv", "install", "ln") &&
                    targetDirectoryOf(args)?.let { isSystemWritePath(it, cwd) } == true -> program
                // cp/mv/install/ln 只看目标（最后一个非 flag 参数），读系统文件不算写。
                program in setOf("cp", "mv", "install", "ln") &&
                    args.lastOrNull { !it.startsWith("-") }
                        ?.let { isSystemWritePath(it, cwd) } == true -> program
                // mv 把系统文件移走（mv /etc/passwd /tmp）同样破坏系统，只看目标会漏。
                program == "mv" && args.filter { !it.startsWith("-") }.dropLast(1)
                    .any { isSystemWritePath(it, cwd) } -> program
                // chmod/chown 作用于系统/SSH 文件（非递归也算）：改权限即开后门。
                program in setOf("chmod", "chown", "chgrp") &&
                    args.any { isSystemWritePath(it, cwd) } -> program
                // sed/perl/ruby 原地编辑系统文件（sed -i ... /etc/passwd）。
                program in setOf("sed", "perl", "ruby") &&
                    args.any { it == "-i" || (it.startsWith("-i") && !it.startsWith("--")) } &&
                    args.any { isSystemWritePath(it, cwd) } -> "$program -i"
                else -> null
            }
            if (hit != null) {
                return appContext.getString(R.string.tool_reason_destructive_command, hit)
            }
        }
        return null
    }

    /** cp/mv/install/ln 的 -t/--target-directory 目标目录（组合 flag 形态一并认）。 */
    private fun targetDirectoryOf(args: List<String>): String? {
        for (i in args.indices) {
            val arg = args[i]
            when {
                arg == "-t" || arg == "--target-directory" ->
                    return args.getOrNull(i + 1)
                arg.startsWith("--target-directory=") ->
                    return arg.substringAfter('=')
                arg.startsWith("-") && !arg.startsWith("--") && arg.length > 2 &&
                    arg.drop(1).contains('t') -> {
                    val afterT = arg.substringAfter('t')
                    return afterT.ifEmpty { args.getOrNull(i + 1) }
                }
            }
        }
        return null
    }

    /** curl/wget 下载落盘目标（-o/-O/--output/--output-document）。 */
    private fun downloadOutputOf(program: String, args: List<String>): String? {
        for (i in args.indices) {
            val arg = args[i]
            when {
                arg in setOf("-o", "--output", "--output-document") ->
                    return args.getOrNull(i + 1)
                arg.startsWith("--output=") -> return arg.substringAfter('=')
                arg.startsWith("--output-document=") -> return arg.substringAfter('=')
                program == "curl" && arg.startsWith("-o") && arg.length > 2 ->
                    return arg.drop(2)
                program == "wget" && arg.startsWith("-O") && arg.length > 2 ->
                    return arg.drop(2)
                program == "wget" && arg == "-O" -> return args.getOrNull(i + 1)
            }
        }
        return null
    }

    /** cd 进系统目录后相对路径输出重定向（cd /etc && echo x > passwd）。 */
    private fun cdThenRelativeRedirectToSystem(command: String): Boolean {
        val cdPattern = Regex(
            """\bcd\s+['"]?(/etc|/boot|/usr(?:/local)?/(?:bin|sbin|lib)|/root/\.ssh|~/\.ssh)(?:/[^;&|\s'"]*)?['"]?\s*(?:&&|;|\|\|)"""
        )
        val match = cdPattern.find(command) ?: return false
        val rest = command.substring(match.range.last + 1)
        // 后续段出现相对目标输出重定向（非 /dev/null 等安全设备、非 fd 复制）。
        val redirect = Regex(""">>?\s*['"]?([A-Za-z0-9._][A-Za-z0-9._/-]*)""")
            .find(rest) ?: return false
        val target = redirect.groupValues[1]
        return !target.startsWith("/") && target !in setOf("dev/null")
    }

    /** AUTO 高危确认：弹一次确认、不可记忆，不硬拒绝（用户确认即可执行）。 */
    private fun autoHighRiskAsk(reason: String): EvalResult = EvalResult(
        verdict = Verdict.ASK,
        rememberablePatterns = emptyList(),
        askTitle = appContext.getString(R.string.tool_elevation_ask_title),
        rememberDisabledReason = appContext.getString(R.string.tool_auto_high_risk_reason, reason),
        requiresInAppConfirmation = true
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
            blocker.startsWith(ShellCommandParser.BLOCK_REDIRECT_INPUT_PREFIX) -> appContext.getString(
                R.string.tool_construct_redirect_input,
                blocker.removePrefix(ShellCommandParser.BLOCK_REDIRECT_INPUT_PREFIX)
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
                rememberDisabledReason = appContext.getString(R.string.tool_elevation_remember_disabled_reason),
                requiresInAppConfirmation = true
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

    /** 只读探索/取文件工具是否指向工作区外或敏感路径。 */
    private fun isSensitiveRead(toolName: String, args: Map<String, JsonElement>): Boolean {
        if (toolName !in SENSITIVE_READ_TOOLS) return false
        // 路径类参数递归收集：sendFile 的 paths 是数组，此前只读 JsonPrimitive 直接漏掉，
        // `sendFile(paths=["~/.ssh/id_rsa"])` 可免确认外发。
        // viewImage 的路径在 images 数组里（此前不在收集清单，敏感图片免确认直读）；
        // image/file/files/uri 为同类工具的常见键名一并收集。
        val rawValues = listOf(
            "path", "paths", "args", "file_path", "filePath", "output_path",
            "images", "image", "file", "files", "uri", "uris"
        ).flatMap { key -> collectStrings(args[key]) }
        if (rawValues.isEmpty()) return false
        val tokens = rawValues.flatMap { it.split(Regex("\\s+")) }
            .map { it.trim('"', '\'', ',', ';') }.filter { it.isNotEmpty() }
        // search 带 --hidden/--no-ignore/-u 会读 .env 等隐藏/忽略文件：
        // 目标路径本身在工作区内也必须逐次确认。组合短 flag（-nu）与 --flag=value
        // 形态同样算；-L/--follow 跟随符号链接可读工作区外文件，一并逐次确认。
        if (toolName == "search" && tokens.any { token ->
                token in SEARCH_HIDDEN_FLAGS ||
                    SEARCH_HIDDEN_FLAGS.any { token.startsWith("$it=") } ||
                    token == "--follow" || token.startsWith("--follow=") ||
                    (token.startsWith("-") && !token.startsWith("--") && token.length > 1 &&
                        token.drop(1).any { it == 'u' || it == 'L' })
            }
        ) {
            return true
        }
        // list -a/-A/-f 显示隐藏文件再加 -R 递归：会枚举 .hulicode/.ssh 等目录结构
        // （含 permissions.json 等敏感文件名），逐次确认。单独 -la 只看当前层不拦。
        if (toolName == "list") {
            val shortFlags = tokens.filter {
                it.startsWith("-") && !it.startsWith("--") && it.length > 1
            }.flatMap { it.drop(1).toList() }.toSet()
            val showHidden = shortFlags.any { it == 'a' || it == 'A' || it == 'f' } ||
                tokens.any { it == "--all" || it == "--almost-all" }
            val recursive = 'R' in shortFlags || "--recursive" in tokens
            if (showHidden && recursive) return true
        }
        return tokens.any { token ->
            BuiltInSafeCommands.isOutsideOrSensitiveArg(token) ||
                // 符号链接：词法在工作区内、canonical 落到工作区外/敏感目录同样逐次确认。
                (!token.startsWith("-") && rulesRepo.canonicalOutsideOrSensitive(token))
        }
    }

    private fun collectStrings(element: JsonElement?): List<String> = when (element) {
        is JsonPrimitive -> if (element.isString) listOf(element.content) else emptyList()
        is JsonArray -> element.flatMap { collectStrings(it) }
        is JsonObject -> element.values.flatMap { collectStrings(it) }
        else -> emptyList()
    }

    private fun evaluateGeneric(
        toolName: String,
        rules: List<PermissionRule>,
        capabilities: Set<ToolCapability>,
        untrustedAllow: List<PermissionRule> = emptyList(),
        autoApprove: Boolean = false,
        args: Map<String, JsonElement> = emptyMap()
    ): EvalResult {
        val whole = rules.filter { it.pattern == PermissionRule.WHOLE_TOOL }
        if (whole.any { it.decision == PermissionDecision.DENY }) return EvalResult(Verdict.DENY, emptyList(), denyReason = appContext.getString(R.string.tool_permission_rule_denied))
        val nonRememberable = toolName in SENSITIVE_TOOLS ||
            capabilities.any { it in NON_REMEMBERABLE_CAPABILITIES }
        // 多 action 工具按 action 记忆：存量整工具 ALLOW 不再跨 action 放行，
        // 只有本 action 的 action:<action> 规则命中才自动放行。
        val actionPattern = actionPatternOf(toolName, args)
        if (!nonRememberable && actionPattern != null &&
            rules.any { it.pattern == actionPattern && it.decision == PermissionDecision.ALLOW }
        ) {
            return EvalResult(Verdict.ALLOW, emptyList())
        }
        // 敏感/配置类工具的存量整工具 ALLOW 不再生效：一次「始终允许」不得长期放行持久化提权。
        if (!nonRememberable && actionPattern == null &&
            whole.any { it.decision == PermissionDecision.ALLOW }
        ) {
            return EvalResult(Verdict.ALLOW, emptyList())
        }
        // AUTO_APPROVE 工具由引擎直接 ALLOW（敏感读已在上方强制 ASK、DENY 已优先）：
        // 管线层不再凭 AUTO_APPROVE 绕过 ASK，引擎结论即最终结论。
        if (autoApprove && !nonRememberable && toolName != BROWSER_TOOL) {
            return EvalResult(Verdict.ALLOW, emptyList())
        }
        if (nonRememberable) {
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_config_mutation_remember_disabled_reason),
                requiresInAppConfirmation = true
            )
        }
        val rememberable = listOf(actionPattern ?: PermissionRule.WHOLE_TOOL)
        if (untrustedAllow.any { it.pattern == PermissionRule.WHOLE_TOOL || it.pattern == actionPattern }) {
            // 项目规则未获信任：弹窗确认，选「始终允许」即信任该项目规则集（见仓库层）。
            return EvalResult(
                Verdict.ASK,
                rememberablePatterns = rememberable,
                askTitle = appContext.getString(R.string.tool_project_rules_untrusted)
            )
        }
        return EvalResult(Verdict.ASK, rememberable)
    }

    /** 多 action 工具的记忆 pattern；非此类工具或无 action 时为 null（整工具记忆）。 */
    private fun actionPatternOf(toolName: String, args: Map<String, JsonElement>): String? {
        if (toolName !in ACTION_SCOPED_TOOLS) return null
        val action = (args["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: return null
        return "action:$action"
    }

    /**
     * `find -delete` 灾难判定（按段顺序跟踪 `cd` 后的 cwd 解析相对目标）：
     * 目标在工作区外（`cd / && find . -delete`、`/etc`、`../..`）一律算灾难；
     * 工作区根无过滤全删（`find . -delete`，等价 `rm -rf workspace/ *`）同样算；
     * 工作区内带过滤条件的清理（`find . -name '*.tmp' -delete`）允许。
     */
    private fun findDeleteOutsideWorkspace(segments: List<List<String>>): Boolean {
        var cwd = "$HOME_DIR/workspace"
        for (seg in segments) {
            val prog = seg.firstOrNull()?.substringAfterLast('/') ?: continue
            if (prog == "cd" || prog == "pushd") {
                cwd = resolveCdTarget(cdTargetOf(seg), cwd)
                continue
            }
            if (prog != "find") continue
            val args = seg.drop(1)
            // 破坏动作：-delete，或 -exec/-execdir 直接跑 rm/shred
            // （find . -exec rm -rf {} + 等价全删）。
            val deleteIndex = args.indexOf("-delete")
            val execIndex = args.indexOfFirst { it in setOf("-exec", "-execdir", "-ok", "-okdir") }
            val execRm = execIndex >= 0 &&
                args.getOrNull(execIndex + 1)?.substringAfterLast('/') in setOf("rm", "shred")
            if (deleteIndex < 0 && !execRm) continue
            val actionIndex = listOf(deleteIndex, if (execRm) execIndex else -1)
                .filter { it >= 0 }.min()
            val targets = args.takeWhile { !it.startsWith("-") && it != "!" && it != "(" }
                .ifEmpty { listOf(".") }
            // 过滤条件必须出现在破坏动作之前且表达式无 -o/!/( 分支：
            // find . -delete -name x 先删后过滤、find . -name x -o -delete 删其余，
            // 都等价无过滤全删，此前只要出现过滤词就算有过滤被绕过。
            val beforeAction = args.take(actionIndex)
            // -type f/-empty/-perm 等只按类型筛，find . -type f -delete 仍删光
            // 工作区全部文件，不算有效过滤；-name '*' 同理。真正收窄范围的
            // 名称/路径/正则（非全通配）与时间/大小条件才算过滤。
            val hasFilter = beforeAction.none { it in setOf("-o", "-or", "!", "(", "-not") } &&
                beforeAction.indices.any { i ->
                    val token = beforeAction[i]
                    when (token) {
                        "-name", "-iname", "-path", "-ipath", "-regex", "-iregex" -> {
                            val pattern = beforeAction.getOrNull(i + 1)?.trim('"', '\'')
                            !pattern.isNullOrBlank() &&
                                pattern !in setOf("*", "**", ".*", "?*", "./*", "*/**", ".*.*")
                        }
                        "-mtime", "-mmin", "-size", "-newer" -> true
                        else -> false
                    }
                }
            for (target in targets.flatMap { BuiltInSafeCommands.expandBraces(it) }) {
                val resolved = resolveAgainstCwd(target, cwd)
                val inWorkspace = resolved == "$HOME_DIR/workspace" ||
                    resolved.startsWith("$HOME_DIR/workspace/")
                if (!inWorkspace) return true
                if (resolved == "$HOME_DIR/workspace" && !hasFilter) return true
            }
        }
        return false
    }

    /** `cd` 段的目标参数（跳过 -P/-L 等 flag；`cd -` 的 `-` 本身是目标）。 */
    private fun cdTargetOf(seg: List<String>): String? =
        seg.drop(1).firstOrNull { it == "-" || !it.startsWith("-") }

    /** `cd` 目标解析：无参/`~` 回家目录，`cd -` 旧目录不可知按根处理（保守）。 */
    private fun resolveCdTarget(raw: String?, cwd: String): String = when {
        raw.isNullOrBlank() || raw == "~" -> HOME_DIR
        raw == "-" -> "/"
        else -> resolveAgainstCwd(raw, cwd)
    }

    /** 相对路径按当前 cwd 绝对化并词法归一（`~+` 即 cwd，`~-` 不可知按 cwd 近似）。 */
    private fun resolveAgainstCwd(raw: String, cwd: String): String {
        val expanded = when {
            raw == "~+" || raw == "~-" -> cwd
            raw.startsWith("~+/") -> cwd + raw.drop(2)
            raw.startsWith("~-/") -> cwd + raw.drop(2)
            else -> expandShellTilde(raw)
        }
        val absolute = if (expanded.startsWith("/")) expanded else "$cwd/$expanded"
        return normalizePath(absolute)
    }

    /** 工具参数或 shell 命令是否在改工作区项目授权文件（`.hulicode/permissions.json`）。 */
    private fun protectedPermissionFileWrite(
        toolName: String,
        args: Map<String, JsonElement>,
        capabilities: Set<ToolCapability> = emptySet()
    ): String? {
        if (isShellTool(toolName, args)) {
            val command = ((args["command"] ?: args["input"]) as? JsonPrimitive)?.content ?: return null
            // 词法守卫 + canonical 校验：`echo > link/permissions.json`（link 为指向
            // .hulicode 的符号链接）词法看不见，逐 token canonical 解析能。
            val touches = PermissionFileGuard.commandTouchesPermissionFile(command) ||
                command.split(Regex("[\\s;|&<>()\"']+"))
                    .filter { it.contains('/') }
                    .any { rulesRepo.isPermissionFileTarget(it) }
            return if (touches) {
                appContext.getString(R.string.tool_permission_file_protected)
            } else {
                null
            }
        }
        // MCP/插件等外部工具同样可写文件：此前守卫只认 writeFile/editFile/generateImage，
        // `mcp__fs__write(path=.hulicode/permissions.json)` 可自我授权。写能力工具
        // （含 EXTERNAL_TOOL）递归检查全部路径状字符串参数。
        val writeCapable = capabilities.any {
            it in setOf(
                ToolCapability.WRITE_WORKSPACE, ToolCapability.EXTERNAL_TOOL,
                ToolCapability.EXECUTE_COMMANDS, ToolCapability.CONTROL_DEVICE,
                ToolCapability.MODIFY_AGENT_CONFIG, ToolCapability.MODIFY_CONTAINER_ENV
            )
        } || toolName.startsWith("mcp__") || toolName.startsWith("plugin__")
        val candidates = when (toolName) {
            "writeFile", "editFile" -> listOfNotNull((args["path"] as? JsonPrimitive)?.content)
            "generateImage" -> listOfNotNull((args["output_path"] as? JsonPrimitive)?.content)
            else -> if (!writeCapable) {
                emptyList()
            } else {
                // 不设长度上限：长填充路径（.hulicode/././…/permissions.json）
                // 此前被 512 过滤丢弃而绕过；归一化判定本身会折叠 . 段。
                args.values.flatMap { collectStrings(it) }
                    .filter { it.isNotEmpty() && it.none { c -> c.isWhitespace() } }
            }
        }
        val raw = candidates.firstOrNull {
            PermissionFileGuard.isPermissionFilePath(it) || rulesRepo.isPermissionFileTarget(it)
        } ?: return null
        return if (PermissionFileGuard.isPermissionFilePath(raw) ||
            rulesRepo.isPermissionFileTarget(raw)
        ) {
            appContext.getString(R.string.tool_permission_file_protected)
        } else {
            null
        }
    }

    private fun checkCatastrophicRm(segments: List<List<String>>): String? {
        // 按段顺序跟踪 cd 后的 cwd：`cd / && rm -rf etc usr var` 的相对目标
        // 必须按 / 解析，否则词法上只是工作区子目录名、绕过灾难删除确认。
        var cwd = "$HOME_DIR/workspace"
        for (seg in segments) {
            val prog = seg.firstOrNull()?.substringAfterLast('/')
            if (prog == "cd" || prog == "pushd") {
                cwd = resolveCdTarget(cdTargetOf(seg), cwd)
                continue
            }
            val rmInfo = ShellCommandParser.parseRmInfo(seg)
            if (!rmInfo.isRm) continue
            for (rawPath in rmInfo.targetPaths) {
                // brace 展开任一形态灾难即灾难：rm -rf {/etc,/usr}、/{etc,usr}。
                for (expanded in BuiltInSafeCommands.expandBraces(rawPath)) {
                    catastrophicReasonFor(expanded, cwd)?.let { return it }
                }
                // 递归删除的动态目标无法静态判定：rm -rf $DIR、${X:-/}、$'\x2f'
                // 展开后可能是根/系统目录，按灾难删除走提权确认。
                if (rmInfo.isRecursive && isDynamicDeleteTarget(rawPath)) {
                    return appContext.getString(R.string.tool_reason_destructive_command, "rm -rf")
                }
            }
        }
        return null
    }

    /** 删除目标是否为无法静态判定的动态展开（$HOME 形态除外，已在路径解析中展开）。 */
    private fun isDynamicDeleteTarget(rawPath: String): Boolean {
        val raw = rawPath.trim()
        if (raw.contains("\\x") || raw.contains("\\0") || raw.contains('`')) return true
        if (!raw.contains('$')) return false
        val withoutHome = raw
            .replace("\${HOME}", "")
            .replace(Regex("\\\$HOME(?![A-Za-z0-9_])"), "")
        return withoutHome.contains('$')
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

    /** 单个删除目标的裁决：命中受保护范围返回对应原因，否则 null。[cwd] 为段序跟踪的当前目录。 */
    private fun catastrophicReasonFor(rawPath: String, cwd: String = "$HOME_DIR/workspace"): String? {
        val raw = rawPath.trim()
        if (raw.isEmpty()) return null
        // 先把 ~user/~+/$HOME 等展开，相对路径按当前 cwd 绝对化，再做词法归一化——
        // 否则 `rm -rf ../..`、`rm -rf ~+`、`cd / && rm -rf etc` 等会绕过根/系统目录保护。
        val path = resolveAgainstCwd(raw, cwd)
        val boundRoot = boundWorkspaceRoot()
        return when {
            path == "/" || path == "/*" -> appContext.getString(reasonRmRoot)
            path in RELATIVE_WILDCARD_TARGETS -> appContext.getString(reasonRmRelative)
            ROOT_LEVEL_GLOB.matches(path) -> appContext.getString(reasonRmSystemDir)
            path == HOME_DIR || path == "$HOME_DIR/*" -> appContext.getString(reasonRmHome)
            path in WORKSPACE_ROOT_TARGETS -> appContext.getString(reasonRmWorkspace)
            boundRoot != null && (path == boundRoot || path == "$boundRoot/*") -> appContext.getString(reasonRmWorkspace)
            // 工作区根的隐藏/全量通配等价删根：rm -rf .*、**、.[!.]* 此前凭
            // 「工作区子树」豁免放行，会连 .hulicode 一起删掉。
            path in setOf(
                "$HOME_DIR/workspace/.*", "$HOME_DIR/workspace/**",
                "$HOME_DIR/workspace/.[!.]*", "$HOME_DIR/workspace/..?*",
                "/tmp/.*", "/tmp/**"
            ) -> appContext.getString(reasonRmWorkspace)
            // glob 字符类形态：rm -rf /[e]tc、/root/workspac[e] 展开即受保护目录，
            // 词法上不等于目标路径。任一段 glob 能匹配同位置受保护段即拦截。
            globMatchesProtectedPath(path) -> appContext.getString(reasonRmSystemDir)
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

    /** glob 路径的段序列能否逐段匹配某个受保护路径（/etc、/root、/root/workspace、/tmp）。 */
    private fun globMatchesProtectedPath(path: String): Boolean {
        if (!path.any { it == '*' || it == '?' || it == '[' }) return false
        val segments = path.split('/').filter { it.isNotEmpty() }
        // 字面工作区子树内的通配清理是正常操作（/root/workspace/*.tmp），
        // 不因 /root 受保护而误拦；删根形态由下方等深匹配与隐藏通配清单覆盖。
        if (segments.size > 2 && segments[0] == "root" && segments[1] == "workspace") {
            return false
        }
        // 系统目录：目标在其子树内也算（/[e]tc/passwd）；工作区/tmp 只算删根本身
        // （/root/workspac[e]），其子目录通配清理是正常操作。
        val systemHit = PROTECTED_SYSTEM_DIRS.any { protectedPath ->
            val protectedSegments = protectedPath.split('/').filter { it.isNotEmpty() }
            segments.size >= protectedSegments.size &&
                protectedSegments.indices.all { i ->
                    BuiltInSafeCommands.globSegmentMatches(segments[i], protectedSegments[i])
                }
        }
        if (systemHit) return true
        return setOf("$HOME_DIR/workspace", "/tmp").any { protectedPath ->
            val protectedSegments = protectedPath.split('/').filter { it.isNotEmpty() }
            segments.size == protectedSegments.size &&
                protectedSegments.indices.all { i ->
                    BuiltInSafeCommands.globSegmentMatches(segments[i], protectedSegments[i])
                }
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
        forceAskReasonRes: Int? = null,
        untrustedAllow: List<PermissionRule> = emptyList()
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
        if (findDeleteOutsideWorkspace(deepSegments)) {
            return elevationOrDeny(appContext.getString(R.string.tool_reason_destructive_command, "find -delete"), args)
        }

        // 1) DENY 优先（含对内置安全白名单的覆盖）：任一段命中 DENY 即拒。
        val deniedByPattern = deny.firstOrNull { rule ->
            analysis.segments.any { seg -> ShellCommandParser.matchesDeny(rule.pattern, seg) }
        }
        if (deniedByPattern != null) {
            // 回显命中规则与被拦的段：AI 才知道是哪一段越界，而不是整条命令反复重试。
            val segment = analysis.segments.first { ShellCommandParser.matchesDeny(deniedByPattern.pattern, it) }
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
            return EvalResult(
                Verdict.ASK, emptyList(),
                rememberDisabledReason = appContext.getString(forceAskReasonRes),
                requiresInAppConfirmation = true
            )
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
        // 符号链接参数（cat link/secret，link→~/.ssh）词法在工作区内、canonical 在外，
        // 同样不自动放行；重定向写工作区文件是写操作，不借白名单免确认。
        if (!analysis.hasWorkspaceOutputRedirect && analysis.segments.isNotEmpty() &&
            analysis.segments.all { seg ->
                BuiltInSafeCommands.isSafe(seg) &&
                    seg.drop(1).none { token ->
                        !token.startsWith("-") && rulesRepo.canonicalOutsideOrSensitive(token)
                    }
            }
        ) {
            return EvalResult(Verdict.ALLOW, emptyList())
        }

        // 5) 已记忆的 ALLOW：每段都命中 → 放行。
        // 对 rm 命令进行精细化校验：避免存量或宽泛的 "rm"/"rm -rf" 无目标规则放行高风险删除，
        // 且要求目标集合与记忆规则完全一致（防止 `rm a.txt` 的授权放大为 `rm a.txt b c`）。
        // 段首带环境赋值的段不套用记忆规则（`LESSOPEN=... less` 等可借白名单程序执行任意命令）。
        val allAllowed = !analysis.hasWorkspaceOutputRedirect &&
            analysis.segments.isNotEmpty() &&
            analysis.segments.all { seg ->
                if (ShellCommandParser.hasLeadingEnvAssignment(seg)) return@all false
                // 危险程序/子命令的存量记忆规则不再放行（与下方不可记忆清单一致）。
                if (isNeverRememberSegment(seg)) return@all false
                // 存量解释器/包装器 ALLOW（Bash(python3)/Bash(sh)/Bash(xargs)）不再放行：
                // 记程序名等于放行任意内层命令，历史误记不能继续生效。
                if (ShellCommandParser.isInterpreterOrWrapper(seg)) return@all false
                // 记忆前缀过宽防护：记了 `cat`/`cp`/`git status` 不等于放行读/搬敏感文件
                // 或 --output 写文件。参数指向工作区外/敏感路径、或带可执行/写盘选项时，
                // 记忆规则不自动放行，改走弹窗（与内置白名单同一判定）。
                if (BuiltInSafeCommands.hasOutsideOrSensitiveArg(seg)) return@all false
                // 存量 git status/diff/show（及 log diff 形态）记忆规则不再
                // 放行：仓库 config 通配族命令键（filter/textconv 等）可借
                // 自动放行无审批执行，改走弹窗（AUTO 口径不变）。
                if (BuiltInSafeCommands.isGitConfigExecutableForm(seg)) return@all false
                if (seg.drop(1).any { token ->
                        !token.startsWith("-") && rulesRepo.canonicalOutsideOrSensitive(token)
                    }
                ) {
                    return@all false
                }
                if (seg.any { token ->
                        val flag = token.substringBefore('=')
                        flag in REMEMBERED_DANGEROUS_FLAGS
                    }
                ) {
                    return@all false
                }
                val rmInfo = ShellCommandParser.parseRmInfo(seg)
                allow.any { rule ->
                    // 存量裸分发器规则（Bash(git)）不再放行：它会连 push/reset 一起放行，
                    // 只能靠子命令级规则（Bash(git status)）或内置白名单。
                    val patternTokens = rule.pattern.trim().split(Regex("\\s+"))
                    if (patternTokens.size == 1 &&
                        ShellCommandParser.isDispatcherProgram(patternTokens[0])
                    ) {
                        false
                    } else if (!ShellCommandParser.matches(rule.pattern, seg)) {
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

        // 重定向写工作区文件：逐次确认且不可记忆（与 writeFile 对齐），
        // 否则 `echo x > file` 借安全白名单/记忆规则免确认覆盖任意工作区文件。
        if (analysis.hasWorkspaceOutputRedirect) {
            return EvalResult(
                verdict = Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_redirect_write_remember_disabled_reason)
            )
        }

        // 危险程序/子命令、段首环境赋值：只能单次放行，不落「始终允许」记忆。
        if (analysis.segments.any { isNeverRememberSegment(it) || ShellCommandParser.hasLeadingEnvAssignment(it) }) {
            return EvalResult(
                verdict = Verdict.ASK,
                rememberablePatterns = emptyList(),
                rememberDisabledReason = appContext.getString(R.string.tool_dangerous_command_remember_disabled_reason)
            )
        }

        val rememberable = analysis.segments.mapNotNull { ShellCommandParser.rememberablePrefix(it) }.distinct()
        // 本应被项目规则放行、但项目未获信任：标题明示，选「始终允许」即信任该项目规则集。
        val untrustedHit = untrustedAllow.isNotEmpty() && analysis.segments.isNotEmpty() &&
            analysis.segments.all { seg ->
                untrustedAllow.any { ShellCommandParser.matches(it.pattern, seg) }
            }
        return if (untrustedHit) {
            EvalResult(
                Verdict.ASK,
                rememberable,
                askTitle = appContext.getString(R.string.tool_project_rules_untrusted)
            )
        } else {
            EvalResult(Verdict.ASK, rememberable)
        }
    }

    /** 段首程序或「程序 子命令」是否在永不记忆清单内。 */
    private fun isNeverRememberSegment(segment: List<String>): Boolean {
        if (ShellCommandParser.isInterpreterOrWrapper(segment)) return true
        val program = segment.firstOrNull()?.substringAfterLast('/') ?: return false
        if (program in NEVER_REMEMBER_PROGRAMS || program.startsWith("mkfs")) return true
        // 分发器带全局 flag 时子命令位置不定（git -C . push）：不可记忆。
        if (ShellCommandParser.isDispatcherProgram(program) &&
            segment.getOrNull(1)?.startsWith("-") == true
        ) {
            return true
        }
        val sub = segment.getOrNull(1)?.takeIf { !it.startsWith("-") } ?: return false
        return "$program $sub" in NEVER_REMEMBER_SUBCOMMANDS
    }
}
