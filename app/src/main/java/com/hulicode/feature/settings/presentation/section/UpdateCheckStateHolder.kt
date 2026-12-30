package com.hulicode.feature.settings.presentation.section

import android.content.Context
import android.os.PowerManager
import com.hulicode.R
import com.hulicode.core.util.ApkInstaller
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.compareVersions
import com.hulicode.feature.settings.data.remote.ApkDownloadResult
import com.hulicode.feature.settings.data.remote.ApkDownloader
import com.hulicode.feature.settings.data.remote.ApkVerifier
import com.hulicode.feature.settings.data.remote.ApkVerifyResult
import com.hulicode.feature.settings.data.remote.UpdateAsset
import com.hulicode.feature.settings.data.remote.UpdateCheckResult
import com.hulicode.feature.settings.data.remote.UpdateCheckService
import com.hulicode.feature.settings.data.remote.isApkInstallFailed
import com.hulicode.feature.settings.data.remote.markApkInstallFailed
import com.hulicode.feature.settings.data.remote.reusableApkMatchesAsset
import com.hulicode.feature.settings.data.remote.sha256OfFile
import com.hulicode.feature.settings.data.repository.UpdateChannel
import com.hulicode.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.hulicode.feature.settings.domain.service.StorageUsageScanner
import com.hulicode.feature.settings.domain.service.UpdateApkInstaller
import com.hulicode.feature.settings.presentation.UpdateCheckUiState
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ViewModelScoped
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 更新流程的操作类别：检查、下载、安装三者互斥，同一时刻只跑一个。 */
internal enum class UpdateOperation { CHECK, DOWNLOAD, INSTALL }

/**
 * 检查/下载/安装互斥门。检查或下载在途时用户点下载/安装、自动检查撞上下载，
 * 都不能并发改同一份更新状态；检查/下载顺势转入安装时用 [transition] 原子交接，
 * 旧操作的收尾 [end] 不会误放行新操作。
 */
internal class UpdateOperationGate {
    private var active: UpdateOperation? = null

    @Synchronized
    fun tryBegin(operation: UpdateOperation): Boolean {
        if (active != null) return false
        active = operation
        return true
    }

    @Synchronized
    fun transition(from: UpdateOperation, to: UpdateOperation): Boolean {
        if (active != null && active != from) return false
        active = to
        return true
    }

    @Synchronized
    fun end(operation: UpdateOperation) {
        if (active == operation) active = null
    }

    @Synchronized
    fun active(): UpdateOperation? = active
}

