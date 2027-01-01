package com.hulicode.feature.backup.data

import android.content.Context
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.backup.domain.AutoBackupDto
import com.hulicode.feature.backup.domain.AutoBackupFrequency
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.BackupTargetDto
import com.hulicode.feature.backup.domain.ExtraGeneralSettingsDto
import com.hulicode.feature.backup.domain.ImBridgeDto
import com.hulicode.feature.backup.domain.SshLoginKeyDto
import com.hulicode.feature.backup.data.local.entity.BackupTargetEntity
import kotlinx.coroutines.flow.first
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.File
import java.util.Date

/**
 * 备份新增数据段：AI 群聊、外观素材（背景图/自定义字体）、网络备份目标、
 * SSH 主机指纹与登录私钥、IM 桥接、会话附件、自动备份设置，以及应用设置
 * 此前漏掉的键（导航栏风格、插话模式、目标 Pro、超级岛/小狐狸等）。
 *
 * 密钥口径与既有段一致：只有勾「包含密钥」的加密备份才携带明文秘密，
 * 未勾时只带结构（账号/目标/索引），还原时保留本地已有秘密。
 */

internal data class ExtraSectionsMeta(
    val navBarStyle: String? = null,
    val extraGeneralSettings: ExtraGeneralSettingsDto? = null,
    val backupTargets: List<BackupTargetDto> = emptyList(),
    val imBridge: ImBridgeDto? = null,
    val sshHostKeys: Map<String, String> = emptyMap(),
    val sshLoginKeys: List<SshLoginKeyDto> = emptyList(),
    val autoBackup: AutoBackupDto? = null,
    val includesGroupChat: Boolean = false,
    val includesAppearanceAssets: Boolean = false,
    val includesSessionAttachments: Boolean = false,
    val customFontName: String? = null
)

private val IM_SECRET_PREFIXES = listOf(
    "qq_secret:", "wx_cred:", "wecom_cred:", "tg_token:", "dc_token:",
    "slack_app:", "slack_bot:", "dt_id:", "dt_secret:", "fs_id:", "fs_secret:",
    "mx_cred:", "wa_cred:", "wb_id:", "wb_secret:"
)

/** SSH 登录密钥 id 安全形态（防 prefs 键注入/碰撞覆盖）。 */
private val SSH_KEY_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

/** SSH 私钥文件名安全形态：单段 basename，无穿越/隐藏段。 */
private val SSH_KEY_FILE_REGEX = Regex("^[^/\\\\\\u0000-\\u001F]{1,128}$")

