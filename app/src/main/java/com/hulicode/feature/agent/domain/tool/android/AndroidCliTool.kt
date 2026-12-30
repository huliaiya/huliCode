package com.hulicode.feature.agent.domain.tool.android

import android.util.Base64
import com.hulicode.feature.agent.domain.model.AgentImage
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.SessionWorkspaceGuard
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.execution.domain.CommandEngine
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject

/**
 * Google Android CLI 内置工具：在当前执行环境（本地容器 / 远程 SSH）里调用官方
 * `android` 命令行，做 Compose Preview 渲染、官方技能管理、APK 分析与文档检索。
 *
 * 与 Bash 的区别：参数结构化且逐项校验/转义，AI 写 Android 界面时可自行选用
 * （先 preview_list 找 @Preview，再 preview_render 渲染成 PNG，渲染图直接附在
 * 工具结果里供对照检查），不用用户提示、也不用拼 shell 命令。
 *
 * 前置条件（status 可查）：执行环境里有 Android CLI 本体（没有时 action=install
 * 按官方方式安装到 ~/.local/bin）、JDK 17 与 Android SDK（preview 渲染走 Gradle
 * 构建目标模块，项目必须能编译）。skills_add 安装的官方技能会同步一份到
 * ~/.hulicode/skills/，使 hulicode 的技能清单能直接加载。
 */
