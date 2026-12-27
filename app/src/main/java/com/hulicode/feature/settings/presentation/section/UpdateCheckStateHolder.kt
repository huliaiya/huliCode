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
import com.hulicode.feature.settings.data.remote.reusableApkMatchesAsset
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

    /** 更新包下载协程；重试前先顶掉上一个，避免两路并发写同一状态。 */
    private var apkDownloadJob: Job? = null

    /** 静默安装协程：防止重复点击安装按钮并发执行 pm install。 */
    private var installJob: Job? = null

    /** 检查更新协程：自动检查可能由启动和回前台重复触发，用同一任务去重。 */
    private var checkJob: Job? = null
    private var lastAutoCheckAtMs: Long = 0L

    // ── 检查更新 ──

    /**
     * 检查更新。手动模式（关于页点击）不受开关限制；自动模式（启动 / 回前台）需开关开启，
     * 回到前台时最多每 10 分钟自动请求一次，省电模式下跳过；失败时静默（不弹错误窗），
     * 下次回前台继续按间隔重试。
     *
     * 本地已有下载好但没装成的有效包时复用它、不重下：查到同 tag 或更高版本、或断网但
     * 本地有高于当前版本的包，手动检查直接安装（无权限停就绪态），自动检查只提示就绪。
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
        // 自动检查正在后台静默进行时，手动点击只把当前检查的弹窗亮出来
        if (checkJob?.isActive == true) {
            if (manual) {
                _updateCheckVisible.value = true
                _updateCheckState.value = UpdateCheckUiState.Checking
            }
            return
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
        checkJob = viewModelScope.launch {
            // 更新装好后自动清理旧包：版本不高于当前版本的下载包已无用（系统安装器装完回 App 时在此清掉）。
            runCatching { storageUsageScanner.cleanInstalledUpdatePackages(currentVersionName()) }
            // 手动检查显示「检测中」反馈；自动检查全程无感，仅检测到新版本才弹窗
            if (manual) {
                _updateCheckVisible.value = true
                _updateCheckState.value = UpdateCheckUiState.Checking
            }
            val result = updateCheckService.checkForUpdate(
                currentVersion = currentVersionName(),
                channel = updateCheckSettingsRepository.channel
            )
            // 自动检查途中用户手动点了「版本」行（状态被点成 Checking）也按手动处理
            val effectiveManual = manual || _updateCheckState.value == UpdateCheckUiState.Checking
            when (result) {
                is UpdateCheckResult.UpToDate -> {
                    // 远端明确说当前通道无新版时不拿本地包硬装：本地更高版本可能来自
                    // 另一个通道（如切回稳定版后留下的 rc 包），装不装由通道决定。
                    // 包继续保留，切回对应通道或断网时仍可复用，也可在存储空间里删除。
                    _updateCheckState.value =
                        if (effectiveManual) UpdateCheckUiState.UpToDate else UpdateCheckUiState.Idle
                }
                is UpdateCheckResult.NewVersion -> {
                    val target = UpdateCheckUiState.NewVersion(
                        latestTag = result.info.latestTag,
                        changelog = result.info.changelog,
                        notes = result.info.latestNotes,
                        publishedAt = result.info.latestPublishedAt,
                        asset = result.info.latestAsset
                    )
                    // 本地已有同 tag 或更高版本的有效包（之前下载但没装成）：直接复用不重下。
                    // 手动检查直接安装（无权限停在就绪态）；自动检查只提示就绪，不自动装。
                    val reusable = findReusableUpdate(target.latestTag, target.asset)
                    if (reusable != null) {
                        presentReady(readyFrom(target, reusable), installNow = effectiveManual)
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
                        requireAboveMin = true
                    )
                    if (reusable != null) {
                        val target = UpdateCheckUiState.NewVersion(
                            latestTag = reusable.versionTag,
                            changelog = ""
                        )
                        presentReady(readyFrom(target, reusable), installNow = effectiveManual)
                    } else {
                        _updateCheckState.value =
                            if (effectiveManual) UpdateCheckUiState.Error(result.message)
                            else UpdateCheckUiState.Idle
                    }
                }
            }
            // 无论结果如何，都刷新 ~/.hulicode/update-info.json 供 AI 读取
            updateCheckSettingsRepository.writeUpdateInfo(
                currentVersion = currentVersionName(),
                channel = updateCheckSettingsRepository.channel,
                result = result
            )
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
     * 按当前状态分派：已就绪 → 直接拉起安装器（用户可能刚授完权回来）；检测到新版本或
     * 下载/安装失败 → 先复用本地同 tag 或更高版本的有效包，没有才下载。下载走「镜像 → 直连」
     * 两跳，下完先做包名/签名/versionCode 自检，全过才交给系统安装器。
     */
    fun downloadAndInstall() {
        if (!inAppInstallSupported) return
        when (val current = _updateCheckState.value) {
            is UpdateCheckUiState.ReadyToInstall -> {
                if (current.apk.isFile) {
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
        if (apkDownloadJob?.isActive == true) return
        _updateCheckVisible.value = true
        apkDownloadJob = viewModelScope.launch {
            // 先看本地有没有同 tag 或更高版本的有效包（下载过但没装成、或安装失败后重试）：
            // 有就直接装，不重下。这一步在资产判空之前，断网复用来的目标没有资产信息也能重试。
            val reusable = findReusableUpdate(target.latestTag, target.asset)
            if (reusable != null) {
                presentReady(readyFrom(target, reusable), installNow = true)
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
                    val verify = apkVerifier.verify(result.file, expectedTag = target.latestTag)
                    if (verify is ApkVerifyResult.Ok) {
                        // 已授权就直接拉起安装器；未授权则停在「就绪」态，授权后回来再点一次即可。
                        // 包已落盘保留，没装成之前下次检查会直接复用它。
                        presentReady(
                            readyFrom(
                                target,
                                ReusableUpdate(result.file, target.latestTag, result.sha256)
                            ),
                            installNow = true
                        )
                    } else {
                        _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                            previous = target,
                            message = verifyFailureMessage(verify),
                            showMirrorHint = verify !is ApkVerifyResult.NotNewer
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
        }
    }

    // 本地可复用的更新包：文件、文件名里的版本、实测 sha256（安装前复检比对用）。
    private data class ReusableUpdate(val file: File, val versionTag: String, val sha256: String)

    // 在本地已下载包里找可直接安装的：版本不低于 minVersionTag（requireAboveMin 时须严格更高），
    // 从高到低逐个验。有效指包名、签名、包内版本与文件名版本一致、且高于已装版本（ApkVerifier
    // 全项自检）；与目标 tag 同版时还要对上资产的 size 与 sha256（若有）。任一不过就看下一个
    // 候选，全不过返回 null 走正常下载。无效包不删，留给用户在存储空间里自行清理。
    private suspend fun findReusableUpdate(
        minVersionTag: String,
        asset: UpdateAsset?,
        requireAboveMin: Boolean = false
    ): ReusableUpdate? {
        if (!inAppInstallSupported) return null
        return withContext(Dispatchers.IO) {
            val candidates = StorageUsageScanner.reusableUpdateCandidates(
                storageUsageScanner.downloadedUpdatePackages(),
                minVersionTag
            )
            for ((file, versionTag) in candidates) {
                if (requireAboveMin && compareVersions(versionTag, minVersionTag) <= 0) continue
                if (!file.isFile || file.length() <= 0L) continue
                // 同版且资产给了 size 时先比大小，不符直接跳过，省一次整包哈希
                if (asset != null && asset.size > 0 &&
                    compareVersions(versionTag, minVersionTag) == 0 &&
                    file.length() != asset.size
                ) {
                    continue
                }
                if (apkVerifier.verify(file, expectedTag = versionTag) !is ApkVerifyResult.Ok) {
                    continue
                }
                val sha256 = runCatching { sha256Of(file) }.getOrNull() ?: continue
                if (!reusableApkMatchesAsset(
                        candidateVersion = versionTag,
                        targetTag = minVersionTag,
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

    // 由目标版本信息与本地包拼就绪态。本地包比目标 tag 更新时 previous 的版本必须换成本地包
    // 的版本、且去掉资产信息：安装前复检按 previous 的 tag 验包，拿远端 tag 验本地更高版本
    // 会误判版本不符并删包；资产的 size、sha256 与下载地址也只对远端那一版成立。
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
    private fun presentReady(ready: UpdateCheckUiState.ReadyToInstall, installNow: Boolean) {
        _updateCheckVisible.value = true
        _updateCheckState.value = ready
        if (installNow && !ready.needPermission) startInstall(ready)
    }

    /**
     * 安装更新：优先 Root / Shizuku 静默安装，不可用或失败时回退系统安装器。
     * 未授权「安装未知应用」时先引导去设置页，授权后回到 App 再点一次即装（安装包已落盘，不重下）。
     */
    private fun startInstall(ready: UpdateCheckUiState.ReadyToInstall) {
        if (installJob?.isActive == true) return
        installJob = viewModelScope.launch { performInstall(ready) }
    }

    private suspend fun performInstall(ready: UpdateCheckUiState.ReadyToInstall) {
        _updateCheckVisible.value = true
        // 安装前复检：ready.apk 落在 cacheDir，等待授权期间可能被其它
        // 进程/容器换包。重算 SHA-256 与下载时实测值比对，并重跑包名/
        // 签名/版本自检，任一不符删包并要求重新下载，绝不装未复检的包。
        val recheckOk = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ready.apk.isFile &&
                (ready.sha256.isBlank() || sha256Of(ready.apk) == ready.sha256) &&
                apkVerifier.verify(ready.apk, expectedTag = ready.previous.latestTag) is ApkVerifyResult.Ok
        }
        if (!recheckOk) {
            runCatching { ready.apk.delete() }
            _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                previous = ready.previous,
                message = context.getString(R.string.about_update_verify_signature)
            )
            return
        }
        _updateCheckState.value = UpdateCheckUiState.Installing(ready.previous)
        when (val silent = updateApkInstaller.install(ready.apk)) {
            is UpdateApkInstaller.Result.Installed -> {
                FileLogger.i("SettingsViewModel", "已通过 ${silent.method} 安装更新：${ready.apk.name}")
                // 静默安装已完成，立即删掉更新包不占空间。
                runCatching { ready.apk.delete() }
                _updateCheckVisible.value = false
                _updateCheckState.value = UpdateCheckUiState.Idle
                return
            }
            UpdateApkInstaller.Result.Unavailable -> Unit
        }
        when (ApkInstaller.install(context, ready.apk)) {
            ApkInstaller.Result.STARTED -> {
                FileLogger.i("SettingsViewModel", "已拉起系统安装器：${ready.apk.name}")
                // 只是拉起了系统安装器，用户可能取消或安装失败：包保留不删，
                // 下次手动检查会直接复用它安装；装成功后下次检查的旧包清理会删掉。
                _updateCheckVisible.value = false
                _updateCheckState.value = UpdateCheckUiState.Idle
            }
            ApkInstaller.Result.NEED_PERMISSION -> {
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
                // 没装成但包本身有效：保留，点重试会直接复用本地包再装、不重下
                _updateCheckState.value = UpdateCheckUiState.DownloadFailed(
                    previous = ready.previous,
                    message = context.getString(R.string.about_update_install_failed)
                )
            }
        }
    }

    private fun sha256Of(file: java.io.File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun verifyFailureMessage(result: ApkVerifyResult): String = when (result) {
        is ApkVerifyResult.Ok -> ""
        is ApkVerifyResult.NotAnApk -> context.getString(R.string.about_update_verify_not_apk)
        is ApkVerifyResult.PackageMismatch -> context.getString(R.string.about_update_verify_package)
        is ApkVerifyResult.SignatureMismatch -> context.getString(R.string.about_update_verify_signature)
        is ApkVerifyResult.NotNewer -> context.getString(R.string.about_update_verify_not_newer)
        is ApkVerifyResult.VersionMismatch -> context.getString(R.string.about_update_verify_version_mismatch)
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

    /** 更新通道：稳定版 / 最新版。 */
    fun setUpdateCheckChannel(channel: UpdateChannel) {
        updateCheckSettingsRepository.channel = channel
        _updateCheckChannel.value = channel
    }

    private fun currentVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")
}