/** 采集新增段的元数据部分（二进制文件本体在写 tar 时流式写入）。 */
internal suspend fun BackupManagerImpl.collectExtraSectionsMeta(
    options: BackupOptions,
    includeSecrets: Boolean
): ExtraSectionsMeta {
    val navBarStyle = if (options.appSettings) {
        runCatching { navBarStyleRepository?.snapshot()?.name }.getOrNull()
    } else null
    val extraGeneral = if (options.appSettings) {
        runCatchingNonFatal {
            val g = generalSettingsRepository
            val fw = g.floatingWindowSettingsFlow.first()
            ExtraGeneralSettingsDto(
                runMessageDeliveryMode = g.runMessageDeliveryModeSnapshot(),
                goalProMode = g.goalProMode(),
                goalMaxTurns = g.goalMaxTurns(),
                goalMaxTokens = g.goalMaxTokens(),
                subagentMaxRunning = g.subagentMaxRunning(),
                autoExpandReasoning = g.autoExpandReasoningFlow.first(),
                autoCollapseReasoningDone = g.autoCollapseReasoningDoneFlow.first(),
                superIslandEnabled = g.superIslandEnabledSnapshot(),
                floatingWindowEnabled = fw.enabled,
                floatingWindowSizeDp = fw.sizeDp,
                floatingWindowOpacityPercent = fw.opacityPercent,
                floatingWindowOnlyInBackground = fw.onlyInBackground,
                floatingWindowEdgeDock = fw.edgeDockEnabled,
                floatingWindowShowText = fw.showText,
                floatingWindowShowStatusDot = fw.showStatusDot,
                floatingWindowShowContextInfo = fw.showContextInfo,
                floatingWindowShowSshInfo = fw.showSshInfo,
                floatingWindowShowRemoteStatsInfo = fw.showRemoteStatsInfo
            )
        }.getOrNull()
    } else null

    val targets = if (options.backupTargets) {
        runCatchingNonFatal {
            backupTargetDao?.getAll()?.first().orEmpty().map { entity ->
                // 不含密钥时附带字段同样脱敏：名称/路径/账号/桶里
                // 粘贴的令牌形态不得随明文/自动备份带出。
                val incidental: (String) -> String = if (includeSecrets) {
                    { it }
                } else {
                    BackupSecurity::redactIncidentalSecrets
                }
                BackupTargetDto(
                    id = entity.id,
                    name = incidental(entity.name),
                    type = entity.type.name,
                    endpoint = if (includeSecrets) entity.endpoint
                    else BackupSecurity.stripUrlSecrets(entity.endpoint),
                    basePath = incidental(entity.basePath),
                    username = incidental(entity.username),
                    password = if (includeSecrets) decryptOrBlank(entity.password) else "",
                    accessKey = if (includeSecrets) decryptOrBlank(entity.accessKey) else "",
                    secretKey = if (includeSecrets) decryptOrBlank(entity.secretKey) else "",
                    bucket = incidental(entity.bucket),
                    region = incidental(entity.region),
                    pathStyle = entity.pathStyle,
                    createdAt = entity.createdAt
                )
            }
        }.getOrDefault(emptyList())
    } else emptyList()

    val imBridge = if (options.imBridge) {
        runCatching {
            val prefs = context.getSharedPreferences("im_bridge_prefs", Context.MODE_PRIVATE)
            val all = prefs.all
            val configJson = all["config"] as? String ?: ""
            val bindingsJson = all["bindings"] as? String ?: ""
            val secrets = if (includeSecrets) {
                all.entries
                    .filter { (key, value) ->
                        value is String && IM_SECRET_PREFIXES.any { key.startsWith(it) }
                    }
                    .mapNotNull { (key, value) ->
                        val plain = runCatching {
                            KeystoreCipher.decryptString(value as String)
                        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        key to plain
                    }.toMap()
            } else emptyMap()
            // 不含密钥时 config/bindings 内嵌凭据（externalId 的
            // Webhook URL key、凭据类键值）先剥离再带出，畸形
            // JSON fail-closed 丢弃该段内容而非原样导出。
            val safeConfig = if (includeSecrets) configJson
            else BackupSecurity.stripImBridgeJsonSecrets(configJson)
            val safeBindings = if (includeSecrets) bindingsJson
            else BackupSecurity.stripImBridgeJsonSecrets(bindingsJson)
            if (safeConfig.isBlank() && safeBindings.isBlank() && secrets.isEmpty()) null
            else ImBridgeDto(safeConfig, safeBindings, secrets)
        }.getOrNull()
    } else null

    val sshHostKeys = if (options.sshKeys) {
        runCatching {
            val prefs = context.getSharedPreferences("ssh_host_keys", Context.MODE_PRIVATE)
            prefs.all.entries.mapNotNull { (key, value) ->
                (value as? String)?.takeIf { it.isNotBlank() }?.let { key to it }
            }.toMap()
        }.getOrDefault(emptyMap())
    } else emptyMap()

    val sshLoginKeys = if (options.sshKeys) {
        runCatching {
            val prefs = context.getSharedPreferences("ssh_login_keys", Context.MODE_PRIVATE)
            prefs.all.keys.filter { it.endsWith("_name") }.mapNotNull { raw ->
                val id = raw.removeSuffix("_name").removePrefix("key_")
                val name = prefs.getString(raw, null) ?: return@mapNotNull null
                val path = prefs.getString("key_${id}_path", null) ?: return@mapNotNull null
                val fileName = if (includeSecrets && path.isNotBlank() && File(path).isFile) {
                    File(path).name
                } else ""
                SshLoginKeyDto(
                    id = id,
                    name = name,
                    fingerprint = prefs.getString("key_${id}_fingerprint", null),
                    passphrase = if (includeSecrets) {
                        prefs.getString("key_${id}_passphrase", null)
                            ?.let { runCatching { KeystoreCipher.decryptString(it) }.getOrNull() }
                            ?.takeIf { it.isNotBlank() }
                    } else null,
                    fileName = fileName
                )
            }
        }.getOrDefault(emptyList())
    } else emptyList()

    val autoBackup = if (options.backupSettings) {
        runCatchingNonFatal {
            val repo = autoBackupSettingsRepository ?: return@runCatchingNonFatal null
            val settings = repo.settings.first()
            AutoBackupDto(
                frequency = settings.frequency.name,
                keepCount = settings.keepCount,
                password = if (includeSecrets) {
                    runCatching { repo.loadPassword() }.getOrNull()
                        ?.let { String(it) }?.takeIf { it.isNotBlank() }
                } else null
            )
        }.getOrNull()
    } else null

    val fontName = if (options.appearanceAssets) {
        runCatching { fontSettingsRepository.snapshot().customFontName }.getOrNull()
    } else null

    return ExtraSectionsMeta(
        navBarStyle = navBarStyle,
        extraGeneralSettings = extraGeneral,
        backupTargets = targets,
        imBridge = imBridge,
        sshHostKeys = sshHostKeys,
        sshLoginKeys = sshLoginKeys,
        autoBackup = autoBackup,
        includesGroupChat = options.groupChat &&
            File(context.filesDir, "group_chat/state.json").isFile,
        includesAppearanceAssets = options.appearanceAssets,
        includesSessionAttachments = options.sessionAttachments,
        customFontName = fontName
    )
}

private fun decryptOrBlank(stored: String): String =
    if (stored.isBlank()) "" else
        runCatching { KeystoreCipher.decryptString(stored) }.getOrDefault("")

/** 写新增段的文件本体（群聊/外观素材/SSH 私钥/会话附件）。 */
internal suspend fun BackupManagerImpl.writeExtraSectionEntries(
    tar: TarArchiveOutputStream,
    options: BackupOptions,
    includeSecrets: Boolean,
    plaintextExport: Boolean
) {
    if (options.groupChat) {
        val root = File(context.filesDir, "group_chat")
        if (root.isDirectory) {
            root.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }.filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.forEach { file ->
                val relative = file.relativeTo(root).path.replace(File.separatorChar, '/')
                writeLocalFileEntry(
                    tar, BackupManagerImpl.GROUPCHAT_PREFIX + relative, file,
                    plaintextExport
                )
            }
        }
    }
    if (options.appearanceAssets) {
        val backgroundPath = runCatchingNonFatal {
            backgroundSettingsRepository.imagePathFlow.first()
        }.getOrNull()
        backgroundPath?.let { path ->
            val file = File(path)
            if (file.isFile) {
                val ext = file.extension.lowercase().takeIf { it in setOf("jpg", "jpeg", "png", "webp") }
                    ?: "jpg"
                writeLocalFileEntry(
                    tar, BackupManagerImpl.APPEARANCE_PREFIX + "background.$ext", file,
                    plaintextExport
                )
            }
        }
        val fontPath = runCatching { fontSettingsRepository.snapshot().customFontPath }
            .getOrNull()
        fontPath?.let { path ->
            val file = File(path)
            if (file.isFile) {
                val ext = file.extension.lowercase().takeIf { it in setOf("ttf", "otf", "ttc") }
                    ?: "ttf"
                writeLocalFileEntry(
                    tar, BackupManagerImpl.APPEARANCE_PREFIX + "font.$ext", file,
                    plaintextExport
                )
            }
        }
    }
    if (options.sshKeys && includeSecrets) {
        val dir = File(context.filesDir, "ssh_keys")
        if (dir.isDirectory) {
            dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                // 私钥本体只进加密备份（includeSecrets 已保证有口令）。
                writeLocalFileEntry(
                    tar, BackupManagerImpl.SSHKEYS_PREFIX + file.name, file,
                    plaintextExport = false
                )
            }
        }
    }
    if (options.sessionAttachments) {
        // 本地工作区的附件本体；SSH 工作区的附件随工作区文件导出覆盖。
        val workspaces = runCatching { workspaceRepository.workspaces.value }
            .getOrDefault(emptyList())
        workspaces.filter { it.type == com.hulicode.core.workspace.model.WorkspaceType.INTERNAL }
            .forEach { workspace ->
                val dir = File(workspace.path, ".hulicode/attachments")
                if (!dir.isDirectory) return@forEach
                dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                    writeLocalFileEntry(
                        tar,
                        BackupManagerImpl.ATTACHMENTS_PREFIX +
                            "${workspace.name}/${file.name}",
                        file, plaintextExport
                    )
                }
            }
    }
}