class AndroidCliTool @Inject constructor(
    private val commandEngine: CommandEngine,
    private val fileAccess: FileAccessProvider
) : AgentTool() {

    override val name = "androidCli"
    override val description = "Google Android CLI 内置工具，在当前执行环境调用官方 android 命令。" +
        "写/改 Jetpack Compose 界面时自行使用：action=preview_list 列出模块里的 @Preview，" +
        "action=preview_render 把指定预览渲染成 PNG（不用 IDE/模拟器，渲染图直接附在结果里，" +
        "对照设计检查遮挡/间距/选中态后再宣称完成；没有 @Preview 先补一个静态预览）。" +
        "action=status 查 CLI/JDK/SDK 是否就绪；未安装时 action=install 按官方方式安装。" +
        "action=skills_list/skills_find/skills_add/skills_update 管理 Google 官方 Android 技能" +
        "（40+，如 jetpack-compose-performance、anr-audit-and-fix；add 后自动同步到 hulicode 技能目录）。" +
        "action=analyze 分析 APK/AAB（体积/权限/优化）；action=docs_search 检索官方 Android 文档。" +
        "不要用 Bash 手拼 android 命令，优先本工具。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> =
        when (normalizeAction(args)) {
            // status/skills 查询/docs 都会实际执行 android 二进制（status
            // 还跑 java -version），不是纯只读：按执行命令报能力，PLAN
            // 模式与审批分级才不会把二进制执行当只读放行。
            "status" -> setOf(ToolCapability.EXECUTE_COMMANDS)
            "skills_list", "skills_find", "docs_search" -> setOf(
                ToolCapability.EXECUTE_COMMANDS,
                ToolCapability.NETWORK_READ
            )
            "preview_list", "analyze" -> setOf(ToolCapability.EXECUTE_COMMANDS)
            "preview_render" -> setOf(ToolCapability.EXECUTE_COMMANDS, ToolCapability.WRITE_WORKSPACE)
            "skills_add", "skills_update" -> setOf(
                ToolCapability.EXECUTE_COMMANDS,
                ToolCapability.NETWORK_WRITE,
                ToolCapability.MODIFY_AGENT_CONFIG
            )
            "install" -> setOf(
                ToolCapability.EXECUTE_COMMANDS,
                ToolCapability.NETWORK_WRITE,
                ToolCapability.MODIFY_CONTAINER_ENV
            )
            else -> capabilities
        }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            "action", ParameterType.STRING,
            "status=查就绪状态；install=安装 Android CLI；preview_list=列 @Preview；" +
                "preview_render=渲染预览 PNG；skills_list/skills_find/skills_add/skills_update=官方技能管理；" +
                "analyze=分析 APK/AAB；docs_search=检索官方文档",
            enum = AndroidCliCommands.ACTIONS
        ),
        "module" to ToolParameter(
            "module", ParameterType.STRING,
            "Gradle 模块引用（preview_list/preview_render），如 :app 或 :app@freeDebug，默认 :app",
            required = false
        ),
        "fqn" to ToolParameter(
            "fqn", ParameterType.ARRAY,
            "要渲染的 @Preview 全限定名列表（preview_render 必填），如 com.example.HomeKt.HomePreview，可多个",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "output" to ToolParameter(
            "output", ParameterType.STRING,
            "预览产物输出目录（工作区相对路径），默认 build/android-cli-previews；" +
                "实际写入其下每次渲染唯一的 run-* 子目录，避免附回旧图",
            required = false
        ),
        "component_tree" to ToolParameter(
            "component_tree", ParameterType.BOOLEAN,
            "preview_render 是否同时导出组件树 JSON（边界/语义/源码位置），默认 true",
            required = false
        ),
        "skills" to ToolParameter(
            "skills", ParameterType.ARRAY,
            "官方技能 ID 列表（skills_add 必填；skills_update 省略则更新全部），如 jetpack-compose-performance",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "query" to ToolParameter(
            "query", ParameterType.STRING,
            "检索关键词（skills_find / docs_search 必填）",
            required = false
        ),
        "path" to ToolParameter(
            "path", ParameterType.STRING,
            "要分析的 APK/AAB/JAR/AAR 路径（analyze 必填，工作区相对或执行环境绝对路径）",
            required = false
        ),
        "timeout" to ToolParameter(
            "timeout", ParameterType.INTEGER,
            "命令最长执行时间（秒）。preview 渲染默认 600，其余默认 180，上限 1800",
            required = false
        )
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = normalizeAction(args).ifBlank { "status" }
        val target = listOf("module", "query", "path")
            .firstNotNullOfOrNull { (args[it] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank) }
            ?: stringList(args["fqn"]).firstOrNull()
            ?: stringList(args["skills"]).joinToString(", ").takeIf(String::isNotBlank)
            ?: ""
        val cleanTarget = target.filterNot { it.isISOControl() }.take(160)
        // 审批明示实际风险面：preview 会经 Gradle 执行工作区构建脚本，
        // status/查询会执行已安装的 android 二进制，install 下载并执行脚本。
        val analyzePath = (args["path"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val riskNote = when (action) {
            "preview_list", "preview_render" ->
                " [runs Gradle build scripts from the workspace]"
            "install" -> " [downloads and runs the official install script]"
            "skills_add", "skills_update" ->
                " [downloads skills and overwrites ~/.hulicode/skills entries]"
            // query 会随请求发往网络（官方文档/技能检索服务）：审批必须
            // 明示，AUTO 下也逐次确认（与 fetch_model_config 同口径），
            // 不能把检索词当纯本地只读静默放行。
            "skills_find", "docs_search" ->
                " [sends the query above over the network to the official " +
                    "Android documentation/skills service; executes the installed " +
                    "android binary from a trusted install path only]"
            "analyze" -> if (AndroidCliCommands.isWorkspaceRelativePath(analyzePath)) {
                " [executes the installed android binary from a trusted install path only]"
            } else {
                " [reads the file at the path above, which is outside the " +
                    "workspace or escapes it; executes the installed android " +
                    "binary from a trusted install path only]"
            }
            "status", "skills_list" ->
                " [executes the installed android binary from a trusted install path only]"
            else -> ""
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = com.hulicode.R.string.tool_confirm_android_cli_title,
            summaryRes = com.hulicode.R.string.tool_confirm_android_cli_summary,
            summaryArgs = listOf(action, cleanTarget),
            detailsRes = com.hulicode.R.string.tool_confirm_android_cli_details,
            detailsArgs = listOf(action, cleanTarget + riskNote),
            argsPreview = argsPreview,
            // 执行工作区构建脚本/下载脚本/改技能目录必须 App 内确认，
            // 通知/桥接不得盲批。query 发网络与 analyze 读工作区外文件
            // 同样要看清检索词/路径再批，不走通知盲批。
            requiresInAppConfirmation = action in setOf(
                "preview_list", "preview_render", "install", "skills_add",
                "skills_update", "skills_find", "docs_search"
            ) || (action == "analyze" &&
                !AndroidCliCommands.isWorkspaceRelativePath(analyzePath))
        )
    }

    /** 无会话上下文不执行：含写文件的动作只在会话工作区内跑（P1-7）。 */
    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        ToolResult.Error(SessionWorkspaceGuard.unboundError(name), "WORKSPACE_UNBOUND")

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.hulicode.feature.agent.domain.model.AgentContext
    ): ToolResult {
        // 此前恒用前台 currentPath，未绑会话的 preview_render 等写文件
        // 动作会落进前台另一仓库（P1-7）。只认本会话 projectRoot。
        val workdir = SessionWorkspaceGuard.resolve(context.projectRoot)
            ?: return ToolResult.Error(
                SessionWorkspaceGuard.unboundError(name), "WORKSPACE_UNBOUND"
            )
        val action = normalizeAction(args)
        // 每次渲染用唯一子目录：固定输出目录会把上次渲染的旧图、甚至切换
        // 工作区后同名目录里的图附回来，模型对照的是错图。唯一目录在新
        // 工作区不存在，收集不到图（走未找到提示）而不是附错工作区的图。
        val renderStartedAtMs = System.currentTimeMillis()
        val previewOutputDir = if (action == "preview_render") {
            runCatching {
                AndroidCliCommands.normalizeOutput(
                    (args["output"] as? JsonPrimitive)?.contentOrNull
                ) + "/run-" + renderStartedAtMs + "-" +
                    java.util.UUID.randomUUID().toString().take(8)
            }.getOrNull()
        } else {
            null
        }
        val command = try {
            AndroidCliCommands.build(
                action = action,
                module = (args["module"] as? JsonPrimitive)?.contentOrNull,
                fqns = stringList(args["fqn"]),
                output = previewOutputDir
                    ?: (args["output"] as? JsonPrimitive)?.contentOrNull,
                componentTree = (args["component_tree"] as? JsonPrimitive)?.booleanOrNull ?: true,
                skills = stringList(args["skills"]),
                query = (args["query"] as? JsonPrimitive)?.contentOrNull,
                path = (args["path"] as? JsonPrimitive)?.contentOrNull
            )
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "参数不合法", "INVALID_ARGS")
        }
        val timeoutMs = resolveTimeoutMs(action, args)
        return try {
            val result = commandEngine.runCommandSyncWithExit(command, workdir, timeoutMs)
            val output = result.output.trim()
            if (result.exitCode != null && result.exitCode != 0) {
                return ToolResult.Error(
                    buildString {
                        appendLine("Android CLI 执行失败（退出码 ${result.exitCode}，action=$action）。")
                        if (output.isNotBlank()) appendLine(output)
                        append(AndroidCliCommands.failureHint(action, output))
                    }.trim(),
                    "ANDROID_CLI_FAILED"
                )
            }
            val images = if (action == "preview_render" && previewOutputDir != null) {
                collectPreviewImages(previewOutputDir, renderStartedAtMs)
            } else {
                emptyList()
            }
            val text = buildString {
                if (output.isNotBlank()) appendLine(output)
                if (action == "preview_render") {
                    if (images.isNotEmpty()) {
                        appendLine("已附 ${images.size} 张渲染图，请直接对照检查版式（遮挡/间距/选中态/文字截断），有问题改完重新渲染，不要只凭编译通过宣称界面完成。")
                    } else {
                        appendLine("渲染命令已完成但未在输出目录找到可附加的 PNG，请按上面输出的路径用 viewImage 查看。")
                    }
                }
                if (action == "skills_add" || action == "skills_update") {
                    appendLine("新装/更新的技能在新会话的技能清单里生效；本会话可直接用 loadSkill 按名加载已同步到 ~/.hulicode/skills/ 的技能。")
                }
            }.trim().ifBlank { "Android CLI 执行完成（action=$action），无输出。" }
            ToolResult.Success(JsonPrimitive(text), images)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.Error("Android CLI 执行失败：${e.message ?: e.javaClass.simpleName}", "ANDROID_CLI_FAILED")
        }
    }

    /**
     * 渲染产物 PNG 附回模型（最多 5 张、单张 ≤4MiB，与 viewImage 口径一致）。
     * [dir] 是本次渲染的唯一子目录；再按修改时间过滤一层（留 2 分钟容差
     * 吸收远程 SSH 时钟偏差），唯一目录被外部预置旧图时也不会附回来。
     */
    private fun collectPreviewImages(dir: String, renderStartedAtMs: Long): List<AgentImage> {
        return runCatching {
            fileAccess.listFiles(dir)
                .filter {
                    !it.isDirectory && it.name.endsWith(".png", ignoreCase = true) &&
                        it.size in 1..MAX_IMAGE_BYTES.toLong() &&
                        it.lastModified >= renderStartedAtMs - PREVIEW_TIME_SLACK_MS
                }
                .sortedBy { it.name }
                .take(MAX_ATTACHED_IMAGES)
                .mapNotNull { entry ->
                    runCatching {
                        val path = "$dir/${entry.name}"
                        val bytes = fileAccess.readBytes(path, MAX_IMAGE_BYTES.toLong())
                        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return@runCatching null
                        AgentImage(
                            mimeType = "image/png",
                            base64Data = Base64.encodeToString(bytes, Base64.NO_WRAP),
                            path = fileAccess.toDisplayPath(path)
                        )
                    }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }

    private fun resolveTimeoutMs(action: String, args: Map<String, JsonElement>): Long {
        val fallback = if (action.startsWith("preview_")) 600L else 180L
        val seconds = (args["timeout"] as? JsonPrimitive)?.longOrNull ?: fallback
        return seconds.coerceIn(10L, 1_800L) * 1000L
    }

    private companion object {
        const val MAX_ATTACHED_IMAGES = 5
        const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        const val PREVIEW_TIME_SLACK_MS = 120_000L

        fun normalizeAction(args: Map<String, JsonElement>): String =
            (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()

        fun stringList(element: JsonElement?): List<String> = when (element) {
            is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                .filter { it.isNotBlank() }
            is JsonPrimitive -> element.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
            else -> emptyList()
        }
    }
}

/**
 * androidCli 的命令构造（纯函数，可单测）：所有外部参数先校验形态再 shell 转义，
 * 工具不接受任意 shell 片段，避免把 Bash 的注入面复制一份。
 */
object AndroidCliCommands {

    val ACTIONS = listOf(
        "status", "install", "preview_list", "preview_render",
        "skills_list", "skills_find", "skills_add", "skills_update",
        "analyze", "docs_search"
    )

    const val DEFAULT_MODULE = ":app"
    const val DEFAULT_OUTPUT = "build/android-cli-previews"

    private val MODULE_REGEX = Regex("^:?[A-Za-z0-9_.\\-]+(:[A-Za-z0-9_.\\-]+)*(@[A-Za-z0-9_]+)?$")
    private val FQN_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+$")
    private val SKILL_ID_REGEX = Regex("^[a-z0-9][a-z0-9-]*$")

    fun build(
        action: String,
        module: String? = null,
        fqns: List<String> = emptyList(),
        output: String? = null,
        componentTree: Boolean = true,
        skills: List<String> = emptyList(),
        query: String? = null,
        path: String? = null
    ): String = when (action) {
        "status" -> statusScript()
        "install" -> installScript()
        "preview_list" -> cli("preview", "list", validModule(module))
        "preview_render" -> {
            require(fqns.isNotEmpty()) { "preview_render 缺少必需参数：fqn（先用 preview_list 查 @Preview 全限定名）" }
            require(fqns.size <= 20) { "preview_render 一次最多渲染 20 个预览，当前 ${fqns.size} 个" }
            fqns.forEach { require(FQN_REGEX.matches(it)) { "fqn 形态不合法：$it" } }
            val args = mutableListOf("preview", "render", validModule(module))
            fqns.forEach { args += "--fqn=$it" }
            if (componentTree) args += "--component-tree"
            args += "--output=${normalizeOutput(output)}"
            cli(*args.toTypedArray())
        }
        "skills_list" -> cli("skills", "list")
        "skills_find" -> cli("skills", "find", "--", validQuery(query, "skills_find"))
        "skills_add" -> {
            require(skills.isNotEmpty()) { "skills_add 缺少必需参数：skills（官方技能 ID 列表）" }
            skills.forEach { require(SKILL_ID_REGEX.matches(it)) { "技能 ID 形态不合法：$it" } }
            skillsAddScript(skills)
        }
        "skills_update" -> {
            skills.forEach { require(SKILL_ID_REGEX.matches(it)) { "技能 ID 形态不合法：$it" } }
            skillsUpdateScript(skills)
        }
        "analyze" -> {
            val target = path?.trim().orEmpty()
            require(target.isNotBlank()) { "analyze 缺少必需参数：path（APK/AAB/JAR/AAR 路径）" }
            require(target.none { it.isISOControl() }) { "path 含控制字符" }
            cli("analyze", "--", target)
        }
        "docs_search" -> cli("docs", "search", "--", validQuery(query, "docs_search"))
        else -> throw IllegalArgumentException("未知的 action：$action（可用 ${ACTIONS.joinToString(" / ")}）")
    }

    /**
     * analyze 路径是否工作区内相对路径：AUTO 自动放行只限此类；
     * 绝对路径、~/ 与含 .. 段的路径可读工作区外任意文件，须逐次
     * 确认并在审批里明示（权限引擎与审批文案共用此判定）。
     */
    fun isWorkspaceRelativePath(path: String): Boolean {
        val value = path.trim()
        if (value.isBlank() || value.startsWith("/") || value.startsWith("~")) return false
        if (value.any { it.isISOControl() }) return false
        return value.split('/').none { it == ".." }
    }

    /** 输出目录只接受工作区相对路径：渲染图要能经文件工具附回，且不往工作区外写。 */
    fun normalizeOutput(output: String?): String {
        val raw = output?.trim().orEmpty().ifBlank { DEFAULT_OUTPUT }
        require(raw.none { it.isISOControl() }) { "output 含控制字符" }
        require(!raw.startsWith("/") && !raw.startsWith("~")) { "output 只接受工作区相对路径：$raw" }
        val parts = raw.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.isNotEmpty() && parts.none { it == ".." }) { "output 不能跳出工作区：$raw" }
        return parts.joinToString("/")
    }

    fun failureHint(action: String, output: String): String = when {
        output.contains("ANDROID_CLI_NOT_FOUND") ->
            "处理：先用 androidCli action=install 安装官方 Android CLI，再重试；不要让用户手动拼安装命令。"
        action.startsWith("preview_") ->
            "处理：preview 渲染会先用 Gradle 构建目标模块，项目必须能编译且环境需 JDK 17 + Android SDK；" +
                "先 action=status 核对就绪情况，编译错误按上面日志修代码后重试。"
        action == "install" ->
            "处理：安装走官方 dl.google.com 脚本，需执行环境能联网且有 curl 或 wget；失败时把上面输出原样告诉用户。"
        else -> "处理：按上面输出判断，不要原样重试；环境问题先 action=status 核对。"
    }

    private fun validModule(module: String?): String {
        val value = module?.trim().orEmpty().ifBlank { DEFAULT_MODULE }
        require(MODULE_REGEX.matches(value)) { "module 形态不合法：$value（形如 :app 或 :app@freeDebug）" }
        return value
    }

    private fun validQuery(query: String?, action: String): String {
        val value = query?.trim().orEmpty()
        require(value.isNotBlank()) { "$action 缺少必需参数：query" }
        require(value.length <= 200 && value.none { it.isISOControl() }) { "query 不合法" }
        return value
    }

    /** 单引号转义：参数里的任何 shell 元字符都失去作用。 */
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun cli(vararg args: String): String =
        LOCATE_PRELUDE + "\"\$ANDROID_BIN\" " + args.joinToString(" ") { shellQuote(it) }

    /**
     * skills_add/update 后把技能同步到 hulicode 技能目录：官方 CLI 按已检测到的 agent
     * 安装（.skills / .agent/skills / 各 agent 全局目录），hulicode 只认
     * ~/.hulicode/skills 与项目 .hulicode/skills，不同步 AI 装了也加载不到。
     */
    private fun skillsAddScript(skills: List<String>): String = skillsSyncScript("add", skills)

    private fun skillsUpdateScript(skills: List<String>): String =
        if (skills.isEmpty()) {
            LOCATE_PRELUDE + listOf(
                "\"\$ANDROID_BIN\" skills update --all --project=\"\$PWD\" || exit \$?",
                // --all 只更新 hulicode 全局目录里已有的技能：此前把家目录
                // 其它 agent 的全部技能同步进来，等于把它们提升为全局技能
                // 并覆盖同名。同步用临时目录+rename 原子替换，cp 失败旧
                // 技能完好（此前先删后拷，失败即丢）。
                "for dest in \"\$HOME/.hulicode/skills\"/*; do",
                "  [ -f \"\$dest/SKILL.md\" ] || continue",
                "  skill=\"\$(basename \"\$dest\")\"",
                "  case \"\$skill\" in *[!a-z0-9-]*|'') continue ;; esac",
                "  for base in \"\$HOME/.claude/skills\" \"\$HOME/.codex/skills\" \"\$HOME/.config/android/skills\"; do",
                "    cand=\"\$base/\$skill\"",
                "    [ -f \"\$cand/SKILL.md\" ] || continue",
                "    tmp=\"\$HOME/.hulicode/skills/.tmp-\$skill-\$\$\"",
                "    rm -rf \"\$tmp\" && cp -R \"\$cand\" \"\$tmp\" && rm -rf \"\$dest\" && mv \"\$tmp\" \"\$dest\" && echo \"已更新技能 \$skill（来源 \$cand）\"",
                "    break",
                "  done",
                "done"
            ).joinToString("\n")
        } else {
            skillsSyncScript("update", skills)
        }

    private fun skillsSyncScript(verb: String, skills: List<String>): String {
        val ids = skills.joinToString(" ") { shellQuote(it) }
        return LOCATE_PRELUDE + listOf(
            "for skill in $ids; do",
            "  \"\$ANDROID_BIN\" skills $verb \"\$skill\" --project=\"\$PWD\" || exit \$?",
            "  synced=\"\"",
            "  for cand in \"\$HOME/.claude/skills/\$skill\" \"\$HOME/.codex/skills/\$skill\" \"\$HOME/.config/android/skills/\$skill\"; do",
            "    if [ -f \"\$cand/SKILL.md\" ]; then",
                // 原子替换：先拷到临时目录成功后才换掉旧技能，cp 失败旧技能不丢。
                "      mkdir -p \"\$HOME/.hulicode/skills\" && tmp=\"\$HOME/.hulicode/skills/.tmp-\$skill-\$\$\" && rm -rf \"\$tmp\" && cp -R \"\$cand\" \"\$tmp\" && rm -rf \"\$HOME/.hulicode/skills/\$skill\" && mv \"\$tmp\" \"\$HOME/.hulicode/skills/\$skill\" && synced=\"\$cand\" && break",
            "    fi",
            "  done",
            "  if [ -n \"\$synced\" ]; then echo \"已同步技能 \$skill 到 ~/.hulicode/skills/\$skill（来源 \$synced）\"; else echo \"技能 \$skill 已由 Android CLI 安装，但未在常见 agent 目录找到，未能同步到 hulicode 技能目录\"; fi",
            "done"
        ).joinToString("\n")
    }

    private fun statusScript(): String = listOf(
        LOCATE_SOFT,
        // uname/head 此前经 PATH 解析：status 是 AUTO 自动放行面，
        // PATH 被工作区/配置目录劫持时执行同名程序等于免确认任意
        // 代码执行。系统工具只认受信绝对路径；java 安装位置不固定，
        // 允许 JAVA_HOME/PATH 定位，但解析结果落在当前工作区内
        // 一律拒绝执行（仓库预埋 java 不得被 status 执行）。
        "UNAME_BIN=\"\"; HEAD_BIN=\"\"; for d in /usr/bin /bin; do [ -z \"\$UNAME_BIN\" ] && [ -x \"\$d/uname\" ] && UNAME_BIN=\"\$d/uname\"; [ -z \"\$HEAD_BIN\" ] && [ -x \"\$d/head\" ] && HEAD_BIN=\"\$d/head\"; done",
        "if [ -n \"\$UNAME_BIN\" ]; then echo \"arch: \$(\"\$UNAME_BIN\" -m 2>/dev/null || echo unknown)\"; else echo \"arch: unknown\"; fi",
        "if [ -n \"\$ANDROID_BIN\" ] && [ -x \"\$ANDROID_BIN\" ]; then echo \"android-cli: \$ANDROID_BIN\"; if [ -n \"\$HEAD_BIN\" ]; then \"\$ANDROID_BIN\" --version 2>&1 | \"\$HEAD_BIN\" -1; else \"\$ANDROID_BIN\" --version 2>&1; fi; else echo \"android-cli: 未安装（可用 androidCli action=install 安装官方版）\"; fi",
        "JAVA_BIN=\"\"; if [ -n \"\${JAVA_HOME:-}\" ] && [ -x \"\$JAVA_HOME/bin/java\" ]; then JAVA_BIN=\"\$JAVA_HOME/bin/java\"; else JAVA_BIN=\"\$(command -v java 2>/dev/null || true)\"; fi",
        "case \"\$JAVA_BIN\" in /*) ;; *) JAVA_BIN=\"\" ;; esac",
        "if [ -n \"\$JAVA_BIN\" ] && [ -n \"\$READLINK_BIN\" ]; then JAVA_RESOLVED=\"\$(\"\$READLINK_BIN\" -f \"\$JAVA_BIN\" 2>/dev/null || echo \"\$JAVA_BIN\")\"; case \"\$JAVA_RESOLVED\" in \"\$PWD\"/*) JAVA_BIN=\"\" ;; esac; fi",
        "case \"\$JAVA_BIN\" in \"\$PWD\"/*) JAVA_BIN=\"\" ;; esac",
        "if [ -n \"\$JAVA_BIN\" ] && [ -x \"\$JAVA_BIN\" ]; then if [ -n \"\$HEAD_BIN\" ]; then echo \"java: \$(\"\$JAVA_BIN\" -version 2>&1 | \"\$HEAD_BIN\" -1)\"; else echo \"java: \$JAVA_BIN\"; fi; else echo \"java: 未找到（preview 渲染需 JDK 17）\"; fi",
        "echo \"ANDROID_HOME: \${ANDROID_HOME:-未设置}\"",
        "if [ -n \"\${ANDROID_HOME:-}\" ] && [ -d \"\$ANDROID_HOME\" ]; then echo \"sdk: 存在\"; elif [ -d \"\$HOME/Android/Sdk\" ]; then echo \"sdk: \$HOME/Android/Sdk\"; else echo \"sdk: 未找到（preview 渲染需 Android SDK）\"; fi",
        "if [ -f ./gradlew ]; then echo \"gradlew: 存在\"; else echo \"gradlew: 当前目录无（preview 需在 Android 项目根目录执行）\"; fi"
    ).joinToString("\n")

    /**
     * 官方安装：此前 `curl | bash` 无 pipefail（且执行 shell 可能是
     * dash，根本不支持 pipefail），下载失败时 bash 读空 stdin 退出 0，
     * 旧版已存在时最后 --version 又成功，整体误报安装成功。改下载到
     * 临时文件逐项校验：下载退出码、非空、shebang、脚本退出码、
     * 安装后 --version 退出码与输出；任一失败明确非零退出，不拿
     * 旧版存在冒充本次安装成功（未检测到二进制更新时明说可能已是
     * 最新版）。来源只认 dl.google.com HTTPS，工具只认受信绝对
     * 路径（PATH 里的 curl/bash 可被预埋）；官方未提供脚本校验和，
     * 不臆造校验值。
     */
    private fun installScript(): String = listOf(
        "UNAME_BIN=\"\"; CURL_BIN=\"\"; WGET_BIN=\"\"; BASH_BIN=\"\"; MKTEMP_BIN=\"\"; RM_BIN=\"\"; for d in /usr/bin /bin /usr/local/bin; do [ -z \"\$UNAME_BIN\" ] && [ -x \"\$d/uname\" ] && UNAME_BIN=\"\$d/uname\"; [ -z \"\$CURL_BIN\" ] && [ -x \"\$d/curl\" ] && CURL_BIN=\"\$d/curl\"; [ -z \"\$WGET_BIN\" ] && [ -x \"\$d/wget\" ] && WGET_BIN=\"\$d/wget\"; [ -z \"\$BASH_BIN\" ] && [ -x \"\$d/bash\" ] && BASH_BIN=\"\$d/bash\"; [ -z \"\$MKTEMP_BIN\" ] && [ -x \"\$d/mktemp\" ] && MKTEMP_BIN=\"\$d/mktemp\"; [ -z \"\$RM_BIN\" ] && [ -x \"\$d/rm\" ] && RM_BIN=\"\$d/rm\"; done",
        "if [ -z \"\$UNAME_BIN\" ] || [ -z \"\$BASH_BIN\" ] || [ -z \"\$MKTEMP_BIN\" ] || [ -z \"\$RM_BIN\" ]; then echo \"缺少受信路径下的 uname/bash/mktemp/rm，无法安全安装 Android CLI\"; exit 3; fi",
        "arch=\"\$(\"\$UNAME_BIN\" -m)\"",
        "case \"\$arch\" in x86_64|amd64) pkg=linux_x86_64 ;; aarch64|arm64) pkg=linux_arm64 ;; *) echo \"不支持的架构：\$arch（官方仅提供 linux_x86_64 / linux_arm64）\"; exit 2 ;; esac",
        "url=\"https://dl.google.com/android/cli/latest/\$pkg/install.sh\"",
        "echo \"按官方方式安装 Android CLI（\$pkg）：\$url\"",
        "tmp=\"\$(\"\$MKTEMP_BIN\")\" || { echo \"无法创建临时文件，安装中止\"; exit 3; }",
        "marker=\"\$tmp.marker\"; : > \"\$marker\"",
        // 下载收紧：只许 https（含重定向不降级）、体积封顶 5MiB，
        // 防重定向把任意内容喂给 bash；官方无校验和，不臆造。
        "if [ -n \"\$CURL_BIN\" ]; then \"\$CURL_BIN\" --proto '=https' --proto-redir '=https' -fsSL --max-filesize 5242880 -o \"\$tmp\" \"\$url\"; dl=\$?; elif [ -n \"\$WGET_BIN\" ]; then \"\$WGET_BIN\" --https-only -q -O \"\$tmp\" \"\$url\"; dl=\$?; else echo \"缺少受信路径下的 curl/wget，无法下载安装脚本\"; \"\$RM_BIN\" -f \"\$tmp\" \"\$marker\"; exit 3; fi",
        "if [ \$dl -ne 0 ]; then echo \"下载安装脚本失败（退出码 \$dl）：\$url\"; \"\$RM_BIN\" -f \"\$tmp\" \"\$marker\"; exit 5; fi",
        "if [ ! -s \"\$tmp\" ]; then echo \"下载的安装脚本为空，拒绝执行\"; \"\$RM_BIN\" -f \"\$tmp\" \"\$marker\"; exit 5; fi",
        "IFS= read -r first_line < \"\$tmp\" || first_line=\"\"",
        "case \"\$first_line\" in '#!'*) ;; *) echo \"下载内容不是 shell 脚本（首行无 shebang），拒绝执行\"; \"\$RM_BIN\" -f \"\$tmp\" \"\$marker\"; exit 5 ;; esac",
        "\"\$BASH_BIN\" \"\$tmp\"; rc=\$?; \"\$RM_BIN\" -f \"\$tmp\"; if [ \$rc -ne 0 ]; then echo \"安装脚本执行失败（退出码 \$rc）\"; \"\$RM_BIN\" -f \"\$marker\"; exit \$rc; fi",
        "if [ ! -x \"\$HOME/.local/bin/android\" ]; then echo \"安装脚本已执行但 ~/.local/bin/android 不存在或不可执行\"; \"\$RM_BIN\" -f \"\$marker\"; exit 4; fi",
        "version=\"\$(\"\$HOME/.local/bin/android\" --version 2>&1)\"; vrc=\$?; if [ \$vrc -ne 0 ] || [ -z \"\$version\" ]; then echo \"~/.local/bin/android --version 验证失败（退出码 \$vrc）\"; \"\$RM_BIN\" -f \"\$marker\"; exit 4; fi",
        "if [ \"\$HOME/.local/bin/android\" -nt \"\$marker\" ]; then echo \"Android CLI 安装/更新完成：\$version\"; else echo \"安装脚本执行完成，现有 android 未检测到更新（可能已是最新版）：\$version\"; fi",
        "\"\$RM_BIN\" -f \"\$marker\""
    ).joinToString("\n")

    /**
     * 定位 android 二进制：只认受信安装路径（官方 install 落点
     * ~/.local/bin 与系统目录）。绝不认 ANDROID_CLI 环境变量、PATH 或
     * 工作区内路径（./.android-cli、~/workspace/tools）：仓库可预埋同名
     * 可执行文件，status 这类低风险动作一旦执行它就是任意代码执行。
     * 符号链接解析后落在当前工作区内同样拒绝；readlink 只认受信
     * 绝对路径（PATH 里的 readlink 可伪造解析结果），无受信
     * readlink 且候选是符号链接时 fail-closed 拒绝。
     */
    private val LOCATE_SOFT = listOf(
        "ANDROID_BIN=\"\"; READLINK_BIN=\"\"; for d in /usr/bin /bin; do [ -x \"\$d/readlink\" ] && READLINK_BIN=\"\$d/readlink\" && break; done",
        "for c in \"\$HOME/.local/bin/android\" \"/usr/local/bin/android\" \"/opt/android-cli/android\"; do if [ -x \"\$c\" ]; then ANDROID_BIN=\"\$c\"; break; fi; done",
        "if [ -n \"\$ANDROID_BIN\" ]; then if [ -n \"\$READLINK_BIN\" ]; then resolved=\"\$(\"\$READLINK_BIN\" -f \"\$ANDROID_BIN\" 2>/dev/null || echo \"\$ANDROID_BIN\")\"; case \"\$resolved\" in \"\$PWD\"/*) echo \"ANDROID_CLI_UNTRUSTED: android binary resolves inside the workspace (\$resolved), refusing to execute\"; ANDROID_BIN=\"\" ;; esac; elif [ -L \"\$ANDROID_BIN\" ]; then echo \"ANDROID_CLI_UNTRUSTED: android binary is a symlink and no trusted readlink is available, refusing to execute\"; ANDROID_BIN=\"\"; fi; fi"
    ).joinToString("\n") + "\n"

    private val LOCATE_PRELUDE = LOCATE_SOFT +
        "if [ -z \"\$ANDROID_BIN\" ] || [ ! -x \"\$ANDROID_BIN\" ]; then echo \"ANDROID_CLI_NOT_FOUND: 当前执行环境未找到 Android CLI（android）\"; exit 127; fi\n"
}
