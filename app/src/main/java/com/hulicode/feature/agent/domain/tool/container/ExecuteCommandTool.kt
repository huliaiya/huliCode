package com.hulicode.feature.agent.domain.tool.container

import com.hulicode.feature.execution.domain.BoundedOutput
import com.hulicode.feature.execution.domain.CommandEngine
import com.hulicode.feature.execution.domain.CommandEvent
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.domain.tool.AgentTool
import com.hulicode.feature.agent.domain.tool.ParameterType
import com.hulicode.feature.agent.domain.tool.PendingToolPermission
import com.hulicode.feature.agent.domain.tool.StreamingAgentTool
import com.hulicode.feature.agent.domain.tool.ToolParameter
import com.hulicode.feature.agent.domain.tool.ToolCapability
import com.hulicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.agent.domain.tool.ToolStreamEvent
import com.hulicode.feature.agent.domain.session.SessionRepoAutoBinder
import com.hulicode.feature.agent.domain.tool.SessionWorkspaceGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject

/**
 * Tool that allows the AI agent to execute commands inside the Linux container.
 *
 * 命令在当前选中工作区目录下执行，使 AI 的 shell 操作（npm install、git 等）
 * 与文件工具作用于同一目录。
 *
 * 同时实现 [StreamingAgentTool]：优先逐行流式输出，让聊天里能实时看到命令执行过程；
 * [execute] 作为非流式兜底保留，最终聚合结果两者一致（喂回模型不变）。
 */