private fun BackupManagerImpl.writeLocalFileEntry(
    tar: TarArchiveOutputStream,
    name: String,
    file: File,
    plaintextExport: Boolean
) {
    val entry = org.apache.commons.compress.archivers.tar.TarArchiveEntry(name).apply {
        size = file.length()
        modTime = Date(file.lastModified())
    }
    tar.putArchiveEntry(entry)
    file.inputStream().buffered().use { input ->
        if (plaintextExport) {
            val scanner = PlaintextSecretScanner()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                scanner.feed(buffer, read)
                tar.write(buffer, 0, read)
            }
            if (scanner.found) {
                throw IllegalStateException("plaintext_secret_in_backup_section")
            }
        } else {
            input.copyTo(tar)
        }
    }
    tar.closeArchiveEntry()
}

/** 还原新增段的元数据部分；返回各段条数。 */
internal suspend fun BackupManagerImpl.restoreExtraSectionsMeta(
    meta: com.hulicode.feature.backup.domain.BackupMetadata,
    selected: Set<com.hulicode.feature.backup.domain.RestoreCategory>?,
    conflictPolicy: com.hulicode.feature.backup.domain.ConflictPolicy
): ExtraRestoreCounts {
    var targets = 0
    var sshKeys = 0
    var imAccounts = 0
    var backupSettings = 0
    var failures = 0

    fun wanted(category: com.hulicode.feature.backup.domain.RestoreCategory) =
        selected == null || category in selected

    if (wanted(com.hulicode.feature.backup.domain.RestoreCategory.APP_SETTINGS) &&
        conflictPolicy != com.hulicode.feature.backup.domain.ConflictPolicy.MERGE
    ) {
        meta.navBarStyle?.let { name ->
            runCatching {
                val style = com.hulicode.feature.settings.domain.model.NavBarStyle
                    .entries.firstOrNull { it.name == name } ?: return@runCatching
                navBarStyleRepository?.setStyle(style)
            }.onFailure { failures++ }
        }
        meta.extraGeneralSettings?.let { extra ->
            runCatching {
                val g = generalSettingsRepository
                extra.runMessageDeliveryMode?.let { g.restoreRunMessageDeliveryMode(it) }
                g.restoreGoalProMode(extra.goalProMode)
                if (extra.goalMaxTurns > 0) g.setGoalMaxTurns(extra.goalMaxTurns)
                if (extra.goalMaxTokens > 0) g.setGoalMaxTokens(extra.goalMaxTokens)
                // maxIterationsPerRun 已随单轮迭代上限移除：旧备份中的该字段忽略。
                if (extra.subagentMaxRunning > 0) {
                    g.setSubagentMaxRunning(extra.subagentMaxRunning)
                }
                g.setAutoExpandReasoning(extra.autoExpandReasoning)
                g.setAutoCollapseReasoningDone(extra.autoCollapseReasoningDone)
                g.setSuperIslandEnabled(extra.superIslandEnabled)
                g.setFloatingWindowEnabled(extra.floatingWindowEnabled)
                g.setFloatingWindowSizeDp(extra.floatingWindowSizeDp)
                g.setFloatingWindowOpacityPercent(extra.floatingWindowOpacityPercent)
                g.setFloatingWindowOnlyInBackground(extra.floatingWindowOnlyInBackground)
                g.setFloatingWindowEdgeDock(extra.floatingWindowEdgeDock)
                g.setFloatingWindowShowText(extra.floatingWindowShowText)
                g.setFloatingWindowShowStatusDot(extra.floatingWindowShowStatusDot)
                g.setFloatingWindowShowContextInfo(extra.floatingWindowShowContextInfo)
                g.setFloatingWindowShowSshInfo(extra.floatingWindowShowSshInfo)
                g.setFloatingWindowShowRemoteStatsInfo(extra.floatingWindowShowRemoteStatsInfo)
            }.onFailure { failures++ }
        }
    }

    if (wanted(com.hulicode.feature.backup.domain.RestoreCategory.BACKUP_TARGETS) &&
        meta.backupTargets.isNotEmpty()
    ) {
        val dao = backupTargetDao
        if (dao == null) {
            failures += meta.backupTargets.size
        } else {
            val existing = runCatchingNonFatal { dao.getAll().first() }.getOrDefault(emptyList())
                .associateBy { it.id }
            // 同 id 重复条目只认第一条：第二条不得借 MERGE 的既有检查
            // （按还原前快照判定）覆盖第一条刚写入的目标与密钥。
            meta.backupTargets.distinctBy { it.id }.forEach { dto ->
                if (conflictPolicy ==
                    com.hulicode.feature.backup.domain.ConflictPolicy.MERGE &&
                    dto.id in existing
                ) return@forEach
                runCatching {
                    val old = existing[dto.id]
                    dao.upsert(
                        BackupTargetEntity(
                            id = dto.id,
                            name = dto.name,
                            type = com.hulicode.feature.backup.domain.remote.BackupTargetType.entries.firstOrNull { it.name == dto.type } ?: com.hulicode.feature.backup.domain.remote.BackupTargetType.WEBDAV,
                            endpoint = dto.endpoint,
                            basePath = dto.basePath,
                            username = dto.username,
                            // 未含密钥导出时保留本地已有密文，不抹掉。
                            password = encryptOrKeep(dto.password, old?.password),
                            accessKey = encryptOrKeep(dto.accessKey, old?.accessKey),
                            secretKey = encryptOrKeep(dto.secretKey, old?.secretKey),
                            bucket = dto.bucket,
                            region = dto.region,
                            pathStyle = dto.pathStyle,
                            createdAt = dto.createdAt
                        )
                    )
                    targets++
                }.onFailure { failures++ }
            }
        }
    }

    if (wanted(com.hulicode.feature.backup.domain.RestoreCategory.SSH_KEYS)) {
        if (meta.sshHostKeys.isNotEmpty()) {
            runCatching {
                val prefs = context.getSharedPreferences("ssh_host_keys", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                meta.sshHostKeys.forEach { (key, value) ->
                    if (conflictPolicy ==
                        com.hulicode.feature.backup.domain.ConflictPolicy.MERGE &&
                        prefs.contains(key)
                    ) return@forEach
                    editor.putString(key, value)
                    sshKeys++
                }
                editor.apply()
            }.onFailure { failures++ }
        }
        if (meta.sshLoginKeys.isNotEmpty()) {
            runCatching {
                val prefs = context.getSharedPreferences("ssh_login_keys", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                val seenIds = mutableSetOf<String>()
                meta.sshLoginKeys.forEach { dto ->
                    // id/fileName 未校验时 ../../ 可把任意私有文件绑为私钥
                    // 路径、id 碰撞互相覆盖：只认安全形态，重复 id 跳过。
                    if (!SSH_KEY_ID_REGEX.matches(dto.id) || !seenIds.add(dto.id)) {
                        failures++
                        return@forEach
                    }
                    if (dto.fileName.isNotBlank() &&
                        !SSH_KEY_FILE_REGEX.matches(dto.fileName)
                    ) {
                        failures++
                        return@forEach
                    }
                    val exists = prefs.contains("key_${dto.id}_name")
                    if (conflictPolicy ==
                        com.hulicode.feature.backup.domain.ConflictPolicy.MERGE && exists
                    ) return@forEach
                    val sshDir = File(context.filesDir, "ssh_keys")
                    val keyFile = if (dto.fileName.isNotBlank()) {
                        File(sshDir, dto.fileName).takeIf {
                            it.canonicalFile.parentFile == sshDir.canonicalFile
                        }
                    } else null
                    val path = keyFile?.takeIf { it.isFile }?.absolutePath
                        ?: prefs.getString("key_${dto.id}_path", null)
                            ?.takeIf { it.isNotBlank() && File(it).isFile }
                        ?: return@forEach // 私钥本体不在备份且本地没有：跳过不留断链索引
                    editor.putString("key_${dto.id}_name", dto.name)
                    editor.putString("key_${dto.id}_path", path)
                    if (dto.fingerprint != null) {
                        editor.putString("key_${dto.id}_fingerprint", dto.fingerprint)
                    }
                    dto.passphrase?.takeIf { it.isNotBlank() }?.let {
                        editor.putString(
                            "key_${dto.id}_passphrase", KeystoreCipher.encryptString(it)
                        )
                    }
                    sshKeys++
                }
                editor.apply()
            }.onFailure { failures++ }
        }
    }

    if (wanted(com.hulicode.feature.backup.domain.RestoreCategory.IM_BRIDGE)) {
        meta.imBridge?.let { dto ->
            runCatching {
                val prefs = context.getSharedPreferences("im_bridge_prefs", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                // MERGE 只补充缺失：已有 config/bindings/秘密逐键保留，
                // 不被备份覆盖（此前 IM 段无视 conflictPolicy 全量覆盖）。
                val merge = conflictPolicy ==
                    com.hulicode.feature.backup.domain.ConflictPolicy.MERGE
                if (!merge) {
                    // OVERWRITE 整段替换：旧 secrets/owner/allowList/bindings
                    // 不得与新 config 组合生效（旧凭据+新管理权限）。备份
                    // 未带 secrets 时旧秘密一并清除，账号还原后本就禁用，
                    // 用户重新填凭据再启用。
                    prefs.all.keys
                        .filter { key -> IM_SECRET_PREFIXES.any { key.startsWith(it) } }
                        .forEach { editor.remove(it) }
                    if (dto.configJson.isBlank()) editor.remove("config")
                    if (dto.bindingsJson.isBlank()) editor.remove("bindings")
                }
                if (dto.configJson.isNotBlank() &&
                    !(merge && prefs.contains("config"))
                ) {
                    // 还原后账号一律禁用：避免与原设备同时在线抢登录，
                    // 用户在 IM 桥接页逐个启用。禁用处理失败（畸形
                    // JSON）fail-closed 跳过并计失败，不原样写入。
                    val disabled = disableImAccounts(dto.configJson)
                    if (disabled == null) {
                        failures++
                    } else {
                        editor.putString("config", disabled)
                        imAccounts = countImAccounts(disabled)
                    }
                }
                if (dto.bindingsJson.isNotBlank() &&
                    !(merge && prefs.contains("bindings"))
                ) {
                    editor.putString("bindings", dto.bindingsJson)
                }
                dto.secrets.forEach { (key, value) ->
                    if (IM_SECRET_PREFIXES.any { key.startsWith(it) } && value.isNotBlank() &&
                        !(merge && prefs.contains(key))
                    ) {
                        editor.putString(key, KeystoreCipher.encryptString(value))
                    }
                }
                editor.apply()
            }.onFailure { failures++ }
        }
    }

    // 自动备份设置是单例且含备份口令：MERGE 时整段跳过保留本地，
    // 不让备份里的口令/频率覆盖本地（此前无视 conflictPolicy，
    // MERGE 也全量覆盖并写入备份口令）。
    if (wanted(com.hulicode.feature.backup.domain.RestoreCategory.BACKUP_SETTINGS) &&
        conflictPolicy != com.hulicode.feature.backup.domain.ConflictPolicy.MERGE
    ) {
        meta.autoBackup?.let { dto ->
            runCatchingNonFatal {
                val repo = autoBackupSettingsRepository ?: return@runCatchingNonFatal
                val current = repo.settings.first()
                repo.save(
                    current.copy(
                        // 目录授权跨设备无效：还原后先关闭，等用户重新选目录再启用。
                        enabled = false,
                        frequency = AutoBackupFrequency.entries
                            .firstOrNull { it.name == dto.frequency }
                            ?: AutoBackupFrequency.DAILY,
                        keepCount = dto.keepCount.coerceIn(1, 30),
                        directoryUri = null,
                        plaintextAcknowledged = false
                    )
                )
                dto.password?.takeIf { it.isNotBlank() }?.let {
                    runCatching { repo.savePassword(it.toCharArray()) }
                }
                backupSettings = 1
            }.onFailure { failures++ }
        }
    }

    return ExtraRestoreCounts(targets, sshKeys, imAccounts, backupSettings, failures)
}

internal data class ExtraRestoreCounts(
    val backupTargets: Int = 0,
    val sshKeys: Int = 0,
    val imBridgeAccounts: Int = 0,
    val backupSettings: Int = 0,
    val failures: Int = 0
)

private fun encryptOrKeep(plain: String, existingCipher: String?): String = when {
    plain.isNotBlank() -> KeystoreCipher.encryptString(plain)
    !existingCipher.isNullOrBlank() -> existingCipher
    else -> ""
}

/**
 * 把 IM 桥接账号一律禁用后返回新 config；解析失败/结构异常返回 null。
 * 此前 fail-open：畸形 JSON 原样还原，账号可能带着 enabled=true 直接
 * 上线与原设备抢登录。调用方拿到 null 必须跳过写入并计失败。
 */
private fun disableImAccounts(configJson: String): String? = runCatching {
    val root = org.json.JSONObject(configJson)
    val accounts = root.optJSONArray("accounts") ?: return@runCatching null
    for (i in 0 until accounts.length()) {
        val account = accounts.optJSONObject(i) ?: return@runCatching null
        account.put("enabled", false)
    }
    root.toString()
}.getOrNull()

private fun countImAccounts(configJson: String): Int = runCatching {
    org.json.JSONObject(configJson).optJSONArray("accounts")?.length() ?: 0
}.getOrDefault(0)

/** 还原群聊/外观素材/SSH 私钥的单个 tar 条目（本地文件区段）。 */
internal fun BackupManagerImpl.restoreExtraFileEntry(
    entryName: String,
    content: ByteArray,
    conflictPolicy: com.hulicode.feature.backup.domain.ConflictPolicy =
        com.hulicode.feature.backup.domain.ConflictPolicy.OVERWRITE
): TarEntryRestoreOutcome {
    // 与其它恢复段一致：先定基目录+相对路径，再经 safeRestoreTarget
    // 做穿越与符号链接组件检查；此前直接 File(...).writeBytes 会跟随
    // 预埋符号链接把群聊/字体/SSH 私钥写到目录外。
    val (baseDir, relative) = when {
        entryName.startsWith(BackupManagerImpl.GROUPCHAT_PREFIX) -> {
            val rel = entryName.removePrefix(BackupManagerImpl.GROUPCHAT_PREFIX)
            if (!isSafeRelativePath(rel)) return TarEntryRestoreOutcome.FAILED
            File(context.filesDir, "group_chat") to rel
        }
        entryName.startsWith(BackupManagerImpl.APPEARANCE_PREFIX) -> {
            val name = entryName.removePrefix(BackupManagerImpl.APPEARANCE_PREFIX)
            when {
                name.startsWith("background.") -> {
                    val ext = name.substringAfterLast('.').lowercase()
                    if (ext !in setOf("jpg", "jpeg", "png", "webp")) return TarEntryRestoreOutcome.FAILED
                    File(context.filesDir, "backgrounds") to
                        "bg_${System.currentTimeMillis()}.$ext"
                }
                name.startsWith("font.") -> {
                    val ext = name.substringAfterLast('.').lowercase()
                    if (ext !in setOf("ttf", "otf", "ttc")) return TarEntryRestoreOutcome.FAILED
                    File(context.filesDir, "fonts") to "custom.$ext"
                }
                else -> return TarEntryRestoreOutcome.FAILED
            }
        }
        entryName.startsWith(BackupManagerImpl.SSHKEYS_PREFIX) -> {
            val name = entryName.removePrefix(BackupManagerImpl.SSHKEYS_PREFIX)
            if (name.isBlank() || name.contains('/') || name.contains('\\') ||
                name == "." || name == ".."
            ) return TarEntryRestoreOutcome.FAILED
            File(context.filesDir, "ssh_keys") to name
        }
        else -> return TarEntryRestoreOutcome.FAILED
    }
    baseDir.mkdirs()
    val target = safeRestoreTarget(baseDir, relative) ?: return TarEntryRestoreOutcome.FAILED
    // MERGE 只补充缺失：已有群聊状态/SSH 私钥不被备份覆盖（此前本段
    // 无视 conflictPolicy，MERGE 也直接覆盖私钥与群聊文件）；背景图
    // 目标名带时间戳恒为新文件，改按「已有背景素材/本轮已还原背景」
    // 判定，字体按任一扩展名的既有 custom 字体判定。
    if (conflictPolicy ==
        com.hulicode.feature.backup.domain.ConflictPolicy.MERGE
    ) {
        val existing = when {
            entryName.startsWith(BackupManagerImpl.APPEARANCE_PREFIX + "background.") ->
                pendingRestoredBackground != null ||
                    baseDir.listFiles()?.any {
                        it.isFile && it.name.startsWith("bg_")
                    } == true
            entryName.startsWith(BackupManagerImpl.APPEARANCE_PREFIX + "font.") ->
                listOf("ttf", "otf", "ttc").any { ext ->
                    val candidate = File(baseDir, "custom.$ext")
                    candidate.exists() ||
                        java.nio.file.Files.isSymbolicLink(candidate.toPath())
                }
            else -> target.exists() ||
                java.nio.file.Files.isSymbolicLink(target.toPath())
        }
        if (existing) return TarEntryRestoreOutcome.SKIPPED
    }
    target.parentFile?.mkdirs()
    // mkdirs 后复查：父链任一组件是符号链接一律拒绝（与工作区段一致）。
    if (SecureFileIo.hasSymlinkComponent(baseDir.absoluteFile, target)) return TarEntryRestoreOutcome.FAILED
    // 先写同目录随机临时文件再 rename，rename 不跟随目标链接。
    val parent = target.parentFile ?: return TarEntryRestoreOutcome.FAILED
    val tmp = runCatching {
        File.createTempFile(".hulicode-restore-", ".tmp", parent)
    }.getOrNull() ?: return TarEntryRestoreOutcome.FAILED
    try {
        tmp.writeBytes(content)
        try {
            java.nio.file.Files.move(
                tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                target.delete()
            }
            if (!tmp.renameTo(target)) return TarEntryRestoreOutcome.FAILED
        }
    } catch (e: Exception) {
        return TarEntryRestoreOutcome.FAILED
    } finally {
        if (tmp.exists()) runCatching { tmp.delete() }
    }
    when {
        entryName.startsWith(BackupManagerImpl.APPEARANCE_PREFIX + "background.") -> {
            // 路径登记在 restoreMeta 阶段做（需挂起调用），这里先记下待登记文件。
            pendingRestoredBackground = target
        }
        entryName.startsWith(BackupManagerImpl.SSHKEYS_PREFIX) -> {
            runCatching { target.setReadable(false, false) }
            runCatching { target.setReadable(true, true) }
            runCatching { target.setWritable(false, false) }
            runCatching { target.setWritable(true, true) }
        }
        entryName == BackupManagerImpl.GROUPCHAT_PREFIX + "state.json" ||
            (entryName.startsWith(BackupManagerImpl.GROUPCHAT_PREFIX + "messages/") &&
                entryName.endsWith(".jsonl")) -> {
            rewriteGroupChatAvatarPaths(target)
        }
    }
    return TarEntryRestoreOutcome.RESTORED
}

/**
 * 群聊头像绝对路径重写到本机 filesDir（state.json 与 messages 下 jsonl）。
 * 此前只匹配 avatarImagePath 且值须含 /group_chat/：senderAvatarImagePath、
 * 不含该段的任意绝对/相对路径、JSON 转义形态（\u002e\u002e\u002f 等，
 * 解析后才是 ../）都原样保留，头像加载可逃逸到目录外任意图片。
 * 现覆盖两个字段的全部字符串值：先解 JSON 转义，再只保留
 * /group_chat/ 之后相对段 canonical 落在本机 group_chat 内的，
 * 其余一律清空；输出做 JSON 转义，不破坏文件结构。
 */
private fun BackupManagerImpl.rewriteGroupChatAvatarPaths(stateFile: File) {
    runCatching {
        val text = stateFile.readText()
        val base = File(context.filesDir, "group_chat").canonicalFile
        val rewritten = rewriteGroupChatAvatarPathsInText(text, base)
        if (rewritten != text) stateFile.writeText(rewritten)
    }.onFailure { FileLogger.w(BackupManagerImpl.TAG, "群聊头像路径重写失败: ${it.message}") }
}

internal fun rewriteGroupChatAvatarPathsInText(text: String, base: File): String {
    val canonicalBase = runCatching { base.canonicalFile }.getOrNull() ?: return text
    return Regex("\"((?:sender)?[Aa]vatarImagePath)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        .replace(text) { match ->
            val key = match.groupValues[1]
            val decoded = decodeJsonStringEscapes(match.groupValues[2])
            val local = decoded
                .takeIf { it.isNotBlank() && !it.contains('\\') }
                ?.let { value ->
                    val marker = "/group_chat/"
                    val index = value.lastIndexOf(marker)
                    if (index < 0) {
                        null
                    } else {
                        val relative = value.substring(index + marker.length)
                        runCatching { File(canonicalBase, relative).canonicalFile }
                            .getOrNull()
                            ?.takeIf {
                                it.path.startsWith(canonicalBase.path + File.separator)
                            }
                    }
                }
            if (local == null) {
                "\"$key\":\"\""
            } else {
                val escaped = local.path
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                "\"$key\":\"$escaped\""
            }
        }
}

/** 解 JSON 字符串转义（\uXXXX、\/、\\、\" 等），供路径校验看解析后的真实值。 */
internal fun decodeJsonStringEscapes(raw: String): String {
    if (!raw.contains('\\')) return raw
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c != '\\' || i + 1 >= raw.length) {
            out.append(c)
            i++
            continue
        }
        when (val esc = raw[i + 1]) {
            'u' -> {
                val hex = raw.substring(i + 2, minOf(i + 6, raw.length))
                val code = hex.toIntOrNull(16)
                if (code != null && hex.length == 4) {
                    out.append(code.toChar())
                    i += 6
                } else {
                    out.append(esc)
                    i += 2
                }
            }
            'n' -> { out.append('\n'); i += 2 }
            'r' -> { out.append('\r'); i += 2 }
            't' -> { out.append('\t'); i += 2 }
            'b' -> { out.append('\b'); i += 2 }
            'f' -> { out.append('\u000C'); i += 2 }
            else -> { out.append(esc); i += 2 }
        }
    }
    return out.toString()
}

internal fun isSafeRelativePath(relative: String): Boolean {
    if (relative.isBlank() || relative.startsWith("/") || relative.contains('\\')) return false
    return relative.split('/').none { it == ".." || it.isBlank() }
}
