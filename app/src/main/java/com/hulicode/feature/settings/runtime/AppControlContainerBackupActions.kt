package com.hulicode.feature.settings.runtime

import com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
import com.hulicode.feature.agent.domain.tool.ToolResult
import com.hulicode.feature.backup.data.AutoBackupSettingsRepository
import com.hulicode.feature.backup.data.BackupTargetRepository
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.remote.BackupTarget
import com.hulicode.feature.backup.domain.remote.BackupTargetType
import com.hulicode.feature.execution.data.ContainerSettingsRepository
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.ContainerProfileSafety
import com.hulicode.feature.execution.domain.ContainerRuntime
import com.hulicode.feature.execution.domain.DEFAULT_REMOTE_WORKSPACE_ROOT
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.execution.domain.RootfsSource
import com.hulicode.feature.workspace.domain.model.RemoteConnection
import com.hulicode.feature.workspace.domain.model.RemoteProtocol
import com.hulicode.feature.workspace.domain.repository.RemoteRepository
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * appControl 的容器档案写动作与网络备份目标动作，与只读的
 * list_container_profiles（AppControlTool 内）配套。
 *
 * 边界（合理不做，技能文案同步说明）：
 * - 导入/下载 rootfs 镜像：新建本地档案需要选文件导入或下载镜像，
 *   这里只新建远程 SSH 档案、修改已有档案的配置（镜像来源不可改，
 *   与编辑页「模式创建后不可改」一致）。
 * - 删除档案只删档案记录，不删 rootfs 目录与镜像副本文件（与界面
 *   删除连带清理不同，强确认里明示）；当前激活档案拒绝删除，
 *   须先用 container.activeProfileId 切走（界面删除会连带切换
 *   执行后端并清理进程，这里不做这条链路）。默认档案被删时按
 *   界面行为改派到剩余第一个本地档案，没有则回退内置 id。
 * - 备份导出/恢复执行、SAF 目录授权、自动备份口令设置不在这里；
 *   自动备份开关等走 backup.auto* 设置键，状态并入
 *   list_backup_targets 只读返回。
 *
 * 脱敏口径与现有只读一致：env 只报键名、绑定/参数只报数量（结果），
 * 备份目标 endpoint 只报 scheme://host[:port]、basePath 只报是否
 * 已设置（同 backup.autoDirectoryUri 掩码）、用户名掩码、密钥只报
 * 是否已设置。强确认详情面向用户本人，可展示绑定/参数/端点路径
 * 的脱敏形式供核对，env 值与密钥永不展示。
 */
