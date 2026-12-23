package com.hulicode.init

import com.hulicode.AIEditorApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.common.SecurityUtils
import java.security.Provider
import java.security.Security

/** 注册完整版 BouncyCastle，供远程 SSH 的 sshj 使用。 */
class BouncyCastleInitStep(private val appScope: CoroutineScope) : AppInitStep {
    override fun execute(app: AIEditorApp) {
        // 注册完整版 BouncyCastle 放后台 IO 协程，避免在主线程加载大量密码学类阻塞首屏；
        // 远程 SSH 初始化会 awaitReady，避免 sshj 在 provider 就绪前抢先锁定系统 BC。
        started = true
        appScope.launch(Dispatchers.IO) {
            try {
                registerBouncyCastle()
            } finally {
                ready.complete(Unit)
            }
        }
    }

    /**
     * 用独立名称注册完整版 BouncyCastle，供 sshj 的 X25519/ECDSA 等算法使用。
     *
     * 不能移除或覆盖 Android 系统的 `BC` provider：系统 TLS/证书校验可能依赖它，
     * 移除后首次 HTTPS 请求会出现证书链或 TLS 初始化异常。这里复制 BC 的服务表到
     * 自定义名称，再把 sshj 固定到该名称，系统 provider 保持不动。
     */
    private fun registerBouncyCastle() {
        if (Security.getProvider(PROVIDER_NAME) == null) {
            val bundled = org.bouncycastle.jce.provider.BouncyCastleProvider()
            Security.addProvider(RenamedProvider(PROVIDER_NAME, bundled))
        }
        if (Security.getProvider(PROVIDER_NAME) != null) {
            SecurityUtils.setSecurityProvider(PROVIDER_NAME)
        }
    }

    @Suppress("DEPRECATION")
    private class RenamedProvider(name: String, delegate: Provider) : Provider(
        name,
        1.0,
        "HuliCode bundled BouncyCastle provider"
    ) {
        init {
            putAll(delegate)
        }
    }

    companion object {
        private const val PROVIDER_NAME = "HuliBC"
        private val ready = CompletableDeferred<Unit>()
        @Volatile private var started = false

        /** 远程 SSH 建立连接前等待 BouncyCastle 注册完成（仅当初始化步骤已启动时等待）。 */
        suspend fun awaitReady() {
            if (!started) return
            withTimeoutOrNull(3_000) { ready.await() }
        }
    }
}
