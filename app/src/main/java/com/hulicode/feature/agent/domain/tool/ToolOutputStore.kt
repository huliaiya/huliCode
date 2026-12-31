package com.hulicode.feature.agent.domain.tool

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.core.workspace.FileAccessProvider
import com.hulicode.feature.execution.domain.PathHomeResolver
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

data class StoredToolOutput(
    val preview: String,
    val truncated: Boolean,
    val totalChars: Long,
    val outputPath: String? = null,
    val storageError: String? = null
)

@Singleton
class ToolOutputStore @Inject constructor(
    private val containerInstaller: ContainerInstaller,
    private val fileAccess: FileAccessProvider,
    private val pathHomeResolver: PathHomeResolver,
    @param:ApplicationContext private val appContext: Context
) {
    private companion object {
        const val TAG = "ToolOutputStore"
        const val OUTPUT_DIR = "tool-output"
        /**
         * 内联上限 12k 字符（此前单字段 40k）：工具输出是上下文膨胀主因，
         * 40k 一条就吃掉小窗口模型大半预算。超限原文落盘、预览带路径，
         * 模型需要细节时按路径读文件。多大字段时各字段合计同样封顶 12k。
         */
        const val MAX_INLINE_CHARS = 12_000
        /** 多字段截断后序列化允许的元数据/其它小字段余量，超出才整体截断。 */
        const val SERIALIZED_ALLOWANCE_CHARS = 4_096
        val LARGE_TEXT_FIELDS = listOf("output", "content", "text", "stdout", "stderr", "body", "result")
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
    }

    private val json = Json { encodeDefaults = true }

    /**
     * 设备本地存档目录（宿主路径），仅供本机存储占用统计与清理。
     * 写入落在当前执行环境（本地即此目录；远程经 SFTP 落到服务器 home 下的 `.hulicode/tool-output`），
     * 故远程模式下本目录为空、实际存档在远端。
     */
    val outputDir: File get() = File(containerInstaller.hulicodeDir, OUTPUT_DIR)

    fun process(toolName: String, callId: String, result: ToolResult): ToolResult {
        return when (result) {
            is ToolResult.Success -> ToolResult.Success(processElement(toolName, callId, result.data))
            is ToolResult.Partial -> ToolResult.Partial(processElement(toolName, callId, result.data), result.message)
            is ToolResult.Error -> {
                val stored = boundText(toolName, callId, result.message)
                if (stored.truncated) result.copy(message = stored.preview) else result
            }
        }
    }

    fun boundText(
        toolName: String,
        callId: String,
        text: String,
        maxChars: Int = MAX_INLINE_CHARS
    ): StoredToolOutput {
        if (text.length <= maxChars) {
            return StoredToolOutput(
                preview = text,
                truncated = false,
                totalChars = text.length.toLong()
            )
        }

        val writeResult = writeFullOutput(toolName, callId, text)
        val preview = buildPreview(text, writeResult.outputPath, maxChars)
        return StoredToolOutput(
            preview = preview,
            truncated = true,
            totalChars = text.length.toLong(),
            outputPath = writeResult.outputPath,
            storageError = writeResult.storageError
        )
    }

    private fun processElement(toolName: String, callId: String, element: JsonElement): JsonElement {
        val primitive = element as? JsonPrimitive
        if (primitive?.isString == true) {
            val stored = boundText(toolName, callId, primitive.content)
            return if (stored.truncated) stored.toJsonObject("output") else element
        }

        val obj = element as? JsonObject
        if (obj != null) {
            // 大文本字段合计封顶 MAX_INLINE_CHARS：此前每字段各截到 40k、
            // 序列化放宽到 80k，stdout+stderr 两条就能塞进近 80k。
            // 单字段超限、或多字段各自未超但合计超限，都走这里分配预算。
            val textFields = LARGE_TEXT_FIELDS.mapNotNull { key ->
                val field = obj[key] as? JsonPrimitive
                val value = if (field?.isString == true) field.content else null
                if (value != null) key to value else null
            }
            if (textFields.sumOf { it.second.length } > MAX_INLINE_CHARS) {
                val updated = obj.toMutableMap()
                val shares = allocateShares(textFields.map { it.second.length }, MAX_INLINE_CHARS)
                var primaryStored: StoredToolOutput? = null
                var truncatedTotalChars = 0L
                textFields.forEachIndexed { index, (key, value) ->
                    val share = shares[index]
                    if (value.length > share) {
                        // 每字段原文单独落盘，预览内嵌各自路径，另加
                        // <字段>_output_path 元数据，路径不被后一字段覆盖。
                        val stored = boundText(toolName, callId, value, share)
                        updated[key] = JsonPrimitive(stored.preview)
                        updated["${key}_truncated"] = JsonPrimitive(true)
                        updated["${key}_total_chars"] = JsonPrimitive(stored.totalChars)
                        stored.outputPath?.let { updated["${key}_output_path"] = JsonPrimitive(it) }
                        stored.storageError?.let {
                            updated["${key}_output_storage_error"] = JsonPrimitive(it)
                        }
                        truncatedTotalChars += stored.totalChars
                        // 兼容旧口径的 output_path 指向最大的被截字段。
                        if (primaryStored == null ||
                            stored.totalChars > primaryStored!!.totalChars
                        ) {
                            primaryStored = stored
                        }
                    }
                }
                primaryStored?.let { primary ->
                    updated["output_truncated"] = JsonPrimitive(true)
                    updated["output_total_chars"] = JsonPrimitive(truncatedTotalChars)
                    primary.outputPath?.let { updated["output_path"] = JsonPrimitive(it) }
                    primary.storageError?.let {
                        updated["output_storage_error"] = JsonPrimitive(it)
                    }
                }
                val resultObj = JsonObject(updated)
                if (json.encodeToString(resultObj).length <=
                    MAX_INLINE_CHARS + SERIALIZED_ALLOWANCE_CHARS
                ) {
                    return resultObj
                }
                // 其它非大文本字段仍把序列化撑爆时落入下方整体截断，
                // 整体原文（含各字段预览与路径）一并落盘。
            }
        }

        val serialized = json.encodeToString(element)
        if (serialized.length <= MAX_INLINE_CHARS) return element

        val stored = boundText(toolName, callId, serialized)
        return stored.toJsonObject("content")
    }

    private fun StoredToolOutput.toJsonObject(primaryField: String): JsonObject {
        val data = mutableMapOf<String, JsonElement>(
            primaryField to JsonPrimitive(preview),
            "output_truncated" to JsonPrimitive(truncated),
            "output_total_chars" to JsonPrimitive(totalChars)
        )
        outputPath?.let { data["output_path"] = JsonPrimitive(it) }
        storageError?.let { data["output_storage_error"] = JsonPrimitive(it) }
        return JsonObject(data)
    }

    /**
     * 多字段预算注水分配：小字段先拿满原文长度，剩余预算再均分给大字段，
     * 避免按比例分配时把本可完整保留的小字段（如短 stderr）也截掉。
     * 返回与 [lengths] 同序的份额，合计不超过 [budget]。
     */
    private fun allocateShares(lengths: List<Int>, budget: Int): List<Int> {
        val shares = IntArray(lengths.size)
        var remaining = budget.coerceAtLeast(0)
        val pending = lengths.indices.sortedBy { lengths[it] }.toMutableList()
        while (pending.isNotEmpty()) {
            val fairShare = remaining / pending.size
            val smallest = pending.first()
            if (lengths[smallest] <= fairShare) {
                shares[smallest] = lengths[smallest]
                remaining -= lengths[smallest]
                pending.removeAt(0)
            } else {
                // 剩余字段都超过均分额：均分，余数逐个补给较小字段。
                pending.forEachIndexed { index, fieldIndex ->
                    shares[fieldIndex] = fairShare + if (index < remaining % pending.size) 1 else 0
                }
                break
            }
        }
        return shares.toList()
    }

    private fun buildPreview(text: String, outputPath: String?, maxChars: Int): String {
        val storageHint = if (outputPath != null) {
            appContext.getString(R.string.tool_output_saved_hint, outputPath)
        } else {
            appContext.getString(R.string.tool_output_unsaved_hint)
        }
        // 头尾各占一半，省略说明的字符数从尾部份额里扣，保证预览总长不超上限。
        val headChars = (maxChars / 2).coerceAtLeast(0)
        val noteProbe = appContext.getString(R.string.tool_output_omitted, text.length, storageHint)
        val tailChars = (maxChars - headChars - noteProbe.length).coerceAtLeast(0)
        val omitted = (text.length - headChars - tailChars).coerceAtLeast(0)
        return buildString {
            append(text.take(headChars))
            append(appContext.getString(R.string.tool_output_omitted, omitted, storageHint))
            if (tailChars > 0) append(text.takeLast(tailChars))
        }
    }

    private fun writeFullOutput(toolName: String, callId: String, text: String): StoredPathResult {
        return try {
            val dir = "${pathHomeResolver.hulicodeRoot()}/$OUTPUT_DIR"
            fileAccess.mkdirs(dir)
            val path = uniqueOutputPath(dir, toolName, callId)
            fileAccess.writeFile(path, text, overwrite = false)
            FileLogger.i(TAG, "工具输出已保存: $path (${text.length} chars)")
            StoredPathResult(outputPath = path)
        } catch (e: Exception) {
            FileLogger.w(TAG, "保存工具输出失败: ${e.message}", e)
            StoredPathResult(storageError = e.message ?: "保存工具输出失败")
        }
    }

    private fun uniqueOutputPath(dir: String, toolName: String, callId: String): String {
        val timestamp = LocalDateTime.now().format(TIMESTAMP_FORMAT)
        val baseName = buildString {
            append(timestamp)
            append('-')
            append(sanitize(toolName).ifBlank { "tool" })
            val id = sanitize(callId).take(12)
            if (id.isNotBlank()) {
                append('-')
                append(id)
            }
        }

        val dirSlash = dir.trimEnd('/')
        var candidate = "$dirSlash/$baseName.log"
        var index = 1
        while (fileAccess.exists(candidate)) {
            candidate = "$dirSlash/$baseName-$index.log"
            index++
        }
        return candidate
    }

    private fun sanitize(value: String): String {
        return value.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '-'
        }.joinToString("").trim('-')
    }

    private data class StoredPathResult(
        val outputPath: String? = null,
        val storageError: String? = null
    )
}