@Singleton
class AppControlContainerBackupActions @Inject constructor(
    private val containerSettings: ContainerSettingsRepository,
    private val backupTargetRepository: BackupTargetRepository,
    private val autoBackupSettings: AutoBackupSettingsRepository,
    // RemoteRepository 构造较重（同步引擎/文件存储等），只在校验
    // 远程 SSH 通道时才实例化。
    private val remoteRepository: dagger.Lazy<RemoteRepository>
) {

    // ── 备份目标只读 ──────────────────────────────────────────────

    suspend fun listBackupTargets(args: Map<String, JsonElement>): ToolResult {
        val targets = try {
            backupTargetRepository.targets.first()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return ToolResult.Error("读取备份目标失败（${e.javaClass.simpleName}）：密钥解密失败时列表不可读，请在备份页核对")
        }
        val auto = autoBackupSettings.settings.first()
        return ToolResult.Success(buildJsonObject {
            put("targets", buildJsonArray {
                targets.forEach { add(it.toListJson()) }
            })
            put("autoBackup", buildJsonObject {
                put("enabled", auto.enabled)
                put("frequency", auto.frequency.name)
                put("keepCount", auto.keepCount)
                put("directorySet", !auto.directoryUri.isNullOrBlank())
                put("lastBackupAt", auto.lastBackupAt)
                put("encrypted", auto.encrypted)
                put("plaintextAcknowledged", auto.plaintextAcknowledged)
            })
            put(
                "note",
                "备份导出/恢复执行、SAF 目录授权与自动备份口令设置不在 appControl 内，" +
                    "请在备份页操作；自动备份开关/周期/保留份数用 backup.auto* 设置键。"
            )
        })
    }

    // ── 容器档案写 ────────────────────────────────────────────────

    suspend fun saveContainerProfile(args: Map<String, JsonElement>): ToolResult {
        val plan = planSaveContainerProfile(args)
        val ready = plan as? ContainerSavePlan.Ready
            ?: return ToolResult.Error((plan as ContainerSavePlan.Invalid).reason)
        containerSettings.upsertCustomProfile(ready.profile)
        if (ready.setAsDefault) {
            containerSettings.setDefaultContainerId(ready.profile.id)
        }
        val saved = containerSettings.customProfilesFlow.first()
            .firstOrNull { it.id == ready.profile.id }
            ?: return ToolResult.Error("容器档案保存后回读失败：${ready.profile.id}（请 list_container_profiles 核对）")
        if (saved.name != ready.profile.name || saved.mode != ready.profile.mode ||
            saved.runtime != ready.profile.runtime ||
            saved.env.keys != ready.profile.env.keys ||
            saved.extraBindings != ready.profile.extraBindings ||
            saved.extraArgs != ready.profile.extraArgs
        ) {
            return ToolResult.Error("容器档案保存后回读不一致：${ready.profile.id}（请 list_container_profiles 核对）")
        }
        if (ready.setAsDefault &&
            containerSettings.defaultContainerIdFlow.first() != ready.profile.id
        ) {
            return ToolResult.Error("容器档案已保存，但设为默认容器回读不一致：${ready.profile.id}")
        }
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", ready.existing == null)
            put("profile", saved.toResultJson())
        })
    }

    suspend fun deleteContainerProfile(args: Map<String, JsonElement>): ToolResult {
        val plan = planDeleteContainerProfile(args)
        val ready = plan as? ContainerDeletePlan.Ready
            ?: return ToolResult.Error((plan as ContainerDeletePlan.Invalid).reason)
        containerSettings.deleteCustomProfile(ready.profile.id)
        if (ready.reassignDefaultTo != null) {
            containerSettings.setDefaultContainerId(ready.reassignDefaultTo)
        }
        val remaining = containerSettings.customProfilesFlow.first()
        if (remaining.any { it.id == ready.profile.id }) {
            return ToolResult.Error("容器档案删除后回读仍存在：${ready.profile.id}")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("id", ready.profile.id)
            put("name", ready.profile.name)
            put("wasDefault", ready.wasDefault)
            ready.reassignDefaultTo?.let { put("defaultReassignedTo", it) }
            put("rootfsFilesDeleted", false)
        })
    }

    // ── 备份目标写 ────────────────────────────────────────────────

    suspend fun saveBackupTarget(args: Map<String, JsonElement>): ToolResult {
        val plan = planSaveBackupTarget(args)
        val ready = plan as? BackupSavePlan.Ready
            ?: return ToolResult.Error((plan as BackupSavePlan.Invalid).reason)
        try {
            backupTargetRepository.save(ready.target)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return ToolResult.Error(
                when (e.message) {
                    "backup_webdav_https_required" ->
                        "WebDAV 目标必须使用 https（回环地址除外），未保存"
                    "backup_endpoint_invalid" ->
                        "备份目标端点或目录不合法，未保存"
                    else -> "保存备份目标失败（${e.javaClass.simpleName}），未保存"
                }
            )
        }
        val saved = try {
            backupTargetRepository.getTarget(ready.target.id)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        } ?: return ToolResult.Error("备份目标保存后回读失败：${ready.target.id}（请 list_backup_targets 核对）")
        if (saved.name != ready.target.name || saved.type != ready.target.type ||
            saved.endpoint != ready.target.endpoint ||
            saved.basePath != ready.target.basePath ||
            saved.bucket != ready.target.bucket ||
            saved.region != ready.target.region ||
            saved.pathStyle != ready.target.pathStyle ||
            saved.username != ready.target.username ||
            (ready.target.password.isNotBlank() && saved.password.isBlank()) ||
            (ready.target.accessKey.isNotBlank() && saved.accessKey.isBlank()) ||
            (ready.target.secretKey.isNotBlank() && saved.secretKey.isBlank()) ||
            (ready.target.sessionToken.isNotBlank() && saved.sessionToken.isBlank())
        ) {
            return ToolResult.Error("备份目标保存后回读不一致：${ready.target.id}（请 list_backup_targets 核对）")
        }
        return ToolResult.Success(buildJsonObject {
            put("saved", true)
            put("created", ready.existing == null)
            put("target", saved.toListJson())
        })
    }

    suspend fun deleteBackupTarget(args: Map<String, JsonElement>): ToolResult {
        val plan = planDeleteBackupTarget(args)
        val ready = plan as? BackupDeletePlan.Ready
            ?: return ToolResult.Error((plan as BackupDeletePlan.Invalid).reason)
        backupTargetRepository.delete(ready.target.id)
        if (backupTargetRepository.getTarget(ready.target.id) != null) {
            return ToolResult.Error("备份目标删除后回读仍存在：${ready.target.id}")
        }
        return ToolResult.Success(buildJsonObject {
            put("deleted", true)
            put("id", ready.target.id)
            put("name", ready.target.name)
            put("type", ready.target.type.name)
            put("remoteFilesDeleted", false)
        })
    }

    // ── 强确认详情 ────────────────────────────────────────────────

    /**
     * 写操作的强确认详情：每个写 action 返回非空（参数不合法时也
     * 明示执行将被拒绝，不降级为普通确认）；只读 action 返回 null。
     */
    suspend fun sensitiveDetail(action: String, args: Map<String, JsonElement>): String? =
        when (action.trim().lowercase()) {
            "save_container_profile" -> when (val plan = planSaveContainerProfile(args)) {
                is ContainerSavePlan.Invalid ->
                    "⚠ 保存容器档案参数不合法，执行将被拒绝：${plan.reason}"
                is ContainerSavePlan.Ready -> containerSaveDetail(plan)
            }
            "delete_container_profile" -> when (val plan = planDeleteContainerProfile(args)) {
                is ContainerDeletePlan.Invalid ->
                    "⚠ 删除容器档案参数不合法，执行将被拒绝：${plan.reason}"
                is ContainerDeletePlan.Ready -> containerDeleteDetail(plan)
            }
            "save_backup_target" -> when (val plan = planSaveBackupTarget(args)) {
                is BackupSavePlan.Invalid ->
                    "⚠ 保存备份目标参数不合法，执行将被拒绝：${plan.reason}"
                is BackupSavePlan.Ready -> backupSaveDetail(plan)
            }
            "delete_backup_target" -> when (val plan = planDeleteBackupTarget(args)) {
                is BackupDeletePlan.Invalid ->
                    "⚠ 删除备份目标参数不合法，执行将被拒绝：${plan.reason}"
                is BackupDeletePlan.Ready -> backupDeleteDetail(plan)
            }
            else -> null
        }

    private fun containerSaveDetail(plan: ContainerSavePlan.Ready): String {
        val old = plan.existing
        val new = plan.profile
        return buildString {
            append("⚠ ${if (old == null) "新建" else "修改"}容器档案")
            append("\n名称：${old?.name ?: "（新建）"} → ${new.name}")
            append("\nID：${new.id}${if (new.isBuiltin) "（内置）" else ""}")
            append("\n模式：${new.mode.name}")
            when (val source = new.rootfsSource) {
                is RootfsSource.RemoteSsh -> {
                    val oldSource = old?.rootfsSource as? RootfsSource.RemoteSsh
                    append(
                        "\nSSH 通道：${oldSource?.connectionId ?: "（新建）"} → ${source.connectionId}" +
                            (plan.connection?.let { "（${displaySafeValue(it.name, 80)}，${it.host}:${it.port}）" } ?: "")
                    )
                    append(
                        "\n远程工作区路径：${oldSource?.remoteWorkspacePath ?: "（新建）"}" +
                            " → ${source.remoteWorkspacePath}"
                    )
                }
                is RootfsSource.Asset ->
                    append("\n镜像来源：内置资产（不变，导入新镜像请在容器页操作）")
                is RootfsSource.LocalFile ->
                    append("\n镜像来源：已导入的本地镜像（不变，换镜像请在容器页重新导入）")
            }
            if (new.mode == ExecutionMode.LOCAL_PROOT) {
                append("\n运行时：${old?.runtime?.name ?: "-"} → ${new.runtime.name}")
                append("\nShell：${old?.shellPath ?: "（自动）"} → ${new.shellPath ?: "（自动）"}")
                append("\n额外绑定（${old?.extraBindings?.size ?: 0} → ${new.extraBindings.size} 项）")
                if (new.extraBindings.isNotEmpty()) {
                    append("：${new.extraBindings.take(8).joinToString("; ") { displaySafeValue(it, 120) }}")
                    if (new.extraBindings.size > 8) append(" …共 ${new.extraBindings.size} 项")
                }
                append("\n额外参数（${old?.extraArgs?.size ?: 0} → ${new.extraArgs.size} 项）")
                if (new.extraArgs.isNotEmpty()) {
                    append("：${new.extraArgs.take(8).joinToString(" ") { displaySafeValue(it, 120) }}")
                    if (new.extraArgs.size > 8) append(" …共 ${new.extraArgs.size} 项")
                }
            }
            append(
                "\nenv 键：${old?.env?.keys?.joinToString(",")?.ifBlank { "无" } ?: "无"}" +
                    " → ${new.env.keys.joinToString(",").ifBlank { "无" }}（值只写不回显，传 env 为全量替换）"
            )
            if (plan.setAsDefault) append("\n保存后设为默认容器（远程模式下本地服务的运行容器）。")
            if (plan.isActive) {
                append("\n注意：这是当前激活档案，改动影响后续命令与文件读写的去向/环境。")
            }
            append("\n确认后立即持久化生效；不导入/下载镜像，不删除任何 rootfs 文件。")
        }
    }

    private fun containerDeleteDetail(plan: ContainerDeletePlan.Ready): String {
        val profile = plan.profile
        return buildString {
            append("⚠ 删除容器档案 ${profile.name}（${profile.id}，${profile.mode.name}/${profile.runtime.name}")
            append("${if (profile.isBuiltin) "，内置" else ""}）")
            append("\nenv 键：${profile.env.keys.joinToString(",").ifBlank { "无" }}（随档案一并删除，值不展示）")
            append("\n额外绑定 ${profile.extraBindings.size} 项、额外参数 ${profile.extraArgs.size} 项随档案删除。")
            if (plan.wasDefault) {
                append("\n该档案是默认容器，删除后默认改派到：${plan.reassignDefaultTo}")
            }
            append(
                "\n只删档案记录：rootfs 目录与镜像副本文件不删除（与界面删除连带清理不同），" +
                    "需要释放空间请在容器页删除或重置。档案记录删除不可恢复。"
            )
            if (profile.isBuiltin) {
                append("\n内置档案删除后可在容器页空态恢复。")
            }
        }
    }

    private fun backupSaveDetail(plan: BackupSavePlan.Ready): String {
        val old = plan.existing
        val new = plan.target
        fun secretLine(label: String, oldValue: String?, newValue: String, provided: Boolean): String =
            "\n$label：${if (oldValue.isNullOrBlank()) "（未设置）" else "••••（已设置）"} → " +
                when {
                    provided && newValue.isNotBlank() -> "••••（新密钥）"
                    oldValue.isNullOrBlank() -> "（未设置）"
                    else -> "••••（不改）"
                }
        return buildString {
            append("⚠ ${if (old == null) "新建" else "修改"}网络备份目标")
            append("\n名称：${old?.name ?: "（新建）"} → ${new.name}")
            append("\nID：${new.id}")
            append("\n类型：${old?.type?.name ?: "-"} → ${new.type.name}")
            append(
                "\n端点：${old?.endpoint?.let { displaySafeValue(it) } ?: "（新建）"}" +
                    " → ${displaySafeValue(new.endpoint)}"
            )
            append(
                "\n目录/前缀：${old?.basePath?.ifBlank { "（根）" } ?: "（新建）"}" +
                    " → ${new.basePath.ifBlank { "（根）" }}"
            )
            if (new.type == BackupTargetType.WEBDAV) {
                append("\n用户名：${maskAccountName(old?.username.orEmpty())} → ${maskAccountName(new.username)}")
                append(secretLine("密码", old?.password, new.password, plan.providedSecrets.contains("password")))
            } else {
                append("\nBucket：${old?.bucket?.ifBlank { "（未设置）" } ?: "（新建）"} → ${new.bucket}")
                append("\nRegion：${old?.region?.ifBlank { "（未设置）" } ?: "（新建）"} → ${new.region.ifBlank { "（未设置）" }}")
                append("\n路径风格：${old?.pathStyle ?: "-"} → ${new.pathStyle}")
                append(secretLine("AccessKey", old?.accessKey, new.accessKey, plan.providedSecrets.contains("accessKey")))
                append(secretLine("SecretKey", old?.secretKey, new.secretKey, plan.providedSecrets.contains("secretKey")))
                append(secretLine("SessionToken", old?.sessionToken, new.sessionToken, plan.providedSecrets.contains("sessionToken")))
            }
            append(
                "\n密钥只写不回显；不传或传空串保留现有密钥（清除密钥请删除目标后重建）。" +
                    "后续手动上传/恢复备份将与该端点通信。"
            )
        }
    }

    private fun backupDeleteDetail(plan: BackupDeletePlan.Ready): String {
        val target = plan.target
        return buildString {
            append("⚠ 删除网络备份目标 ${target.name}（${target.id}，${target.type.name}）")
            append("\n端点：${hostOnlyUrl(target.endpoint)}")
            if (target.type == BackupTargetType.S3) {
                append("\nBucket：${target.bucket}，Region：${target.region.ifBlank { "（未设置）" }}")
            }
            append(
                "\n只删本机保存的目标配置与其密钥，不删除远端已上传的备份文件；" +
                    "删除后需重新填写端点与密钥才能再用该目标，不可恢复。"
            )
        }
    }

    // ── 计划解析（执行与强确认共用，保证所见即所执行） ──────────

    private sealed interface ContainerSavePlan {
        data class Ready(
            val profile: ContainerProfile,
            val existing: ContainerProfile?,
            val setAsDefault: Boolean,
            val isActive: Boolean,
            val connection: RemoteConnection?
        ) : ContainerSavePlan

        data class Invalid(val reason: String) : ContainerSavePlan
    }

    private sealed interface ContainerDeletePlan {
        data class Ready(
            val profile: ContainerProfile,
            val wasDefault: Boolean,
            val reassignDefaultTo: String?
        ) : ContainerDeletePlan

        data class Invalid(val reason: String) : ContainerDeletePlan
    }

    private sealed interface BackupSavePlan {
        data class Ready(
            val target: BackupTarget,
            val existing: BackupTarget?,
            val providedSecrets: Set<String>
        ) : BackupSavePlan

        data class Invalid(val reason: String) : BackupSavePlan
    }

    private sealed interface BackupDeletePlan {
        data class Ready(val target: BackupTarget) : BackupDeletePlan
        data class Invalid(val reason: String) : BackupDeletePlan
    }

    private suspend fun planSaveContainerProfile(
        args: Map<String, JsonElement>
    ): ContainerSavePlan {
        fun invalid(reason: String) = ContainerSavePlan.Invalid(reason)
        val (config, configError) = parseConfig(args)
        if (configError != null) return invalid(configError)
        val obj = config ?: return invalid(
            "save_container_profile 需要 config JSON（新建远程 SSH 档案或修改已有档案；" +
                "新建本地档案需在容器页导入/下载镜像）"
        )
        unknownKeys(obj, CONTAINER_CONFIG_KEYS)?.let { return invalid(it) }
        val entityId = entityId(args, obj)
            ?: return invalid("entity_id 与 config.id 不一致或不合法")
        val profiles = containerSettings.customProfilesFlow.first()
        val existing = entityId?.let { id -> profiles.firstOrNull { it.id == id } }
        if (entityId != null && existing == null && !ContainerProfileSafety.isSafeProfileId(entityId)) {
            return invalid(
                "entity_id 不合法：须为 1-64 位字母/数字/下划线/连字符，且不能是内置档案 id" +
                    "（内置档案被删后请在容器页空态恢复）"
            )
        }

        val nameField = stringField(obj, "name", MAX_NAME_LENGTH)
        if (nameField is Field.Invalid) return invalid(nameField.reason)
        val name = (nameField as? Field.Value)?.value?.trim()
            ?: existing?.name
            ?: return invalid("config.name 必填（新建档案）")
        if (name.isBlank()) return invalid("config.name 不能为空")

        val modeField = stringField(obj, "mode", 32)
        if (modeField is Field.Invalid) return invalid(modeField.reason)
        val requestedMode = (modeField as? Field.Value)?.value?.trim()?.uppercase()
            ?.replace('-', '_')
            ?.let { raw ->
                ExecutionMode.entries.firstOrNull { it.name == raw }
                    ?: return invalid("config.mode 不合法：可选 LOCAL_PROOT/REMOTE_SSH")
            }
        val mode = requestedMode ?: existing?.mode ?: ExecutionMode.REMOTE_SSH
        if (existing != null && mode != existing.mode) {
            return invalid(
                "档案模式创建后不可改（${existing.mode.name} → ${mode.name}）；换模式请新建档案，旧档案再删除"
            )
        }
        if (existing == null && mode == ExecutionMode.LOCAL_PROOT) {
            return invalid(
                "新建本地档案需要导入或下载 rootfs 镜像，appControl 不做导入/下载；" +
                    "请在容器页添加本地镜像后再用 save_container_profile 修改其配置，" +
                    "或新建远程 SSH 档案（mode=REMOTE_SSH）"
            )
        }

        val setAsDefaultField = boolField(obj, "setAsDefault")
        if (setAsDefaultField is Field.Invalid) return invalid(setAsDefaultField.reason)
        val setAsDefault = (setAsDefaultField as? Field.Value)?.value ?: false
        if (setAsDefault && mode != ExecutionMode.LOCAL_PROOT) {
            return invalid("setAsDefault 只适用于本地档案（默认容器是本地服务的运行容器）")
        }

        val activeId = containerSettings.activeProfileIdFlow.first()
        val id = entityId ?: "custom-${System.currentTimeMillis()}"

        if (mode == ExecutionMode.REMOTE_SSH) {
            val localOnly = listOf("runtime", "shellPath", "extraBindings", "extraArgs", "env")
                .filter { obj.containsKey(it) }
            if (localOnly.isNotEmpty()) {
                return invalid(
                    "远程 SSH 档案不支持字段：${localOnly.joinToString(", ")}" +
                        "（与编辑页一致，远程档案只有名称/SSH 通道/远程工作区路径）"
                )
            }
            val connField = stringField(obj, "connectionId", 128)
            if (connField is Field.Invalid) return invalid(connField.reason)
            val oldSource = existing?.rootfsSource as? RootfsSource.RemoteSsh
            val connectionId = (connField as? Field.Value)?.value?.trim()
                ?: oldSource?.connectionId
                ?: return invalid("config.connectionId 必填（工作区已配置的 SSH/SFTP 通道 id）")
            if (connectionId.isBlank()) return invalid("config.connectionId 不能为空")
            val connection = try {
                remoteRepository.get().getConnections().first()
                    .firstOrNull { it.id == connectionId }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                return invalid("读取 SSH 通道列表失败（${e.javaClass.simpleName}），未保存")
            } ?: return invalid("SSH 通道不存在：$connectionId（请先在工作区配置 SSH/SFTP 连接）")
            if (connection.protocol != RemoteProtocol.SSH &&
                connection.protocol != RemoteProtocol.SFTP
            ) {
                return invalid("SSH 通道协议不适用：${connection.protocol.name}（只支持 SSH/SFTP 通道）")
            }
            val pathField = stringField(obj, "remoteWorkspacePath", MAX_PATH_LENGTH)
            if (pathField is Field.Invalid) return invalid(pathField.reason)
            val remotePath = (pathField as? Field.Value)?.value?.trim()?.takeIf { it.isNotBlank() }
                ?: oldSource?.remoteWorkspacePath
                ?: if (connection.host.contains("instabox", ignoreCase = true)) {
                    "/data/home/workspace"
                } else {
                    DEFAULT_REMOTE_WORKSPACE_ROOT
                }
            if (remotePath.any { it.isISOControl() }) {
                return invalid("config.remoteWorkspacePath 含控制字符")
            }
            val profile = ContainerProfile(
                id = id,
                name = name,
                rootfsSource = RootfsSource.RemoteSsh(connectionId, remotePath),
                shellPath = null,
                extraBindings = existing?.extraBindings ?: emptyList(),
                extraArgs = existing?.extraArgs ?: emptyList(),
                env = existing?.env ?: emptyMap(),
                isBuiltin = false,
                mode = ExecutionMode.REMOTE_SSH,
                runtime = existing?.runtime ?: ContainerRuntime.PROOT,
                createdAt = existing?.createdAt ?: 0L
            )
            return ContainerSavePlan.Ready(
                profile, existing, setAsDefault = false,
                isActive = existing?.id == activeId, connection = connection
            )
        }

        // 本地档案只改配置：镜像来源沿用现有，connectionId 等远程字段拒绝。
        val remoteOnly = listOf("connectionId", "remoteWorkspacePath")
            .filter { obj.containsKey(it) }
        if (remoteOnly.isNotEmpty()) {
            return invalid("本地档案不支持字段：${remoteOnly.joinToString(", ")}（换镜像来源请在容器页操作）")
        }
        val base = existing ?: return invalid("本地档案不存在，无法修改（先 list_container_profiles 确认）")

        val runtimeField = stringField(obj, "runtime", 32)
        if (runtimeField is Field.Invalid) return invalid(runtimeField.reason)
        val runtime = (runtimeField as? Field.Value)?.value?.trim()?.uppercase()
            ?.let { raw ->
                ContainerRuntime.entries.firstOrNull { it.name == raw }
                    ?: return invalid("config.runtime 不合法：可选 PROOT/TAWCROOT")
            } ?: base.runtime

        val shellPath: String? = when {
            !obj.containsKey("shellPath") -> base.shellPath
            obj["shellPath"] is JsonNull -> null
            else -> {
                val field = stringField(obj, "shellPath", MAX_PATH_LENGTH)
                if (field is Field.Invalid) return invalid(field.reason)
                val raw = (field as? Field.Value)?.value?.trim().orEmpty()
                when {
                    raw.isBlank() -> null
                    !SHELL_PATH_REGEX.matches(raw) -> return invalid(
                        "config.shellPath 不合法：须为 /bin、/usr/bin 或 /usr/local/bin 下的程序名" +
                            "（如 /bin/sh），传 null 或空串恢复自动选择"
                    )
                    else -> raw
                }
            }
        }

        val bindings = when (val field = stringListField(obj, "extraBindings")) {
            is Field.Invalid -> return invalid(field.reason)
            is Field.Value -> {
                val cleaned = field.value.map { it.trim() }.filter { it.isNotEmpty() }
                val safe = ContainerProfileSafety.sanitizeBindings(cleaned)
                if (safe.size != cleaned.size) {
                    return invalid(
                        "config.extraBindings 有 ${cleaned.size - safe.size} 项不安全被拒绝" +
                            "（绑定源只允许公共存储与系统只读目录，目标不得覆盖 /etc、/usr、" +
                            "/root/.hulicode 等系统/注入目录）"
                    )
                }
                safe
            }
            Field.Absent -> base.extraBindings
        }
        val extraArgs = when (val field = stringListField(obj, "extraArgs")) {
            is Field.Invalid -> return invalid(field.reason)
            is Field.Value -> {
                val cleaned = field.value.map { it.trim() }.filter { it.isNotEmpty() }
                val safe = ContainerProfileSafety.sanitizeExtraArgs(cleaned)
                if (safe != cleaned) {
                    return invalid(
                        "config.extraArgs 含不允许的参数被拒绝" +
                            "（只放行 --link2symlink/--kill-on-exit/-0/--root-id/--no-seccomp" +
                            " 及 -k/-w/-i/-b 带值参数，换根/指定宿主二进制等一律拒绝）"
                    )
                }
                safe
            }
            Field.Absent -> base.extraArgs
        }
        val env = when (val field = envField(obj)) {
            is Field.Invalid -> return invalid(field.reason)
            is Field.Value -> {
                val forbidden = field.value.keys
                    .filter { ContainerProfileSafety.isForbiddenEnvKey(it) }
                if (forbidden.isNotEmpty()) {
                    return invalid(
                        "config.env 含禁止的键：${forbidden.joinToString(", ")}" +
                            "（PATH/HOME/LD_* 等宿主关键变量不可由档案覆写）"
                    )
                }
                if (field.value.values.any { it in MASK_PLACEHOLDERS }) {
                    return invalid("config.env 值不能是掩码占位（只写不回显，传真实新值；不改 env 就不要传 env）")
                }
                field.value
            }
            Field.Absent -> base.env
        }

        val profile = base.copy(
            name = name,
            shellPath = shellPath,
            extraBindings = bindings,
            extraArgs = extraArgs,
            env = env,
            runtime = runtime
        )
        return ContainerSavePlan.Ready(
            profile, existing, setAsDefault,
            isActive = base.id == activeId, connection = null
        )
    }

    private suspend fun planDeleteContainerProfile(
        args: Map<String, JsonElement>
    ): ContainerDeletePlan {
        fun invalid(reason: String) = ContainerDeletePlan.Invalid(reason)
        val (config, configError) = parseConfig(args)
        if (configError != null) return invalid(configError)
        if (config != null) {
            unknownKeys(config, setOf("id"))?.let { return invalid(it) }
        }
        val id = entityId(args, config)
            ?: return invalid("delete_container_profile 需要 entity_id 且须与 config.id 一致（先 list_container_profiles 确认）")
        val profiles = containerSettings.customProfilesFlow.first()
        val profile = profiles.firstOrNull { it.id == id }
            ?: return invalid("容器档案不存在：$id（先 list_container_profiles 确认）")
        if (containerSettings.activeProfileIdFlow.first() == id) {
            return invalid(
                "不能删除当前激活的容器档案：${profile.name}（$id）。" +
                    "请先用 set_setting 把 container.activeProfileId 切到其他档案再删除"
            )
        }
        val wasDefault = containerSettings.defaultContainerIdFlow.first() == id
        val reassign = if (wasDefault) {
            profiles.firstOrNull {
                it.id != id && it.mode == ExecutionMode.LOCAL_PROOT
            }?.id ?: ContainerProfile.BUILTIN_ID
        } else {
            null
        }
        return ContainerDeletePlan.Ready(profile, wasDefault, reassign)
    }

    private suspend fun planSaveBackupTarget(args: Map<String, JsonElement>): BackupSavePlan {
        fun invalid(reason: String) = BackupSavePlan.Invalid(reason)
        val (config, configError) = parseConfig(args)
        if (configError != null) return invalid(configError)
        val obj = config ?: return invalid(
            "save_backup_target 需要 config JSON（name/type/endpoint 等，密钥只写不回显）"
        )
        unknownKeys(obj, BACKUP_CONFIG_KEYS)?.let { return invalid(it) }
        val entityId = entityId(args, obj)
            ?: return invalid("entity_id 与 config.id 不一致或不合法")
        if (entityId != null && (entityId.length > 128 || entityId.any { it.isISOControl() })) {
            return invalid("entity_id 不合法（<=128 字符且无控制字符）")
        }
        val existing = entityId?.let {
            try {
                backupTargetRepository.getTarget(it)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                return invalid("读取现有备份目标失败（${e.javaClass.simpleName}），未保存")
            }
        }

        fun text(key: String, maxLength: Int, fallback: String?): String? {
            return when (val field = stringField(obj, key, maxLength)) {
                is Field.Invalid -> throw PlanFieldException(field.reason)
                is Field.Value -> field.value.trim()
                Field.Absent -> fallback
            }
        }

        val providedSecrets = BACKUP_SECRET_KEYS.filter { obj.containsKey(it) }.toSet()
        val target = try {
            val name = text("name", MAX_NAME_LENGTH, existing?.name)
                ?: return invalid("config.name 必填（新建备份目标）")
            if (name.isBlank()) return invalid("config.name 不能为空")
            val typeRaw = text("type", 32, existing?.type?.name)
                ?: return invalid("config.type 必填：WEBDAV 或 S3")
            val type = BackupTargetType.entries
                .firstOrNull { it.name == typeRaw.uppercase() }
                ?: return invalid("config.type 不合法：可选 WEBDAV/S3")
            val endpoint = text("endpoint", MAX_ENDPOINT_LENGTH, existing?.endpoint)
                ?: return invalid("config.endpoint 必填")
            if (endpoint.isBlank()) return invalid("config.endpoint 不能为空")
            if (!BackupSecurity.isEndpointAllowed(
                    endpoint,
                    allowPrivateHttp = type == BackupTargetType.S3
                )
            ) {
                return invalid(
                    if (BackupSecurity.validateRemoteEndpoint(endpoint) == "https_required") {
                        "端点必须使用 https（WebDAV 仅回环可 http；S3 仅内网/回环 MinIO 可 http）"
                    } else {
                        "config.endpoint 不合法（须为 http(s) 地址，不带账号/查询串/片段）"
                    }
                )
            }
            val basePath = text("basePath", MAX_PATH_LENGTH, existing?.basePath) ?: ""
            if (!BackupSecurity.isValidRemoteBasePath(basePath)) {
                return invalid("config.basePath 不合法（不得含 ..、反斜杠或控制字符）")
            }
            val bucket = text("bucket", 255, existing?.bucket) ?: ""
            if (type == BackupTargetType.S3 && bucket.isBlank()) {
                return invalid("S3 目标 config.bucket 必填")
            }
            val pathStyle = when (val field = boolField(obj, "pathStyle")) {
                is Field.Invalid -> return invalid(field.reason)
                is Field.Value -> field.value
                Field.Absent -> existing?.pathStyle ?: true
            }
            fun secret(key: String, fallback: String?): String {
                // 密钥不 trim：首尾空格可能是口令的一部分（界面同样不 trim 密码/SecretKey）。
                val value = when (val field = stringField(obj, key, MAX_SECRET_LENGTH)) {
                    is Field.Invalid -> throw PlanFieldException(field.reason)
                    is Field.Value -> field.value
                    Field.Absent -> fallback.orEmpty()
                }
                if (value in MASK_PLACEHOLDERS) {
                    throw PlanFieldException(
                        "config.$key 不能是掩码占位（只写不回显，传真实新密钥；不改就不要传该字段）"
                    )
                }
                // 空白保留现有密钥（仓储同口径）：清除密钥请删除目标重建。
                return value.ifBlank { fallback.orEmpty() }
            }
            BackupTarget(
                id = entityId ?: UUID.randomUUID().toString(),
                name = name,
                type = type,
                endpoint = endpoint,
                basePath = basePath,
                username = text("username", 256, existing?.username) ?: "",
                password = secret("password", existing?.password),
                accessKey = secret("accessKey", existing?.accessKey),
                secretKey = secret("secretKey", existing?.secretKey),
                sessionToken = secret("sessionToken", existing?.sessionToken),
                bucket = bucket,
                region = text("region", 64, existing?.region) ?: "",
                pathStyle = pathStyle,
                createdAt = existing?.createdAt ?: 0L
            )
        } catch (e: PlanFieldException) {
            return invalid(e.message ?: "config 字段不合法")
        }
        return BackupSavePlan.Ready(target, existing, providedSecrets)
    }

    private suspend fun planDeleteBackupTarget(
        args: Map<String, JsonElement>
    ): BackupDeletePlan {
        fun invalid(reason: String) = BackupDeletePlan.Invalid(reason)
        val (config, configError) = parseConfig(args)
        if (configError != null) return invalid(configError)
        if (config != null) {
            unknownKeys(config, setOf("id"))?.let { return invalid(it) }
        }
        val id = entityId(args, config)
            ?: return invalid("delete_backup_target 需要 entity_id 且须与 config.id 一致（先 list_backup_targets 确认）")
        val target = try {
            backupTargetRepository.getTarget(id)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return invalid("读取备份目标失败（${e.javaClass.simpleName}），未删除")
        } ?: return invalid("备份目标不存在：$id（先 list_backup_targets 确认）")
        return BackupDeletePlan.Ready(target)
    }

    // ── 结果 JSON（脱敏口径与现有只读一致） ──────────────────────

    private suspend fun ContainerProfile.toResultJson(): JsonObject {
        val activeId = containerSettings.activeProfileIdFlow.first()
        val defaultId = containerSettings.defaultContainerIdFlow.first()
        return buildJsonObject {
            put("id", id)
            put("name", name)
            put("mode", mode.name)
            put("runtime", runtime.name)
            put("builtin", isBuiltin)
            put("active", id == activeId)
            put("isDefault", id == defaultId)
            put("shellPath", shellPath)
            put(
                "rootfsSource",
                when (rootfsSource) {
                    is RootfsSource.Asset -> "asset"
                    is RootfsSource.LocalFile -> "local_file"
                    is RootfsSource.RemoteSsh -> "remote_ssh"
                }
            )
            (rootfsSource as? RootfsSource.RemoteSsh)?.let {
                put("connectionId", it.connectionId)
            }
            put("extraBindingCount", extraBindings.size)
            put("extraArgCount", extraArgs.size)
            put("envKeys", JsonArray(env.keys.map { JsonPrimitive(it) }))
        }
    }

    private fun BackupTarget.toListJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("type", type.name)
        put("endpoint", hostOnlyUrl(endpoint))
        put("basePath", if (basePath.isBlank()) "" else "••••（已设置）")
        put("username", if (username.isBlank()) "" else maskAccountName(username))
        put("hasPassword", password.isNotBlank())
        put("hasAccessKey", accessKey.isNotBlank())
        put("hasSecretKey", secretKey.isNotBlank())
        put("hasSessionToken", sessionToken.isNotBlank())
        put("bucket", bucket)
        put("region", region)
        put("pathStyle", pathStyle)
        put("createdAt", createdAt)
    }

    // ── 参数解析 helper（自带，不复用 AppControlTool 的 private 实现） ──

    private class PlanFieldException(message: String) : Exception(message)

    private sealed interface Field<out T> {
        data object Absent : Field<Nothing>
        data class Value<T>(val value: T) : Field<T>
        data class Invalid(val reason: String) : Field<Nothing>
    }

    private fun parseConfig(args: Map<String, JsonElement>): Pair<JsonObject?, String?> =
        when (val raw = args["config"]) {
            null, is JsonNull -> null to null
            is JsonObject -> raw to null
            is JsonPrimitive -> {
                val text = raw.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return null to null
                val parsed = runCatching { Json.parseToJsonElement(text).jsonObject }
                    .getOrNull()
                if (parsed == null) {
                    null to "config 不是合法的 JSON 对象"
                } else {
                    parsed to null
                }
            }
            else -> null to "config 必须是 JSON 对象或 JSON 字符串"
        }

    /** entity_id 参数优先，config.id 兜底；两者都有且不一致返回 null 表示冲突。 */
    private fun entityId(args: Map<String, JsonElement>, config: JsonObject?): String? {
        val fromArg = (args["entity_id"] as? JsonPrimitive)?.contentOrNull
            ?.trim()?.takeIf { it.isNotBlank() }
        val fromConfig = (config?.get("id") as? JsonPrimitive)?.contentOrNull
            ?.trim()?.takeIf { it.isNotBlank() }
        if (fromArg != null && fromConfig != null && fromArg != fromConfig) return null
        return fromArg ?: fromConfig
    }

    private fun unknownKeys(obj: JsonObject, allowed: Set<String>): String? {
        val unknown = obj.keys - allowed
        return if (unknown.isEmpty()) {
            null
        } else {
            "config 不支持字段：${unknown.joinToString(", ")}（未知字段拒绝，避免误以为已生效）"
        }
    }

    private fun stringField(obj: JsonObject, key: String, maxLength: Int): Field<String> {
        val raw = obj[key] ?: return Field.Absent
        if (raw is JsonNull) return Field.Invalid("config.$key 不能为 null")
        val value = (raw as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: return Field.Invalid("config.$key 必须是字符串")
        if (value.length > maxLength) {
            return Field.Invalid("config.$key 过长（<=$maxLength）")
        }
        if (value.any { it.isISOControl() && it != '\t' }) {
            return Field.Invalid("config.$key 含控制字符")
        }
        return Field.Value(value)
    }

    private fun boolField(obj: JsonObject, key: String): Field<Boolean> {
        val raw = obj[key] ?: return Field.Absent
        val prim = raw as? JsonPrimitive
            ?: return Field.Invalid("config.$key 必须是布尔值")
        val value = prim.booleanOrNull ?: prim.contentOrNull?.trim()?.lowercase()?.let {
            when (it) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
        } ?: return Field.Invalid("config.$key 必须是布尔值（true/false）")
        return Field.Value(value)
    }

    private fun stringListField(obj: JsonObject, key: String): Field<List<String>> {
        val raw = obj[key] ?: return Field.Absent
        val array = raw as? JsonArray
            ?: return Field.Invalid("config.$key 必须是字符串数组")
        if (array.size > MAX_LIST_ITEMS) {
            return Field.Invalid("config.$key 最多 $MAX_LIST_ITEMS 项")
        }
        val values = array.map { element ->
            val value = (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: return Field.Invalid("config.$key 必须是字符串数组")
            if (value.length > MAX_PATH_LENGTH) {
                return Field.Invalid("config.$key 单项过长（<=$MAX_PATH_LENGTH）")
            }
            value
        }
        return Field.Value(values)
    }

    private fun envField(obj: JsonObject): Field<Map<String, String>> {
        val raw = obj["env"] ?: return Field.Absent
        val envObj = raw as? JsonObject
            ?: return Field.Invalid("config.env 必须是对象（键为变量名、值为字符串，只写不回显）")
        if (envObj.size > MAX_ENV_ITEMS) {
            return Field.Invalid("config.env 最多 $MAX_ENV_ITEMS 项")
        }
        val env = LinkedHashMap<String, String>()
        for ((key, value) in envObj) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: return Field.Invalid("config.env.$key 必须是字符串")
            if (text.length > MAX_SECRET_LENGTH) {
                return Field.Invalid("config.env.$key 过长（<=$MAX_SECRET_LENGTH）")
            }
            if (text.any { it == '\u0000' }) {
                return Field.Invalid("config.env.$key 含空字符")
            }
            env[key.trim()] = text
        }
        return Field.Value(env)
    }

    // ── 脱敏展示 helper ───────────────────────────────────────────

    /** 与 AppControlTool.displaySafeValue 同口径：URL 去 userinfo/查询串，内嵌密钥脱敏。 */
    private fun displaySafeValue(raw: String, maxChars: Int = 200): String {
        val trimmed = raw.trim()
        val urlSafe = if (trimmed.startsWith("http://", true) ||
            trimmed.startsWith("https://", true)
        ) {
            runCatching {
                val uri = java.net.URI(trimmed)
                buildString {
                    append(uri.scheme).append("://").append(uri.host.orEmpty())
                    if (uri.port > 0) append(":").append(uri.port)
                    append(uri.path.orEmpty())
                    if (!uri.query.isNullOrBlank()) append("?…")
                }
            }.getOrDefault(SensitiveToolArguments.redactInlineSecrets(trimmed))
        } else {
            SensitiveToolArguments.redactInlineSecrets(trimmed)
        }
        return urlSafe.take(maxChars)
    }

    /** URL 只报 scheme://host[:port]：路径段可能含令牌式目录名。 */
    private fun hostOnlyUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
        if (uri == null || uri.host.isNullOrBlank()) return "••••（地址已隐藏）"
        return buildString {
            append(uri.scheme ?: "https").append("://").append(uri.host)
            if (uri.port > 0) append(":").append(uri.port)
        }
    }

    /** 账号名/邮箱掩码：保留首字符与域名，够辨认、不明文外发。 */
    private fun maskAccountName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "（未设置）"
        val at = trimmed.indexOf('@')
        return if (at > 0) {
            trimmed.first() + "***" + trimmed.substring(at)
        } else {
            trimmed.first() + "***"
        }
    }

    private companion object {
        const val MAX_NAME_LENGTH = 120
        const val MAX_PATH_LENGTH = 512
        const val MAX_ENDPOINT_LENGTH = 2048
        const val MAX_SECRET_LENGTH = 8192
        const val MAX_LIST_ITEMS = 64
        const val MAX_ENV_ITEMS = 128

        val MASK_PLACEHOLDERS = setOf("••••", "******", "••••（已设置）")

        /** 与 ContainerProfileSafety 的 shell 路径形态一致。 */
        val SHELL_PATH_REGEX = Regex("^/(bin|usr/bin|usr/local/bin)/[A-Za-z0-9._+-]{1,64}$")

        val CONTAINER_CONFIG_KEYS = setOf(
            "id", "name", "mode", "runtime", "shellPath",
            "extraBindings", "extraArgs", "env",
            "connectionId", "remoteWorkspacePath", "setAsDefault"
        )

        val BACKUP_CONFIG_KEYS = setOf(
            "id", "name", "type", "endpoint", "basePath",
            "username", "password", "accessKey", "secretKey",
            "sessionToken", "bucket", "region", "pathStyle"
        )

        val BACKUP_SECRET_KEYS = setOf(
            "password", "accessKey", "secretKey", "sessionToken"
        )
    }
}
