package com.hulicode.feature.agent.domain.selfadb

import android.content.Context
import android.content.Intent
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

/** 无线调试自连状态。 */
enum class SelfAdbStatus {
    /** Android 10 及以下不支持无线调试配对。 */
    UNSUPPORTED,

    /** 尚未配对。 */
    UNPAIRED,

    /** 配对服务运行中，等待通知栏输入配对码。 */
    PAIRING,

    /** 已配对，未连接（无线调试可能未开启）。 */
    PAIRED,

    /** 已连接本机 adbd（shell 身份已校验）。 */
    CONNECTED,

    /** 最近一次操作失败，message 为原因。 */
    FAILED
}

data class SelfAdbState(
    val status: SelfAdbStatus,
    val message: String? = null
)

/**
 * 无线调试自连（自连 ADB）：不依赖电脑、不强制 Shizuku。
 *
 * 首次用 6 位配对码与本机 adbd 配对（mDNS 发现配对端口、通知栏输入
 * 配对码，见 [WirelessAdbPairingService]），之后 mDNS 按本机网卡地址过滤发现连接
 * 端口、只经回环重连，以 shell 身份只执行白名单命令：`id` 校验身份、
 * `pm path <本包名>` 校验连的是本机、给自己 `pm grant
 * WRITE_SECURE_SETTINGS` 支撑无障碍自动恢复。不开放任意 shell。
 *
 * 配对/连接协议（SPAKE2 + TLS）由 libadb-android 实现，mDNS 发现用
 * 其 AdbMdns；本类只做密钥保管、状态与白名单命令。私钥用 Android
 * Keystore 的 AES 密钥加密后存 noBackupFilesDir（不进备份/迁移），
 * 配对码只在内存中短暂使用、不落盘不打日志。
 */
