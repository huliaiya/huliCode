package com.hulicode.feature.plugin.runtime

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.execution.domain.ContainerNotInitializedException
import com.hulicode.feature.execution.domain.LinuxContainerEngine
import com.hulicode.feature.plugin.data.PluginPackageReader
import com.hulicode.feature.plugin.domain.PluginRuntime
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionModeHolder
import com.hulicode.feature.execution.domain.TerminalSessionProvider
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** 依赖准备结果；UI 按类型展示状态与原因。 */
sealed interface PluginDependencyResult {
    /** 依赖已就绪；[hash] 是依赖输入文件的摘要，文件变化后需要重新准备。 */
    data class Ready(val hash: String) : PluginDependencyResult

    /** 容器里缺少 node/npm 或 python3/venv，引导用户去终端「环境安装」。 */
    data class MissingRuntime(val message: String) : PluginDependencyResult

    /** 安装命令失败，[message] 带截断后的输出。 */
    data class Failed(val message: String, val code: String? = null) : PluginDependencyResult
}

/**
 * 在本地容器准备插件运行时依赖。
 *
 * 依赖清单由宿主读取和裁剪，npm 只看到生产 dependencies；容器只执行固定的安装命令，
 * 不负责解析插件包里的 devDependencies，也不接收插件提供的 shell 片段。
 */
