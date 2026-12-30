package com.hulicode.feature.agent.presentation.component

import android.webkit.MimeTypeMap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Brand
import com.hulicode.core.theme.Radius
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.ImageSource
import com.hulicode.core.ui.ImageViewerRequest
import com.hulicode.core.ui.LocalImageViewer
import com.hulicode.feature.agent.domain.model.AgentAttachment
import com.hulicode.feature.agent.domain.model.AgentUIMessage
import com.hulicode.feature.agent.domain.model.MessageRole
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.ExternalLink
import compose.icons.feathericons.Share2
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * 本轮 AI 改动文件卡片：应用侧确定性收集，不靠模型在总结里自觉列。
 *
 * 数据来源是已落库的 TOOL 消息（toolName + toolArgs + isError 随消息持久化），
 * 因此历史回放、重启后卡片仍在，不需要新表/迁移。只认真正写文件的工具
 * （writeFile / editFile 及常见别名、generateImage 的 output_path）且执行成功；
 * sendFile 已有常显文件行、readFile 只是读取，都不重复收。Bash/terminal 里
 * 用命令写出的文件无法从参数确定，仍靠系统提示词要求模型在总结里列出或 sendFile。
 */
internal data class TurnChangedFile(
    /** 工具参数里的原始路径（容器路径 / ~/workspace 相对路径 / 远程路径原样保留）。 */
    val path: String,
    val toolName: String
) {
    val fileName: String get() = path.trimEnd('/').substringAfterLast('/').ifBlank { path }
}

/** 单轮最多展示的文件数：超过先折叠，点「展开全部」再看，避免大改动把总结顶没。 */
private const val TURN_CHANGED_FILES_COLLAPSED = 8

/** 单轮收集上限：防工具循环失控时一轮刷出几百行卡片。 */
private const val TURN_CHANGED_FILES_MAX = 50

private val WRITE_TOOL_PATH_KEYS: Map<String, List<String>> = mapOf(
    "writefile" to listOf("path", "file_path", "file"),
    "editfile" to listOf("path", "file_path", "file"),
    "createfile" to listOf("path", "file_path", "file"),
    "write_file" to listOf("path", "file_path", "file"),
    "edit_file" to listOf("path", "file_path", "file"),
    "create_file" to listOf("path", "file_path", "file"),
    "generateimage" to listOf("output_path")
)

/**
 * 每轮改动文件：返回「轮末结果消息 id → 文件列表」，与 [computeTaskDurations]
 * 同口径挂在最终回复下方。仍在执行的末轮不挂（文件还在变，等收工再定版）。
 * 分页窗口切在轮中间的 leading 散消息同样处理：其结果消息也能承接卡片。
 */
internal fun computeTurnChangedFiles(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, List<TurnChangedFile>> {
    val (leading, turns) = splitChatTurns(messages)
    val result = mutableMapOf<String, List<TurnChangedFile>>()
    fun collect(body: List<AgentUIMessage>, finished: Boolean) {
        if (!finished) return
        val endMessage = body.lastOrNull { it.isResultCandidate() } ?: return
        // 同一文件改多次只留一行，位置按最后一次改动排（最近改的在后面）。
        val byPath = LinkedHashMap<String, TurnChangedFile>()
        for (message in body) {
            if (message.role != MessageRole.TOOL || message.isError) continue
            val toolName = message.toolName?.trim().orEmpty()
            val keys = WRITE_TOOL_PATH_KEYS[toolName.lowercase()] ?: continue
            val path = extractToolPathArgCached(message.id, message.toolArgs, keys) ?: continue
            byPath.remove(path)
            byPath[path] = TurnChangedFile(path = path, toolName = toolName)
        }
        if (byPath.isNotEmpty()) {
            result[endMessage.id] = byPath.values.take(TURN_CHANGED_FILES_MAX)
        }
    }
    // leading 不是末轮（后面还有轮次）时视为已结束；整段只有 leading 且仍在跑则不挂。
    collect(leading, finished = turns.isNotEmpty() || lastTurnFinished)
    turns.forEachIndexed { index, turn ->
        collect(turn.messages, finished = index != turns.lastIndex || lastTurnFinished)
    }
    return result
}

/**
 * 从工具参数 JSON 取路径。toolArgs 落库有字节上限，大文件 writeFile 的参数
 * 可能被截断成残缺 JSON；解析失败时用正则兜底捞 `"path": "..."`，
 * 路径通常在参数前部，捞不到就放弃这一行（不猜）。
 */
/**
 * toolArgs 路径解析缓存：停止时 isBusy 翻转与结算落库会连触发两遍全量
 * meta 重算，此前每遍对全部历史 write 工具的 toolArgs（单条上限 4 万字符）
 * 在主线程完整 JSON 解析、失败再正则兜底，长会话停止即 ANR/OOM。
 * toolArgs 落库后基本不变，按 messageId + 长度缓存；同 id 改写时长度
 * 变化自然失效。进程级有界，超限整表清空（重算一遍即可，不做 LRU 复杂度）。
 */
// ConcurrentHashMap 不允许 null 值：解析失败以空串哨兵缓存（合法路径非空）。
private val toolPathArgCache = java.util.concurrent.ConcurrentHashMap<String, String>()

private fun extractToolPathArgCached(messageId: String, argsJson: String?, keys: List<String>): String? {
    if (argsJson.isNullOrBlank()) return null
    val cacheKey = messageId + "#" + argsJson.length + "#" + keys.firstOrNull().orEmpty()
    toolPathArgCache[cacheKey]?.let { return it.takeIf { path -> path.isNotEmpty() } }
    val parsed = extractToolPathArg(argsJson, keys)
    if (toolPathArgCache.size > 512) toolPathArgCache.clear()
    toolPathArgCache[cacheKey] = parsed.orEmpty()
    return parsed
}

private fun extractToolPathArg(argsJson: String?, keys: List<String>): String? {
    if (argsJson.isNullOrBlank()) return null
    val parsed = runCatching {
        val obj = Json.parseToJsonElement(argsJson).jsonObject
        keys.firstNotNullOfOrNull { key ->
            (obj[key] as? JsonPrimitive)?.contentOrNull
        }
    }.getOrNull()
    val raw = parsed ?: keys.firstNotNullOfOrNull { key ->
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(argsJson)?.groupValues?.get(1)?.let { escaped ->
                runCatching {
                    (Json.parseToJsonElement("\"$escaped\"") as? JsonPrimitive)?.contentOrNull
                }.getOrNull()
            }
    }
    return raw?.trim()?.takeIf { it.isNotEmpty() && !it.endsWith("/") }
}

/** 图片扩展名：点击走内置全屏查看器（容器路径回读，远程 SSH 同样可用）。 */
private val IMAGE_EXTS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "ico"
)