@Singleton
class SelfAdbManager @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<SelfAdbState> = _state.asStateFlow()

    @Volatile
    private var connectionManager: ConnectionManager? = null

    /**
     * 操作互斥：pair/connect/reset 共用同一 ConnectionManager 与状态，
     * 此前无互斥，并发调用会互相 disconnect/改状态。忙时直接拒绝
     * （返回 false），不排队执行过期意图。
     */
    private val operationMutex = Mutex()

    private fun initialState(): SelfAdbState = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
            SelfAdbState(SelfAdbStatus.UNSUPPORTED)
        prefs.getBoolean(KEY_PAIRED, false) -> SelfAdbState(SelfAdbStatus.PAIRED)
        else -> SelfAdbState(SelfAdbStatus.UNPAIRED)
    }

    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val isPaired: Boolean get() = prefs.getBoolean(KEY_PAIRED, false)

    /** 启动前台配对服务（mDNS 搜索 + 通知栏输入配对码）。 */
    fun startPairing() {
        if (!isSupported) return
        if (_state.value.status == SelfAdbStatus.PAIRING) return
        _state.value = SelfAdbState(SelfAdbStatus.PAIRING)
        val intent = Intent(context, WirelessAdbPairingService::class.java)
            .setAction(WirelessAdbPairingService.ACTION_START)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }.onFailure {
            _state.value = SelfAdbState(SelfAdbStatus.FAILED, it.message)
        }
    }

    fun onPairingCancelled() {
        if (_state.value.status == SelfAdbStatus.PAIRING) {
            _state.value = initialState()
        }
    }

    /**
     * 用配对码与本机 adbd 配对。host 固定回环，只连自己；
     * port 为 mDNS 发现或用户手动填写的配对端口。
     */
    suspend fun pair(port: Int, code: String): Boolean {
        if (!operationMutex.tryLock()) return false
        try {
            return pairLocked(port, code)
        } finally {
            operationMutex.unlock()
        }
    }

    private suspend fun pairLocked(port: Int, code: String): Boolean = withContext(Dispatchers.IO) {
        if (!isSupported || port !in 1..65535 || !code.matches(Regex("\\d{6}"))) {
            _state.value = SelfAdbState(SelfAdbStatus.FAILED, "配对端口或配对码无效")
            return@withContext false
        }
        _state.value = SelfAdbState(SelfAdbStatus.PAIRING)
        val ok = runCatching {
            manager().pair(LOOPBACK, port, code)
        }.getOrElse {
            _state.value = SelfAdbState(
                SelfAdbStatus.FAILED,
                "配对失败：${it.message ?: it.javaClass.simpleName}。确认配对弹窗仍打开、码未过期，VPN/代理先关掉再试"
            )
            return@withContext false
        }
        if (ok) {
            prefs.edit().putBoolean(KEY_PAIRED, true).apply()
            _state.value = SelfAdbState(SelfAdbStatus.PAIRED)
        } else {
            _state.value = SelfAdbState(
                SelfAdbStatus.FAILED,
                "配对失败：配对码错误或已过期，重新打开系统配对弹窗获取新码"
            )
        }
        ok
    }

    /**
     * mDNS 发现配对端口（配对弹窗打开期间才有），超时返回 null。
     * 只取端口、连接仍走回环，避免连到局域网其他设备。
     */
    suspend fun discoverPairingPort(timeoutMs: Long = 60_000L): Int? =
        discoverPort(AdbMdns.SERVICE_TYPE_TLS_PAIRING, timeoutMs)

    /**
     * mDNS 发现本机 adbd 端口。只接受通告主机为回环或本机任一网卡
     * 地址的服务：同 Wi-Fi 其他设备（哪怕也装了 hulicode、也开了无线
     * 调试）的通告一律忽略并继续等，绝不取第一个端口就连。多个本机
     * 通告（多网卡）端口一致才接受，不一致视为异常继续等/超时。
     * 返回的端口随后只经回环连接，通告主机本身不作为连接目标。
     */
    private suspend fun discoverPort(serviceType: String, timeoutMs: Long): Int? =
        withContext(Dispatchers.IO) {
            val ownAddresses = ownInterfaceAddresses()
            val foundPort = AtomicInteger(-1)
            val latch = CountDownLatch(1)
            val mdns = AdbMdns(context, serviceType) { hostAddress, discoveredPort ->
                if (discoveredPort <= 0 || hostAddress == null) return@AdbMdns
                if (!isOwnAddress(hostAddress, ownAddresses)) return@AdbMdns
                if (foundPort.compareAndSet(-1, discoveredPort)) {
                    latch.countDown()
                }
                // 已接受本机端口后又来不同端口的本机通告：不覆盖，
                // 后续回环连接 + 强校验会判定对错，错了整单失败不授权。
            }
            try {
                mdns.start()
                // 分段等待响应协程取消：此前 latch.await 一等最长 60 秒，
                // 服务销毁/流程取消也停不下来。
                var remaining = timeoutMs
                while (remaining > 0L) {
                    currentCoroutineContext().ensureActive()
                    val step = minOf(remaining, 200L)
                    if (latch.await(step, TimeUnit.MILLISECONDS)) break
                    remaining -= step
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 发现失败按未找到处理，界面给手动兜底。
            } finally {
                runCatching { mdns.stop() }
            }
            foundPort.get().takeIf { it > 0 }
        }

    /** 本机全部网卡地址（含回环）的规范化集合，mDNS 通告主机比对用。 */
    private fun ownInterfaceAddresses(): Set<String> {
        val addresses = mutableSetOf("127.0.0.1", "::1")
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp) continue
                val inetAddresses = iface.inetAddresses
                while (inetAddresses.hasMoreElements()) {
                    inetAddresses.nextElement().hostAddress
                        ?.substringBefore('%')?.lowercase()
                        ?.let { addresses += it }
                }
            }
        }
        return addresses
    }

    private fun isOwnAddress(host: InetAddress, ownAddresses: Set<String>): Boolean {
        if (host.isLoopbackAddress) return true
        val normalized = host.hostAddress?.substringBefore('%')?.lowercase() ?: return false
        return normalized in ownAddresses
    }

    /**
     * 连接本机 adbd 并给自己授予 WRITE_SECURE_SETTINGS。
     * 白名单：id 校验 shell 身份、pm path 校验本机、pm grant 授权；
     * 校验不通过立即断开不执行写命令。成功与否以调用方
     * checkSelfPermission 复核为准。
     */
    suspend fun connectAndGrantWriteSecureSettings(): Boolean {
        if (!operationMutex.tryLock()) return false
        try {
            return connectAndGrantLocked()
        } finally {
            operationMutex.unlock()
        }
    }

    private suspend fun connectAndGrantLocked(): Boolean =
        withContext(Dispatchers.IO) {
            if (!isSupported || !isPaired) return@withContext false
            val manager = runCatching { manager() }.getOrElse {
                _state.value = SelfAdbState(SelfAdbStatus.FAILED, it.message)
                return@withContext false
            }
            // 绝不用 autoConnect：它取 mDNS 第一个通告的主机直连，
            // 同 Wi-Fi 其他设备可能被连上。先按本机网卡地址过滤发现
            // 连接端口，再只连回环 127.0.0.1（配对同口径）。
            if (manager.isConnected) {
                runCatching { manager.disconnect() }
            }
            val connectPort = discoverPort(
                AdbMdns.SERVICE_TYPE_TLS_CONNECT,
                CONNECT_DISCOVERY_TIMEOUT_MS
            )
            if (connectPort == null) {
                _state.value = SelfAdbState(
                    SelfAdbStatus.FAILED,
                    "没找到本机无线调试连接服务：先开启开发者选项里的无线调试（需连 Wi-Fi），再重试"
                )
                return@withContext false
            }
            val connected = runCatching {
                manager.connect(LOOPBACK, connectPort)
            }.getOrElse {
                _state.value = SelfAdbState(
                    SelfAdbStatus.FAILED,
                    "连接失败：${it.message ?: it.javaClass.simpleName}。确认无线调试已开启并允许当前网络"
                )
                return@withContext false
            }
            if (!connected) {
                _state.value = SelfAdbState(
                    SelfAdbStatus.FAILED,
                    "没找到无线调试连接服务：先开启开发者选项里的无线调试（需连 Wi-Fi），再重试"
                )
                return@withContext false
            }
            // 本机强校验（回环连接已保证连的是本机 adbd，这里再核对
            // shell 身份 + 本包安装路径 + 本机 Android ID 三者）：
            // 只查 uid=2000 与装有同包名不够，同 Wi-Fi 其他装了
            // hulicode 的设备也能通过，故必须叠加回环与设备唯一标识。
            val identity = shell(manager, "id")
            val ownPath = shell(manager, "pm path ${context.packageName}")
            val remoteAndroidId = shell(
                manager, "settings get secure android_id"
            ).trim()
            val localAndroidId = runCatching {
                android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ANDROID_ID
                )
            }.getOrNull().orEmpty()
            val identityOk = identity.contains("uid=2000(shell)")
            val pathOk = ownPath.lines().any { it.startsWith("package:/") }
            val deviceOk = localAndroidId.isNotBlank() &&
                remoteAndroidId.equals(localAndroidId, ignoreCase = true)
            if (!identityOk || !pathOk || !deviceOk) {
                runCatching { manager.disconnect() }
                _state.value = SelfAdbState(
                    SelfAdbStatus.FAILED,
                    "本机校验未通过，已断开，未执行授权命令"
                )
                return@withContext false
            }
            _state.value = SelfAdbState(SelfAdbStatus.CONNECTED)
            val grantOutput = shell(
                manager,
                "pm grant ${context.packageName} " +
                    "android.permission.WRITE_SECURE_SETTINGS"
            )
            // pm grant 校验：输出含异常或权限实际未授予都算失败，
            // 此前忽略输出无条件 return true，界面误报已授权。
            val granted = context.checkSelfPermission(
                android.Manifest.permission.WRITE_SECURE_SETTINGS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val outputFailed = grantOutput.contains("Exception", ignoreCase = true) ||
                grantOutput.contains("Error", ignoreCase = true) ||
                grantOutput.contains("not allowed", ignoreCase = true)
            if (!granted || outputFailed) {
                _state.value = SelfAdbState(
                    SelfAdbStatus.FAILED,
                    "授权未生效：${grantOutput.trim().ifBlank { "pm grant 无输出且权限未授予" }}"
                )
                return@withContext false
            }
            true
        }

    /** 执行一条白名单 shell 命令并读完输出（上限截断、防卡死）。 */
    private suspend fun shell(manager: ConnectionManager, command: String): String {
        // 超时要关 stream 打断阻塞 read：withTimeoutOrNull 取消不了
        // 阻塞 IO，此前超时后读线程与 stream 一直挂着。
        val streamRef = java.util.concurrent.atomic.AtomicReference<java.io.Closeable?>(null)
        val output = withTimeoutOrNull(SHELL_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                runCatching {
                    manager.openStream("shell:$command").also { streamRef.set(it) }.use { stream ->
                        val buffer = ByteArray(4096)
                        val builder = StringBuilder()
                        val input = stream.openInputStream()
                        while (builder.length < MAX_OUTPUT_CHARS) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            builder.append(String(buffer, 0, read, Charsets.UTF_8))
                        }
                        builder.toString()
                    }
                }.getOrDefault("")
            }
        }
        if (output == null) runCatching { streamRef.get()?.close() }
        return output.orEmpty()
    }

    /** 重置配对：删本地密钥与配对标记，下次需重新配对。 */
    fun resetPairing() {
        // 与进行中的 pair/connect 互斥：忙时拒绝，避免删密钥时
        // 另一协程正拿旧 manager 操作。
        if (!operationMutex.tryLock()) return
        try {
            resetPairingLocked()
        } finally {
            operationMutex.unlock()
        }
    }

    private fun resetPairingLocked() {
        runCatching { connectionManager?.disconnect() }
        connectionManager = null
        runCatching { keyFile().delete() }
        runCatching { certFile().delete() }
        runCatching {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                .deleteEntry(KEYSTORE_ALIAS)
        }
        prefs.edit().remove(KEY_PAIRED).apply()
        _state.value = initialState()
    }

    @Synchronized
    private fun manager(): ConnectionManager {
        connectionManager?.let { return it }
        val (privateKey, certificate) = loadOrCreateIdentity()
        return ConnectionManager(privateKey, certificate).also {
            connectionManager = it
        }
    }

    private class ConnectionManager(
        private val privateKey: PrivateKey,
        private val certificate: Certificate
    ) : AbsAdbConnectionManager() {
        init {
            setApi(Build.VERSION.SDK_INT)
            setTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

        override fun getPrivateKey(): PrivateKey = privateKey
        override fun getCertificate(): Certificate = certificate
        override fun getDeviceName(): String = DEVICE_NAME
    }

    // ---- ADB 身份密钥：RSA 密钥对 + 自签证书，私钥 Keystore 加密落盘 ----

    private fun identityDir(): File =
        File(context.noBackupFilesDir, "selfadb").apply { mkdirs() }

    private fun keyFile(): File = File(identityDir(), "adb_key.enc")
    private fun certFile(): File = File(identityDir(), "adb_cert.der")

    private fun loadOrCreateIdentity(): Pair<PrivateKey, Certificate> {
        val keyFile = keyFile()
        val certFile = certFile()
        if (keyFile.exists() && certFile.exists()) {
            runCatching {
                val pkcs8 = decryptKey(keyFile.readBytes())
                val privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                val certificate = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                return privateKey to certificate
            }
            // 密钥损坏/被系统清掉时重新生成，旧配对随之失效需重新配对。
            prefs.edit().remove(KEY_PAIRED).apply()
        }
        val keyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(2048)
        }.generateKeyPair()
        val certificate = selfSignedCertificate(keyPair)
        keyFile.writeBytes(encryptKey(keyPair.private.encoded))
        certFile.writeBytes(certificate.encoded)
        return keyPair.private to certificate
    }

    private fun selfSignedCertificate(
        keyPair: java.security.KeyPair
    ): Certificate {
        val provider = BouncyCastleProvider()
        val name = X500Name("CN=hulicode")
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.valueOf(now),
            Date(now - DAY_MS),
            Date(now + CERT_VALIDITY_MS),
            name,
            SubjectPublicKeyInfo.getInstance(keyPair.public.encoded)
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(provider)
            .build(keyPair.private)
        return JcaX509CertificateConverter()
            .setProvider(provider)
            .getCertificate(builder.build(signer))
    }

    private fun keystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        return KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE
        ).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    private fun encryptKey(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun decryptKey(stored: ByteArray): ByteArray {
        val iv = stored.copyOfRange(0, GCM_IV_BYTES)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(
            Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, iv)
        )
        return cipher.doFinal(stored.copyOfRange(GCM_IV_BYTES, stored.size))
    }

    private companion object {
        const val PREFS_NAME = "self_adb"
        const val KEY_PAIRED = "paired"
        const val LOOPBACK = "127.0.0.1"
        const val DEVICE_NAME = "hulicode"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEYSTORE_ALIAS = "hulicode_selfadb_key"
        const val AES_GCM = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val CONNECT_TIMEOUT_SECONDS = 10L
        const val CONNECT_DISCOVERY_TIMEOUT_MS = 15_000L
        const val SHELL_TIMEOUT_MS = 15_000L
        const val MAX_OUTPUT_CHARS = 8_192
        const val DAY_MS = 86_400_000L
        const val CERT_VALIDITY_MS = 100L * 365 * DAY_MS
    }
}