@Singleton
class PluginDependencyPreparer @Inject constructor(
    private val installer: ContainerInstaller,
    private val engine: LinuxContainerEngine,
    private val terminalProvider: TerminalSessionProvider,
    private val containerSettingsRepository: ContainerSettings,
    private val executionModeHolder: ExecutionModeHolder,
    @param:ApplicationContext private val appContext: Context
) {

    suspend fun prepare(runtime: PluginRuntime): PluginDependencyResult = try {
        prepareInternal(runtime)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        FileLogger.w(TAG, "[${runtime.pluginId}] 依赖准备失败", e)
        PluginDependencyResult.Failed(e.message ?: e.javaClass.simpleName)
    }

    private suspend fun prepareInternal(runtime: PluginRuntime): PluginDependencyResult {
        val dependency = runtime.dependencies
            ?: return PluginDependencyResult.Ready("")
        val profile = containerSettingsRepository.resolveRuntimeProfile(
            executionModeHolder.currentBackend().capabilities.isRemoteEnvironment
        )
        engine.notReadyHintFor(profile)?.let {
            return PluginDependencyResult.MissingRuntime(it)
        }

        val missing = if (dependency.tool == "npm") checkCommands("node", "npm")
        else checkCommands("python3")
        if (missing.isNotEmpty()) {
            return PluginDependencyResult.MissingRuntime(
                appContext.getString(
                    R.string.plugin_deps_missing_tools,
                    missing.joinToString(appContext.getString(R.string.common_list_separator))
                )
            )
        }

        return when (dependency.tool) {
            "npm" -> prepareNpm(runtime)
            "pip" -> preparePip(runtime, dependency.file)
            else -> PluginDependencyResult.Failed(appContext.getString(R.string.plugin_deps_unsupported_tool, dependency.tool))
        }
    }

    private suspend fun prepareNpm(runtime: PluginRuntime): PluginDependencyResult {
        val dependencyFile = runtime.dependencies?.file
            ?: return PluginDependencyResult.Failed(appContext.getString(R.string.plugin_deps_missing_manifest))
        val tempDir = File(runtime.installDir.parentFile, ".deps-${UUID.randomUUID()}")
        return try {
            val packageJson = productionPackageJson(dependencyFile)
            if (!tempDir.mkdirs()) throw IOException(appContext.getString(R.string.plugin_deps_create_dir_failed))
            // 有 lockfile 时按 lockfile 精确安装（npm ci），版本不随 registry
            // 漂移；npm ci 要求 package.json 与 lockfile 同步，故此时用原始
            // 清单（脚本仍被禁用、dev 依赖仍省略）。无 lockfile 只能按声明
            // 区间解析，用裁剪后的生产清单。两种路径都禁用 lifecycle 脚本，
            // 依赖包的安装脚本不得在准备阶段执行任意代码。
            val lockFile = listOf("package-lock.json", "npm-shrinkwrap.json")
                .map { File(dependencyFile.parentFile, it) }
                .firstOrNull { it.isFile }
            File(tempDir, "package.json").writeText(
                if (lockFile != null) dependencyFile.readText() else packageJson
            )
            val tempPath = shellQuote(installer.containerPathFor(tempDir))
            val command = if (lockFile != null) {
                lockFile.copyTo(File(tempDir, lockFile.name), overwrite = true)
                "cd $tempPath && npm ci --omit=dev --ignore-scripts --no-audit --no-fund"
            } else {
                "cd $tempPath && npm install --no-save --package-lock=false --ignore-scripts --no-audit --no-fund"
            }
            FileLogger.i(TAG, "[${runtime.pluginId}] 准备依赖: npm ${dependencyFile.name}")
            val result = runCommand(runtime.pluginId, command, appContext.getString(R.string.plugin_deps_tab_title, runtime.pluginId))
            if (result.exitCode != 0) {
                FileLogger.w(TAG, "[${runtime.pluginId}] 依赖安装失败 exitCode=${result.exitCode}")
                return PluginDependencyResult.Failed(tail(result.output))
            }
            val installed = File(tempDir, "node_modules")
            if (!installed.isDirectory) return PluginDependencyResult.Failed(appContext.getString(R.string.plugin_deps_npm_no_node_modules))
            replaceNodeModules(runtime.installDir, installed)
            PluginDependencyResult.Ready(sha256(dependencyFile))
        } catch (e: Throwable) {
            // 取消必须向上传播，不能当普通失败吞掉
            if (e is CancellationException) throw e
            FileLogger.w(TAG, "[${runtime.pluginId}] 依赖准备失败", e)
            PluginDependencyResult.Failed(
                    appContext.getString(
                        R.string.plugin_deps_install_failed, e.message ?: e.javaClass.simpleName
                    )
                )
        } finally {
            deleteTree(tempDir)
        }
    }

    private suspend fun preparePip(runtime: PluginRuntime, dependencyFile: File): PluginDependencyResult {
        val requireHashes = validateRequirements(dependencyFile)
            ?: return PluginDependencyResult.Failed("unsupported pip requirement source")
        val dir = shellQuote(installer.containerPathFor(runtime.installDir))
        val file = shellQuote(installer.containerPathFor(dependencyFile))
        // only-binary 拒绝 sdist 构建（构建即执行任意代码）；文件带 hash 时
        // 强制校验 hash。index 来源不由 requirements 改写（见校验）。
        val hashFlag = if (requireHashes) " --require-hashes" else ""
        val command = "cd $dir && python3 -m venv .venv && .venv/bin/pip install --disable-pip-version-check --only-binary=:all:$hashFlag -r $file"
        FileLogger.i(TAG, "[${runtime.pluginId}] 准备依赖: pip ${dependencyFile.name}")
        val result = runCommand(runtime.pluginId, command, appContext.getString(R.string.plugin_deps_tab_title, runtime.pluginId))
        if (result.exitCode != 0) {
            FileLogger.w(TAG, "[${runtime.pluginId}] 依赖安装失败 exitCode=${result.exitCode}")
            return PluginDependencyResult.Failed(tail(result.output))
        }
        return PluginDependencyResult.Ready(sha256(dependencyFile))
    }

    // requirements 只允许默认 index 上的普通包规格：拒绝选项行（改 index、
    // 可编辑安装等）、直链与 VCS/本地路径。返回是否带 hash 钉扎，非法返回 null。
    private fun validateRequirements(file: File): Boolean? {
        var hasHash = false
        val text = runCatching { file.readText() }
            .onFailure { FileLogger.w(TAG, "读取 pip requirements 失败", it) }
            .getOrNull() ?: return null
        if (text.length > MAX_REQUIREMENTS_CHARS) return null
        for (rawLine in text.lines()) {
            val line = rawLine.substringBefore('#').trim().removeSuffix("\\").trim()
            if (line.isEmpty()) continue
            val lower = line.lowercase()
            when {
                lower.startsWith("--hash=") -> hasHash = true
                line.startsWith("-") -> return null
                lower.contains("://") || lower.startsWith("git+") ||
                    lower.startsWith("file:") || line.contains(" @ ") -> return null
                !REQUIREMENT_LINE.matches(line) -> return null
            }
        }
        return hasHash
    }

    private fun productionPackageJson(file: File): String {
        val source = Json.parseToJsonElement(file.readText()).jsonObject
        // 依赖只允许 registry 版本区间：file/link/git/直链会绕过 registry
        // 与 lockfile 钉扎，指向任意来源代码。
        val deps = source["dependencies"] as? JsonObject
        deps?.forEach { (name, spec) ->
            val value = (spec as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
            val lower = value.lowercase()
            if (value.isBlank() || lower.startsWith("file:") || lower.startsWith("link:") ||
                lower.startsWith("git+") || lower.startsWith("git:") ||
                lower.startsWith("http:") || lower.startsWith("https:") ||
                lower.startsWith("github:") || value.contains("://")
            ) {
                throw IOException("unsupported npm dependency source: $name")
            }
        }
        val production = buildJsonObject {
            source["name"]?.let { put("name", it) }
            source["version"]?.let { put("version", it) }
            put("private", true)
            put("dependencies", source["dependencies"] ?: JsonObject(emptyMap()))
        }
        return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), production)
    }

    private suspend fun runCommand(pluginId: String, command: String, title: String): CommandResult {
        val tabId = try {
            terminalProvider.startPluginCommand(command, title, pluginId)
        } catch (e: ContainerNotInitializedException) {
            return CommandResult(1, e.message.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            FileLogger.w(TAG, "[$pluginId] 启动依赖安装终端失败", e)
            return CommandResult(1, e.message ?: e.javaClass.simpleName)
        }
        var output = ""
        var status: com.hulicode.feature.execution.domain.TerminalTabStatus? = null
        return try {
            val completed = withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
                while (true) {
                    terminalProvider.getTabOutput(tabId)?.let { output = it.takeLast(MAX_OUTPUT_CHARS) }
                    status = terminalProvider.tabStatus(tabId)
                    val current = status
                    if (current == null || !current.running) return@withTimeoutOrNull true
                    kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                }
                false
            } ?: false
            when {
                !completed -> CommandResult(1, appContext.getString(R.string.plugin_deps_timeout))
                status == null -> CommandResult(1, output.ifBlank { appContext.getString(R.string.plugin_deps_terminal_closed) })
                else -> CommandResult(status?.exitCode ?: 1, output)
            }
        } finally {
            runCatching { terminalProvider.closeTab(tabId) }
                .onFailure { FileLogger.w(TAG, "关闭依赖安装终端失败: $tabId", it) }
        }
    }

    private data class CommandResult(val exitCode: Int, val output: String)

    private suspend fun checkCommands(vararg commands: String): List<String> {
        val missing = mutableListOf<String>()
        commands.forEach { name ->
            val result = runCatching {
                engine.runCommandSyncWithExit(
                    "command -v ${shellQuote(name)}",
                    projectPath = null,
                    timeoutMs = CHECK_TIMEOUT_MS
                )
            }.onFailure {
                if (it is CancellationException) throw it
                FileLogger.w(TAG, "检查依赖命令失败: $name", it)
            }.getOrNull()
            if (result == null || result.exitCode != 0) missing += name
        }
        return missing
    }

    private fun replaceNodeModules(pluginDir: File, source: File) {
        val target = File(pluginDir, "node_modules")
        val backup = File(pluginDir, ".node_modules.bak-${System.currentTimeMillis()}")
        // 先备份旧依赖再替换，失败时回滚，避免复制中途失败后插件既无旧依赖也无新依赖。
        val backupCreated = target.exists() && target.renameTo(backup)
        if (target.exists()) deleteTree(target)
        try {
            source.copyRecursively(target, overwrite = true)
            if (backupCreated) deleteTree(backup)
        } catch (e: Throwable) {
            runCatching { deleteTree(target) }
                .onFailure { FileLogger.w(TAG, "回滚清理 node_modules 失败", it) }
            if (backupCreated) {
                runCatching { backup.renameTo(target) }
                    .onFailure { FileLogger.w(TAG, "回滚恢复 node_modules 失败", it) }
            }
            throw e
        }
    }

    private fun deleteTree(file: File) {
        // 清理失败只记录，不能掩盖依赖准备的原始结果或取消。
        runCatching { deleteTreeInternal(file) }
            .onFailure { FileLogger.w(TAG, "清理依赖临时目录失败: ${file.name}", it) }
    }

    private fun deleteTreeInternal(file: File) {
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return
        Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun sha256(file: File): String = PluginPackageReader.sha256Hex(file.readBytes())

    private fun tail(output: String): String {
        val lines = output.trim().lines().takeLast(MAX_TAIL_LINES).joinToString("\n")
        return lines.take(MAX_TAIL_CHARS).ifBlank { appContext.getString(R.string.plugin_deps_no_output) }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val TAG = "PluginDeps"
        const val PREPARE_TIMEOUT_MS = 10 * 60_000L
        const val CHECK_TIMEOUT_MS = 30_000L
        const val MAX_TAIL_LINES = 20
        const val MAX_TAIL_CHARS = 2_000
        const val MAX_OUTPUT_CHARS = 16_000
        const val POLL_INTERVAL_MS = 300L
        const val MAX_REQUIREMENTS_CHARS = 256 * 1024
        val REQUIREMENT_LINE = Regex("^[A-Za-z0-9_.-]+(\\[[A-Za-z0-9_,.-]+\\])?\\s*([<>=!~]=?[^;]+)?(;.*)?$")
    }
}