@ViewModelScoped
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class UpdateCheckStateHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val updateCheckSettingsRepository: UpdateCheckSettingsRepository,
    private val updateCheckService: UpdateCheckService,
    private val apkDownloader: ApkDownloader,
    private val apkVerifier: ApkVerifier,
    private val updateApkInstaller: UpdateApkInstaller,
    private val storageUsageScanner: StorageUsageScanner
) : SectionStateHolder() {
    private companion object {
        /** 正式包的 applicationId：只有它能应用内覆盖安装 GitHub Releases 里的包。 */
        const val RELEASE_APPLICATION_ID = "com.hulicode"
        /** 自动检查最小间隔：既能让新版本较快被发现，也避免每次切回前台都发请求。 */
        const val AUTO_CHECK_MIN_INTERVAL_MS = 10 * 60 * 1000L
    }

    private val _updateCheckState = MutableStateFlow<UpdateCheckUiState>(UpdateCheckUiState.Idle)
    val updateCheckState: StateFlow<UpdateCheckUiState> = _updateCheckState.asStateFlow()

    /**
     * 更新弹窗是否可见。与 [updateCheckState] 分开：下载中关掉弹窗只收起界面、不打断下载，
     * 之后再点「版本」行即可按原状态重新亮出来（不必重下已完成的包）。
     */
    private val _updateCheckVisible = MutableStateFlow(false)
    val updateCheckVisible: StateFlow<Boolean> = _updateCheckVisible.asStateFlow()

    private val _updateCheckEnabled = MutableStateFlow(updateCheckSettingsRepository.autoCheckEnabled)
    val updateCheckEnabled: StateFlow<Boolean> = _updateCheckEnabled.asStateFlow()

    private val _updateCheckChannel = MutableStateFlow(updateCheckSettingsRepository.channel)
    val updateCheckChannel: StateFlow<UpdateChannel> = _updateCheckChannel.asStateFlow()

    /** 更新包下载协程引用；并发互斥由 [operationGate] 把关。 */
    private var apkDownloadJob: Job? = null

    /** 安装协程引用；并发互斥由 [operationGate] 把关。 */
    private var installJob: Job? = null

    /** 检查更新协程引用；并发互斥由 [operationGate] 把关。 */
    private var checkJob: Job? = null
    private var lastAutoCheckAtMs: Long = 0L

    /** 检查代次：切通道递增，旧通道检查的结果回来后按代次丢弃、不弹窗。 */
    private var checkGeneration = 0L

    /** 旧检查在途时切了通道/手动点了检查：旧检查收尾后按新通道重查一次。 */
    private var pendingRecheck = false

    /** 在途检查所属代次；与 [checkGeneration] 不符即旧通道的检查。 */
    private var activeCheckGeneration = -1L

    /** 检查/下载/安装互斥门：三者并发会互相覆盖更新状态，必须串行。 */
    private val operationGate = UpdateOperationGate()

    // ── 检查更新 ──

    /**
     * 检查更新。手动模式（关于页点击）不受开关限制；自动模式（启动 / 回前台）需开关开启，
     * 回到前台时最多每 10 分钟自动请求一次，省电模式下跳过；失败时静默（不弹错误窗），
     * 下次回前台继续按间隔重试。
     *
     * 本地已有下载好但没装成的有效包时复用它、不重下：远端有目标 tag 时只复用同 tag
     * 的包，断网时才复用高于当前版本的本地包；手动检查直接安装（无权限停就绪态），
     * 自动检查只提示就绪。已标记安装失败的包不复用，点重试重新下载。
     */
    fun checkUpdate(manual: Boolean) {
        val current = _updateCheckState.value
        // 下载中 / 安装中：不打断当前流程；手动点「版本」行只把弹窗重新亮出来
        if (current is UpdateCheckUiState.Downloading ||
            current is UpdateCheckUiState.Installing
        ) {
            if (manual) _updateCheckVisible.value = true
            return
        }
        // 安装包已就绪（自动检查提示过、或上次没装成）：自动检查不重复打扰；
        // 手动检查直接安装本地包不重下，无权限时停在就绪态（授权状态现查，不用旧标记）。
        if (current is UpdateCheckUiState.ReadyToInstall) {
            if (manual) {
                _updateCheckVisible.value = true
                if (current.apk.isFile && isApkInstallFailed(current.apk, current.sha256)) {
                    // 这个包已确认装不上：不再拿它反复装，重新下载同 tag 的包。
                    startDownload(current.previous)
                    return
                }
                val canInstallNow = ApkInstaller.canInstall(context) ||
                    updateApkInstaller.hasReadySilentInstaller()
                if (current.apk.isFile && canInstallNow) {
                    startInstall(current.copy(needPermission = false))
                } else if (current.apk.isFile) {
                    _updateCheckState.value = current.copy(needPermission = true)
                }
                // 包已被删（存储空间里删的）时弹窗仍显示就绪，点「安装」会重新走检查
            }
            return
        }
        // 已在检测中：手动点击同样只需把弹窗亮回来（用户可能刚把它关掉）
        if (current == UpdateCheckUiState.Checking) {
            if (manual) _updateCheckVisible.value = true
            return
        }
        // 已有操作在途（检查/下载/安装互斥）：手动点击只把弹窗亮出来，不并发跑第二路。
        // 下载/安装的在途状态未必已写进 UI 状态（如刚点下载还在查本地包），以互斥门为准。
        when (operationGate.active()) {
            UpdateOperation.CHECK -> {
                if (manual) {
                    _updateCheckVisible.value = true
                    _updateCheckState.value = UpdateCheckUiState.Checking
                    // 在途的是切通道前的旧检查（已被代次作废）：收尾后按新通道重查，
                    // 不能只把弹窗亮回来等一份注定被丢弃的结果。
                    if (activeCheckGeneration != checkGeneration) pendingRecheck = true
                }
                return
            }
            UpdateOperation.DOWNLOAD, UpdateOperation.INSTALL -> {
                if (manual) _updateCheckVisible.value = true
                return
            }
            null -> Unit
        }
        if (!manual) {
            if (!updateCheckSettingsRepository.autoCheckEnabled) return
            if (current is UpdateCheckUiState.NewVersion) return
            val powerManager = context.getSystemService(PowerManager::class.java)
            if (powerManager?.isPowerSaveMode == true) return
            val now = System.currentTimeMillis()
            if (now - lastAutoCheckAtMs < AUTO_CHECK_MIN_INTERVAL_MS) return
            lastAutoCheckAtMs = now
        }
        if (!operationGate.tryBegin(UpdateOperation.CHECK)) {
            if (manual) _updateCheckVisible.value = true
            return
        }
        val generation = checkGeneration
        val channel = updateCheckSettingsRepository.channel
        activeCheckGeneration = generation
        checkJob = viewModelScope.launch {
            try {
                // 更新装好后自动清理旧包：版本不高于当前版本的下载包已无用（系统安装器装完回 App 时在此清掉）。
                runCatching { storageUsageScanner.cleanInstalledUpdatePackages(currentVersionName()) }
                // 手动检查显示「检测中」反馈；自动检查全程无感，仅检测到新版本才弹窗
                if (manual) {
                    _updateCheckVisible.value = true
                    _updateCheckState.value = UpdateCheckUiState.Checking
                }
                val result = updateCheckService.checkForUpdate(
                    currentVersion = currentVersionName(),
                    channel = channel
                )
                // 检查期间切了通道：这份结果是旧通道的，丢弃不弹窗、不写 update-info。
                if (generation != checkGeneration) return@launch
                // 自动检查途中用户手动点了「版本」行（状态被点成 Checking）也按手动处理
                val effectiveManual = manual || _updateCheckState.value == UpdateCheckUiState.Checking
                when (result) {
                    is UpdateCheckResult.UpToDate -> {
                        // 远端明确说当前通道无新版时不拿本地包硬装：本地更高版本可能来自
                        // 另一个通道（如切回稳定版后留下的 rc 包），装不装由通道决定。
                        // 包继续保留，切回对应通道或断网时仍可复用，也可在存储空间里删除。
                        _updateCheckState.value =
                            if (effectiveManual) UpdateCheckUiState.UpToDate(result.usedDirectFallback) else UpdateCheckUiState.Idle
                    }
                    is UpdateCheckResult.NewVersion -> {
                        val target = UpdateCheckUiState.NewVersion(
                            latestTag = result.info.latestTag,
                            changelog = result.info.changelog,
                            notes = result.info.latestNotes,
                            publishedAt = result.info.latestPublishedAt,
                            asset = result.info.latestAsset,
                            usedDirectFallback = result.info.usedDirectFallback
                        )
                        // 本地已有同 tag 的有效包（之前下载但没装成）：直接复用不重下；
                        // 本地更高版本不越过远端目标 tag 硬装。手动检查直接安装
                        // （无权限停在就绪态）；自动检查只提示就绪，不自动装。
                        val reusable = findReusableUpdate(
                            minVersionTag = target.latestTag,
                            asset = target.asset,
                            exactVersionTag = target.latestTag
                        )
                        if (reusable != null) {
                            presentReady(
                                readyFrom(target, reusable),
                                installNow = effectiveManual,
                                fromOperation = UpdateOperation.CHECK
                            )
                        } else {
                            _updateCheckVisible.value = true
                            _updateCheckState.value = target
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        // 检查网络失败但本地有高于当前版本的有效包：同样直接复用，
                        // 手动检查直接装、自动检查只提示就绪；没有才报检查失败。
                        val reusable = findReusableUpdate(
                            minVersionTag = currentVersionName(),
                            asset = null,
                            requireAboveMin = true,
                            exactVersionTag = null
                        )
                        if (reusable != null) {
                            val target = UpdateCheckUiState.NewVersion(
                                latestTag = reusable.versionTag,
                                changelog = ""
                            )
                            presentReady(
                                readyFrom(target, reusable),
                                installNow = effectiveManual,
                                fromOperation = UpdateOperation.CHECK
                            )
                        } else {
                            _updateCheckState.value =
                                if (effectiveManual) UpdateCheckUiState.Error(result.message)
                                else UpdateCheckUiState.Idle
                        }
                    }
                }
                // 无论结果如何，都刷新 ~/.hulicode/update-info.json 供 AI 读取
                if (generation == checkGeneration) {
                    updateCheckSettingsRepository.writeUpdateInfo(
                        currentVersion = currentVersionName(),
                        channel = channel,
                        result = result
                    )
                }
            } finally {
                operationGate.end(UpdateOperation.CHECK)
                if (pendingRecheck) {
                    pendingRecheck = false
                    if (_updateCheckState.value == UpdateCheckUiState.Checking) {
                        _updateCheckState.value = UpdateCheckUiState.Idle
                    }
                    checkUpdate(manual = true)
                }
            }
        }
    }

    /**
     * 应用内安装是否可用：只对正式包开放。beta/debug 变体的 applicationId 带后缀
     * （`com.hulicode.beta` / `com.hulicode.debug`），装 GitHub 上的正式包等于「装上第二个 App」，
     * 包名自检也会把它拦下——索性不给下载入口，省掉一次十几 MB 的白下载。
     */
    val inAppInstallSupported: Boolean
        get() = context.packageName == RELEASE_APPLICATION_ID

    /**
     * 下载并安装（更新弹窗主按钮）。
     *
     * 按当前状态分派：已就绪 → 直接拉起安装器（用户可能刚授完权回来），但已标记
     * 安装失败的包改为重新下载；检测到新版本或下载/安装失败 → 先复用本地同 tag
     * 的有效包，没有才下载。下载走「镜像 → 直连」两跳，下完先做包名/签名/兼容/
     * versionCode 自检，全过才交给系统安装器。
     */
    fun downloadAndInstall() {
        if (!inAppInstallSupported) return
        when (val current = _updateCheckState.value) {
            is UpdateCheckUiState.ReadyToInstall -> {
                if (current.apk.isFile && isApkInstallFailed(current.apk, current.sha256)) {
                    startDownload(current.previous)
                } else if (current.apk.isFile) {
                    startInstall(current)
                } else {
                    // 就绪的包已被用户在存储空间里删掉（或被系统清缓存）：重新走检查，
                    // 本地还有别的有效包就复用，没有再按远端结果下载。
                    _updateCheckState.value = UpdateCheckUiState.Idle
                    checkUpdate(manual = true)
                }
            }
            is UpdateCheckUiState.NewVersion -> startDownload(current)
            is UpdateCheckUiState.DownloadFailed -> startDownload(current.previous)
            else -> Unit
        }
    }

    private fun startDownload(target: UpdateCheckUiState.NewVersion) {
        _updateCheckVisible.value = true
        // 检查/安装在途时不并发下载：状态会被两路互相覆盖，等当前操作结束再点。
        if (!operationGate.tryBegin(UpdateOperation.DOWNLOAD)) return
        apkDownloadJob = viewModelScope.launch {
            try {
                // 先看本地有没有同 tag 的有效包（下载过但没装成）：有就直接装，不重下；
                // 已标记安装失败的包会被排除，走到下面重新下载。这一步在资产判空之前，
                // 断网复用来的目标没有资产信息也能重试（其 tag 即本地包版本，仍是同 tag）。
                val reusable = findReusableUpdate(
                    minVersionTag = target.latestTag,
                    asset = target.asset,
                    exactVersionTag = target.latestTag
                )
                if (reusable != null) {
                    presentReady(
                        readyFrom(target, reusable),
                        installNow = true,
                        fromOperation = UpdateOperation.DOWNLOAD
                    )
                    return@launch
                }
                val asset = target.asset
                if (asset == null) {
                    // Release 没挂 APK 资产（或资产命名不认识），本地也没有可用包：只能引导去浏览器下载
                    _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                        previous = target,
                        message = context.getString(R.string.about_update_verify_not_apk)
                    )
                    return@launch
                }
                _updateCheckState.value = UpdateCheckUiState.Downloading(
                    latestTag = target.latestTag,
                    percent = 0,
                    downloaded = 0,
                    total = asset.size
                )
                val result = apkDownloader.download(
                    url = asset.url,
                    fileName = "hulicode-${target.latestTag}.apk",
                    expectedSize = asset.size,
                    expectedSha256 = asset.sha256
                ) { downloaded, total ->
                    _updateCheckState.value = UpdateCheckUiState.Downloading(
                        latestTag = target.latestTag,
                        percent = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0,
                        downloaded = downloaded,
                        total = total
                    )
                }
                when (result) {
                    is ApkDownloadResult.Success -> {
                        val verify = runCatching {
                            apkVerifier.verify(result.file, expectedTag = target.latestTag)
                        }.getOrDefault(ApkVerifyResult.NotAnApk)
                        if (verify is ApkVerifyResult.Ok) {
                            // 已授权就直接拉起安装器；未授权则停在「就绪」态，授权后回来再点一次即可。
                            // 包已落盘保留，没装成之前下次检查会直接复用它。
                            presentReady(
                                readyFrom(
                                    target,
                                    ReusableUpdate(result.file, target.latestTag, result.sha256)
                                ),
                                installNow = true,
                                fromOperation = UpdateOperation.DOWNLOAD
                            )
                        } else {
                            // 自检不过的包标记排除：点重试重新下载，不拿它反复装。
                            markApkInstallFailed(result.file, result.sha256)
                            _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                                previous = target,
                                message = verifyFailureMessage(verify),
                                showMirrorHint = verify !is ApkVerifyResult.NotNewer &&
                                    verify !is ApkVerifyResult.Incompatible
                            )
                        }
                    }
                    is ApkDownloadResult.Failure -> {
                        _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                            previous = target,
                            message = result.message
                        )
                    }
                }
            } finally {
                operationGate.end(UpdateOperation.DOWNLOAD)
            }
        }
    }

    // 本地可复用的更新包：文件、文件名里的版本、实测 sha256（安装前复检比对用）。
    private data class ReusableUpdate(val file: File, val versionTag: String, val sha256: String)

    // 在本地已下载包里找可直接安装的：[exactVersionTag] 非空（远端已给出目标 tag）
    // 时只认同 tag 的包，本地更高版本不越过目标硬装；为空（断网）时认高于
    // minVersionTag 的包。有效指包名、签名、包内版本与文件名版本一致、minSdk/ABI
    // 兼容本机、且高于已装版本（ApkVerifier 全项自检），同 tag 时还要对上资产的
    // size 与 sha256（若有），且未被标记安装失败。任一不过就看下一个候选，
    // 全不过返回 null 走正常下载。无效包不删，留给用户在存储空间里自行清理。
    private suspend fun findReusableUpdate(
        minVersionTag: String,
        asset: UpdateAsset?,
        requireAboveMin: Boolean = false,
        exactVersionTag: String? = minVersionTag
    ): ReusableUpdate? {
        if (!inAppInstallSupported) return null
        return withContext(Dispatchers.IO) {
            val candidates = StorageUsageScanner.reusableUpdateCandidates(
                storageUsageScanner.downloadedUpdatePackages(),
                minVersionTag
            )
            for ((file, versionTag) in candidates) {
                if (exactVersionTag != null &&
                    compareVersions(versionTag, exactVersionTag) != 0
                ) {
                    continue
                }
                if (requireAboveMin && compareVersions(versionTag, minVersionTag) <= 0) continue
                if (!file.isFile || file.length() <= 0L) continue
                // 同版且资产给了 size 时先比大小，不符直接跳过，省一次整包哈希
                if (asset != null && asset.size > 0 &&
                    compareVersions(versionTag, minVersionTag) == 0 &&
                    file.length() != asset.size
                ) {
                    continue
                }
                val verify = runCatching { apkVerifier.verify(file, expectedTag = versionTag) }
                    .getOrNull()
                if (verify !is ApkVerifyResult.Ok) continue
                val sha256 = runCatching { sha256OfFile(file) }.getOrNull() ?: continue
                // 已标记安装失败的同 sha 包排除复用，允许重新下载。
                if (isApkInstallFailed(file, sha256)) continue
                if (!reusableApkMatchesAsset(
                        candidateVersion = versionTag,
                        targetTag = exactVersionTag,
                        fileSize = file.length(),
                        fileSha256 = sha256,
                        expectedSize = asset?.size ?: 0L,
                        expectedSha256 = asset?.sha256
                    )
                ) {
                    continue
                }
                return@withContext ReusableUpdate(file, versionTag, sha256)
            }
            null
        }
    }

    // 由目标版本信息与本地包拼就绪态。远端目标下本地包与目标同 tag，previous 原样保留；
    // 断网复用时 target 已按本地包版本构造。版本不一致时 previous 换成本地包版本并去掉
    // 资产信息：安装前复检按 previous 的 tag 验包，资产信息也只对远端那一版成立。
    private fun readyFrom(
        target: UpdateCheckUiState.NewVersion,
        reusable: ReusableUpdate
    ): UpdateCheckUiState.ReadyToInstall {
        val previous = if (compareVersions(reusable.versionTag, target.latestTag) == 0) {
            target
        } else {
            target.copy(latestTag = reusable.versionTag, asset = null)
        }
        return UpdateCheckUiState.ReadyToInstall(
            previous = previous,
            apk = reusable.file,
            needPermission = !ApkInstaller.canInstall(context) &&
                !updateApkInstaller.hasReadySilentInstaller(),
            sha256 = reusable.sha256
        )
    }

    // 亮出就绪弹窗；installNow 且已授权（或有静默安装器）才直接安装，
    // 无权限停在就绪态等用户授权后点「安装」，自动检查传 installNow=false 只提示。
    // [fromOperation] 为当前检查/下载操作，安装经互斥门原子交接，不与它们并发。
    private fun presentReady(
        ready: UpdateCheckUiState.ReadyToInstall,
        installNow: Boolean,
        fromOperation: UpdateOperation? = null
    ) {
        _updateCheckVisible.value = true
        _updateCheckState.value = ready
        if (installNow && !ready.needPermission) startInstall(ready, fromOperation)
    }

    /**
     * 安装更新：优先 Root / Shizuku 静默安装，不可用或失败时回退系统安装器。
     * 未授权「安装未知应用」时先引导去设置页，授权后回到 App 再点一次即装（安装包已落盘，不重下）。
     */
    private fun startInstall(
        ready: UpdateCheckUiState.ReadyToInstall,
        fromOperation: UpdateOperation? = null
    ) {
        val acquired = if (fromOperation != null) {
            operationGate.transition(fromOperation, UpdateOperation.INSTALL)
        } else {
            operationGate.tryBegin(UpdateOperation.INSTALL)
        }
        if (!acquired) {
            _updateCheckVisible.value = true
            return
        }
        installJob = viewModelScope.launch {
            try {
                performInstall(ready)
            } finally {
                operationGate.end(UpdateOperation.INSTALL)
            }
        }
    }

    private suspend fun performInstall(ready: UpdateCheckUiState.ReadyToInstall) {
        _updateCheckVisible.value = true
        // 安装前复检：ready.apk 落在 cacheDir，等待授权期间可能被其它
        // 进程/容器换包。重算 SHA-256 与下载时实测值比对，并重跑包名/
        // 签名/兼容/版本自检，任一不符（含读文件/sha 计算抛错）都标记排除、
        // 删包并要求重新下载，绝不装未复检的包，也不能让复检异常打崩流程。
        val (recheckOk, actualSha256) =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    if (!ready.apk.isFile) return@runCatching false to ready.sha256
                    val actual = sha256OfFile(ready.apk)
                    val ok = (ready.sha256.isBlank() || actual == ready.sha256) &&
                        apkVerifier.verify(
                            ready.apk,
                            expectedTag = ready.previous.latestTag
                        ) is ApkVerifyResult.Ok
                    ok to actual
                }.getOrDefault(false to ready.sha256)
            }
        if (!recheckOk) {
            markApkInstallFailed(ready.apk, actualSha256)
            runCatching { ready.apk.delete() }
            _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                previous = ready.previous,
                message = context.getString(R.string.about_update_verify_signature)
            )
            return
        }
        // 复检与安装器真正读包之间仍有换包窗口（cacheDir 可被同 uid 的容器进程写）：
        // 把复检通过的包复制到私有 filesDir 子目录，对副本再验 sha+签名，只装副本。
        // 副本名随机且目录私有，外部进程无从预置/替换；旧副本先清掉不堆积。
        val installFile = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "update-install").apply { mkdirs() }
                dir.listFiles()?.forEach { runCatching { it.delete() } }
                val copy = File(dir, "${java.util.UUID.randomUUID()}.apk")
                ready.apk.inputStream().use { input ->
                    java.io.FileOutputStream(copy).use { output ->
                        input.copyTo(output)
                        output.channel.force(true)
                    }
                }
                copy.setReadOnly()
                val ok = sha256OfFile(copy) == actualSha256 &&
                    apkVerifier.verify(copy, expectedTag = ready.previous.latestTag) is ApkVerifyResult.Ok
                if (ok) copy else {
                    runCatching { copy.delete() }
                    null
                }
            }.getOrNull()
        }
        if (installFile == null) {
            _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                previous = ready.previous,
                message = context.getString(R.string.about_update_verify_signature)
            )
            return
        }
        _updateCheckState.value = UpdateCheckUiState.Installing(ready.previous)
        when (val silent = updateApkInstaller.install(installFile)) {
            is UpdateApkInstaller.Result.Installed -> {
                FileLogger.i("SettingsViewModel", "已通过 ${silent.method} 安装更新：${ready.apk.name}")
                // 静默安装已完成，立即删掉更新包与副本不占空间。
                runCatching { ready.apk.delete() }
                runCatching { installFile.delete() }
                _updateCheckVisible.value = false
                _updateCheckState.value = UpdateCheckUiState.Idle
                return
            }
            UpdateApkInstaller.Result.Unavailable -> Unit
        }
        when (ApkInstaller.install(context, installFile)) {
            ApkInstaller.Result.STARTED -> {
                FileLogger.i("SettingsViewModel", "已拉起系统安装器：${ready.apk.name}")
                // 只是拉起了系统安装器，用户可能取消或安装失败：原包保留不删，
                // 下次手动检查会直接复用它安装；私有副本也保留（安装器正在读），
                // 下次安装前复制时统一清掉旧副本。
                _updateCheckVisible.value = false
                _updateCheckState.value = UpdateCheckUiState.Idle
            }
            ApkInstaller.Result.NEED_PERMISSION -> {
                runCatching { installFile.delete() }
                _updateCheckState.value = ready.copy(needPermission = true)
                _updateCheckVisible.value = true
                if (!ApkInstaller.openInstallPermissionSettings(context)) {
                    _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                        previous = ready.previous,
                        message = context.getString(R.string.about_update_install_failed)
                    )
                }
            }
            ApkInstaller.Result.NO_HANDLER -> {
                // 安装明确没走通：标记排除这个包，点重试重新下载而不是反复装同一个包。
                // （静默安装失败在 UpdateApkInstaller 内被吞成 Unavailable、系统安装器
                // STARTED 后用户取消与安装失败也无法区分，这两类不在可行标记范围内。）
                markApkInstallFailed(ready.apk, ready.sha256)
                runCatching { installFile.delete() }
                _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                    previous = ready.previous,
                    message = context.getString(R.string.about_update_install_failed)
                )
            }
        }
    }

    private fun verifyFailureMessage(result: ApkVerifyResult): String = when (result) {
        is ApkVerifyResult.Ok -> ""
        is ApkVerifyResult.NotAnApk -> context.getString(R.string.about_update_verify_not_apk)
        is ApkVerifyResult.PackageMismatch -> context.getString(R.string.about_update_verify_package)
        is ApkVerifyResult.SignatureMismatch -> context.getString(R.string.about_update_verify_signature)
        is ApkVerifyResult.NotNewer -> context.getString(R.string.about_update_verify_not_newer)
        is ApkVerifyResult.VersionMismatch -> context.getString(R.string.about_update_verify_version_mismatch)
        // minSdk/ABI 与本机不兼容：与包名不符同属「包与当前应用/本机不匹配」。
        is ApkVerifyResult.Incompatible -> context.getString(R.string.about_update_verify_package)
    }

    /** 关闭更新弹窗：只收起界面，下载中的任务继续跑（状态保留，重开可见）。 */
    fun dismissUpdateCheck() {
        _updateCheckVisible.value = false
    }

    /** 自动检查更新开关（默认开启）；重新打开时立即检查一次。 */
    fun setUpdateCheckEnabled(enabled: Boolean) {
        val wasEnabled = _updateCheckEnabled.value
        updateCheckSettingsRepository.autoCheckEnabled = enabled
        _updateCheckEnabled.value = enabled
        if (enabled && !wasEnabled) {
            lastAutoCheckAtMs = 0L
            checkUpdate(manual = false)
        }
    }

    /**
     * 更新通道：稳定版 / 最新版。切通道作废在途检查（代次递增 + 取消协程），
     * 旧通道的结果回来后丢弃、不弹窗；已展示的旧通道结论一并清掉。
     * 下载/安装中不打断（包已在落盘/安装，通道只影响下一次检查）。
     */
    fun setUpdateCheckChannel(channel: UpdateChannel) {
        if (channel == _updateCheckChannel.value) return
        updateCheckSettingsRepository.channel = channel
        _updateCheckChannel.value = channel
        checkGeneration++
        checkJob?.cancel()
        when (_updateCheckState.value) {
            is UpdateCheckUiState.Downloading, is UpdateCheckUiState.Installing -> Unit
            else -> {
                _updateCheckState.value = UpdateCheckUiState.Idle
                _updateCheckVisible.value = false
            }
        }
    }

    private fun currentVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")
}