/** 二进制/媒体扩展名：内置编辑器打不开或无意义，点击直接走外部应用。 */
private val EXTERNAL_ONLY_EXTS = setOf(
    "apk", "apks", "xapk", "aab", "pdf", "zip", "tar", "gz", "bz2", "xz", "7z", "rar",
    "mp4", "mkv", "mov", "avi", "webm", "mp3", "wav", "flac", "ogg", "m4a",
    "doc", "docx", "xls", "xlsx", "ppt", "pptx", "db", "sqlite", "sqlite3",
    "so", "dex", "class", "jar", "war", "bin", "exe", "dmg", "iso"
)

private fun TurnChangedFile.extension(): String =
    fileName.substringAfterLast('.', "").lowercase()

/** 转成附件形态复用既有外部打开/分享通道（FileProvider、远程回读、APK 安装都在那条链上）。 */
private fun TurnChangedFile.toAttachment(): AgentAttachment {
    val ext = extension()
    return AgentAttachment(
        fileName = fileName,
        containerPath = path,
        localPath = "",
        mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*",
        sizeBytes = 0L,
        isImage = ext in IMAGE_EXTS
    )
}

/**
 * 最终回复下方的「本轮改动文件」列表：一行一个文件。
 *
 * 点击：图片进内置查看器、文本/代码经聊天区 [LocalUriHandler] 进内置编辑器
 * （与 Markdown 文件链接同一路由）、二进制直接外部打开。
 * 行尾两个按钮：外部应用打开、分享。文件已被删/移动时外部通道会提示不存在，
 * 卡片本身保留（它是本轮改动的记录，不随文件消失而消失）。
 */
@Composable
internal fun TurnChangedFilesList(files: List<TurnChangedFile>) {
    if (files.isEmpty()) return
    var expanded by remember(files) { mutableStateOf(false) }
    val visible = if (expanded) files else files.take(TURN_CHANGED_FILES_COLLAPSED)
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Text(
            text = stringResource(R.string.chat_turn_changed_files, files.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        visible.forEach { file -> TurnChangedFileRow(file) }
        if (files.size > TURN_CHANGED_FILES_COLLAPSED) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Radius.sm))
                    .clickable { expanded = !expanded }
                    .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Icon(
                    if (expanded) FeatherIcons.ChevronUp else FeatherIcons.ChevronDown,
                    contentDescription = null,
                    tint = Brand.IconGray,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = stringResource(
                        if (expanded) R.string.chat_turn_changed_files_collapse
                        else R.string.chat_turn_changed_files_expand,
                        files.size - TURN_CHANGED_FILES_COLLAPSED
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun TurnChangedFileRow(file: TurnChangedFile) {
    val viewer = LocalImageViewer.current
    val uriHandler = LocalUriHandler.current
    val opener = LocalAttachmentOpener.current
    val sharer = LocalAttachmentSharer.current
    val ext = file.extension()
    val openInApp: () -> Unit = {
        when {
            ext in IMAGE_EXTS -> viewer.show(
                ImageViewerRequest(
                    sources = listOf(ImageSource.ContainerPath(file.path)),
                    title = file.fileName
                )
            )
            ext in EXTERNAL_ONLY_EXTS -> opener.open(file.toAttachment())
            // 聊天区 LocalUriHandler 已被 FileAwareUriHandler 覆盖：文件路径进编辑器。
            else -> runCatching { uriHandler.openUri(file.path) }
                .onFailure { opener.open(file.toAttachment()) }
        }
    }
    Surface(
        shape = RoundedCornerShape(Radius.md),
        color = chatMutedSurfaceColor(),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.md))
            .clickable(
                onClickLabel = stringResource(R.string.chat_attachment_open, file.fileName),
                onClick = openInApp
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.sm, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Icon(
                fileTypeIconFor(file.fileName),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = file.path,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = { opener.open(file.toAttachment()) },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    FeatherIcons.ExternalLink,
                    contentDescription = stringResource(
                        R.string.chat_turn_changed_file_open_external, file.fileName
                    ),
                    tint = Brand.IconGray,
                    modifier = Modifier.size(16.dp)
                )
            }
            IconButton(
                onClick = { sharer.share(file.toAttachment()) },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    FeatherIcons.Share2,
                    contentDescription = stringResource(
                        R.string.chat_turn_changed_file_share, file.fileName
                    ),
                    tint = Brand.IconGray,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}