class ExecuteCommandTool @Inject constructor(
    private val commandEngine: CommandEngine,
    private val repoAutoBinder: SessionRepoAutoBinder
) : AgentTool(), StreamingAgentTool {
    private companion object {
        const val TAG = "ExecuteCommandTool"

        /** 默认超时（秒），与 [LinuxContainerEngine.DEFAULT_TIMEOUT_MS] 对齐。 */
        const val DEFAULT_TIMEOUT_SECONDS = 120L

        /** 超时上限（秒），与 [LinuxContainerEngine.MAX_TIMEOUT_MS] 对齐。 */
        const val MAX_TIMEOUT_SECONDS = 1_800L
    }

    override val name = "Bash"
    override val description = "在当前执行环境（本地容器或远程 SSH）中执行短时、一次性的 Shell 命令，等待命令结束后返回输出，适合状态查询、快速检查等临时操作。耗时任务、常驻服务或需要持续交互的命令用 terminal；不要用 & 在本工具中挂后台。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "要执行的 shell 命令",
            required = true
        ),
        "timeout" to ToolParameter(
            name = "timeout",
            type = ParameterType.INTEGER,
            description = "命令最长执行时间（秒），超时将被强制终止。默认 $DEFAULT_TIMEOUT_SECONDS 秒，上限 $MAX_TIMEOUT_SECONDS 秒。",
            required = false
        ),
        "elevate" to ToolParameter(
            name = "elevate",
            type = ParameterType.BOOLEAN,
            description = "命令被安全防护拒绝且确需执行时，设为 true 重试，通过弹窗申请用户单次授权，不保存为长期规则。PLAN 模式不支持。",
            required = false
        )
    )

    /** 解析 timeout（秒）参数并钳到合法范围，返回毫秒；缺省用默认值。 */
    private fun resolveTimeoutMs(args: Map<String, JsonElement>): Long {
        val seconds = args["timeout"]?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_SECONDS
        return seconds.coerceIn(1L, MAX_TIMEOUT_SECONDS) * 1000L
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val command = args["command"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val timeoutSeconds = resolveTimeoutMs(args) / 1000L
        return PendingToolPermission(
            id = callId,
            toolName = name,
            titleRes = com.hulicode.R.string.tool_confirm_command_title,
            summary = command,
            detailsRes = com.hulicode.R.string.tool_confirm_command_details,
            detailsArgs = listOf(timeoutSeconds.toString()),
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        execute(args, sessionId = null, projectRoot = "")

    /** 非流式路径同样做克隆自动绑定，不能只有流式路径绑、非流式漏绑。 */
    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.hulicode.feature.agent.domain.model.AgentContext
    ): ToolResult = execute(args, sessionId = context.sessionId, projectRoot = context.projectRoot)

    private suspend fun execute(
        args: Map<String, JsonElement>,
        sessionId: String?,
        projectRoot: String
    ): ToolResult {
        val command = args["command"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：command")

        // 工作目录只认本会话绑定的 projectRoot，绝不回退前台当前工作区：
        // 两会话并发时前台切到另一仓库，未绑会话的 Bash 若取全局 currentPath
        // 就会在别人的仓库里执行（P1-7）。未绑定直接拒绝，fail-closed。
        val workdir = SessionWorkspaceGuard.resolve(projectRoot)
            ?: return ToolResult.Error(
                SessionWorkspaceGuard.unboundError(name), "WORKSPACE_UNBOUND"
            )
        val scanRoot = workdir
        val gitCommand = repoAutoBinder.mightChangeRepo(command)
        val reposBefore = if (gitCommand) repoAutoBinder.snapshotRepos(scanRoot) else emptySet()
        return try {
            // 在当前工作区目录内执行，与文件工具保持同一根目录
            val timeoutMs = resolveTimeoutMs(args)
            FileLogger.d(TAG, "execute_command (timeout=${timeoutMs}ms): $command")
            val output = commandEngine.runCommandSync(command, workdir, timeoutMs)
            FileLogger.v(TAG, "execute_command 完成，输出 ${output.length} 字符")
            if (gitCommand) runCatchingCancellable {
                repoAutoBinder.afterCommand(sessionId, scanRoot, reposBefore)
            }.onFailure { FileLogger.w(TAG, "检测 AI 新建仓库失败", it) }
            ToolResult.Success(JsonPrimitive(output))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "execute_command 失败: $command", e)
            // 命令异常/超时时克隆可能已经落盘，仍检测一次再回报失败。
            if (gitCommand) runCatchingCancellable {
                repoAutoBinder.afterCommand(sessionId, scanRoot, reposBefore)
            }.onFailure { FileLogger.w(TAG, "检测 AI 新建仓库失败", it) }
            ToolResult.Error("执行命令失败: ${e.message}")
        }
    }

    /**
     * 流式执行：逐行 emit [ToolStreamEvent.Progress]，命令结束 emit [ToolStreamEvent.Completed]，
     * 其最终结果与 [execute] 等价（同样经 [BoundedOutput] 限幅：超大输出仅保留开头+结尾），
     * 保证喂回模型的内容一致且不会撑爆上下文。
     */
    override fun executeStream(
        args: Map<String, JsonElement>,
        context: com.hulicode.feature.agent.domain.model.AgentContext
    ): Flow<ToolStreamEvent> = flow {
        val command = args["command"]?.jsonPrimitive?.contentOrNull
        if (command == null) {
            emit(ToolStreamEvent.Completed(ToolResult.Error("缺少必需参数：command")))
            return@flow
        }

        // 限幅累积：喂回模型的最终结果只保留开头+结尾，避免超大输出撑爆上下文。
        val accumulated = BoundedOutput()
        // 同非流式路径：只认本会话 projectRoot，未绑定拒绝执行，
        // 绝不回退前台工作区（P1-7）。
        val workdir = SessionWorkspaceGuard.resolve(context.projectRoot)
        if (workdir == null) {
            emit(
                ToolStreamEvent.Completed(
                    ToolResult.Error(
                        SessionWorkspaceGuard.unboundError(name), "WORKSPACE_UNBOUND"
                    )
                )
            )
            return@flow
        }
        val scanRoot = workdir
        val gitCommand = repoAutoBinder.mightChangeRepo(command)
        val reposBefore = if (gitCommand) repoAutoBinder.snapshotRepos(scanRoot) else emptySet()
        try {
            val timeoutMs = resolveTimeoutMs(args)
            FileLogger.d(TAG, "execute_command(流式, timeout=${timeoutMs}ms): $command")
            commandEngine.runCommandStream(command, workdir, timeoutMs).collect { event ->
                when (event) {
                    is CommandEvent.Line -> {
                        accumulated.append(event.text)
                        accumulated.append("\n")
                        emit(ToolStreamEvent.Progress(event.text))
                    }
                    is CommandEvent.Exit -> { /* 结束在流完成后统一聚合 */ }
                }
            }
            FileLogger.v(TAG, "execute_command(流式) 完成，输出 ${accumulated.totalChars} 字符")
            if (gitCommand) runCatchingCancellable {
                repoAutoBinder.afterCommand(context.sessionId, scanRoot, reposBefore)
            }.onFailure { FileLogger.w(TAG, "检测 AI 新建仓库失败", it) }
            emit(ToolStreamEvent.Completed(ToolResult.Success(JsonPrimitive(accumulated.build()))))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 兜底：底层 flow 异常终止时，已逐行 emit 给用户的 Progress 仍应作为最终结果保留，
            // 而不是被这里抛出的空 Error 覆盖掉（否则模型只看到“执行失败”，之前展示的输出全丢）。
            FileLogger.e(TAG, "execute_command(流式) 异常(已保留此前输出 ${accumulated.totalChars} 字符): $command", e)
            // 流异常/超时时克隆可能已经落盘，仍检测一次自动绑定。
            if (gitCommand) runCatchingCancellable {
                repoAutoBinder.afterCommand(context.sessionId, scanRoot, reposBefore)
            }.onFailure { FileLogger.w(TAG, "检测 AI 新建仓库失败", it) }
            val saved = accumulated.build()
            val result = if (saved.isNotEmpty()) {
                ToolResult.Success(JsonPrimitive(saved))
            } else {
                ToolResult.Error("执行命令失败：${e.message}")
            }
            emit(ToolStreamEvent.Completed(result))
        }
    }
}
