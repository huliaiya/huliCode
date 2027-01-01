package com.hulicode.feature.editor.presentation.component

import android.net.Uri
import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import com.hulicode.R
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.runIsolatedCallback
import com.hulicode.feature.editor.presentation.MarkdownPreviewViewModel
import java.io.ByteArrayInputStream
import kotlin.coroutines.CoroutineContext

/**
 * Markdown 预览页：用 WebView 渲染完整 Markdown（含内嵌 HTML），还原 GitHub 观感。
 *
 * 预览页里的本地文件链接会像浏览器一样就地导航过去（Markdown 目标由 [MarkdownPreviewViewModel] 渲染成新预览页）；
 * 返回键优先回退 WebView 历史、到头再退出预览；外部链接不跳转。
 *
 * 与聊天区的 Compose 渲染是两条独立路径，互不影响。
 */
@Composable
internal fun MarkdownPreviewWebView(
    text: String,
    path: String,
    execution: CoroutineContext,
    onExitPreview: () -> Unit,
    backHandlerEnabled: Boolean = true,
    modifier: Modifier = Modifier,
    viewModel: MarkdownPreviewViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val bgColor = if (dark) BG_DARK else BG_LIGHT
    val exitPreview by rememberUpdatedState(onExitPreview)
    var webViewEpoch by remember { mutableIntStateOf(0) }

    val webView = remember(webViewEpoch, execution) {
        // WebView provider 缺失/损坏（MissingWebViewPackageException 等）时
        // 构造抛 Exception：隔离为 null 并退出预览，不让打开 Markdown 崩进程；
        // Error 仍上抛。
        runCatchingNonFatal {
        val assetLoader = viewModel.assetLoader(execution)
        val themedContext = ContextThemeWrapper(context, webViewThemeRes(dark))
        WebView(themedContext).apply {
            settings.javaScriptEnabled = true
            // 页面只经 assetLoader 取资源，不暴露本地文件系统
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.safeBrowsingEnabled = true
            settings.domStorageEnabled = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            setBackgroundColor(bgColor)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    // 非协程回调隔离，兜底必须 fail-closed 返回 403：
                    // 返回 null 会放行远程子资源读工作区文件。Error 上抛。
                    return runIsolatedCallback("Markdown 预览 shouldInterceptRequest", forbiddenResponse()) {
                    val response = assetLoader.shouldInterceptRequest(request.url)
                    if (response != null) return@runIsolatedCallback response
                    // 未被 assetLoader 应答的请求：预览页在 appassets 同源下运行，
                    // 远程脚本/样式/iframe/fetch 一旦放行就能读 /local/ 工作区文件。
                    // 只放行 https 图片/媒体（README 徽章图），其余一律 403；
                    // Sec-Fetch-Dest 缺失时无法区分脚本与图片，按拒绝处理。
                    val dest = request.requestHeaders.entries
                        .firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }?.value
                    val allowed = request.url.scheme.equals("https", ignoreCase = true) &&
                        dest?.lowercase() in setOf("image", "video", "audio")
                    if (allowed) return@runIsolatedCallback null
                    FileLogger.v(TAG, "预览远程子资源已拦截: ${request.url} dest=$dest")
                    forbiddenResponse()
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    // 隔离兜底 true = 拦下导航（fail-closed），Error 上抛。
                    return runIsolatedCallback("Markdown 预览 shouldOverrideUrlLoading", true) {
                    val url = request.url
                    // 页内锚点（#xxx）：仅 fragment 变化、path 与当前页面一致，放行交给 WebView 滚动
                    if (url.fragment != null && url.path == view.url?.let { Uri.parse(it).path }) {
                        return@runIsolatedCallback false
                    }
                    // 指向工作区的文件链接放行，让 WebView 就地导航（Markdown 由 assetLoader 渲染成预览页）
                    if (viewModel.containerPathForUrl(url) != null) return@runIsolatedCallback false
                    // 其余（外链等）一律拦下
                    true
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    // 隔离兜底 true = 已处理渲染进程退出（返回 false 系统会杀进程）。
                    return runIsolatedCallback("Markdown 预览 onRenderProcessGone", true) {
                    FileLogger.e(TAG, "Markdown 预览渲染进程退出: didCrash=${detail?.didCrash()}")
                    (view?.parent as? ViewGroup)?.removeView(view)
                    runCatchingNonFatal { view?.destroy() }
                    if (webViewEpoch < 1) {
                        webViewEpoch += 1
                    } else {
                        exitPreview()
                    }
                    true
                    }
                }
            }
        }
        }.onFailure { FileLogger.e(TAG, "Markdown 预览 WebView 创建失败，退出预览", it) }
            .getOrNull()
    }

    if (webView == null) {
        LaunchedEffect(Unit) { exitPreview() }
        return
    }

    // WebView 的 isLightTheme 由上下文主题决定，深色切换时同步更新，避免滚动条等控件配色不匹配。
    LaunchedEffect(webView, dark) {
        (webView.context as? ContextThemeWrapper)?.setTheme(webViewThemeRes(dark))
        webView.setBackgroundColor(bgColor)
    }

    DisposableEffect(webView) {
        onDispose { runCatchingNonFatal { webView.destroy() } }
    }

    LaunchedEffect(webView, text, path, dark) {
        // loadDataWithBaseURL 在渲染进程已退出时可抛 Exception：隔离只记日志，
        // onRenderProcessGone 会负责重建/退出。取消与 Error 仍上抛。
        runCatchingNonFatal {
            val html = viewModel.buildHtml(text, dark)
            webView.loadDataWithBaseURL(viewModel.baseUrl(path, execution), html, "text/html", "utf-8", null)
        }.onFailure { FileLogger.e(TAG, "Markdown 预览加载失败", it) }
    }

    BackHandler(enabled = backHandlerEnabled) {
        runIsolatedCallback("Markdown 预览返回键", Unit) {
            if (webView.canGoBack()) webView.goBack() else exitPreview()
        }
    }

    androidx.compose.runtime.key(webView) {
        AndroidView(factory = { webView }, modifier = modifier)
    }
}

/** 预览子资源拦截的统一 403 响应（隔离兜底与正常拦截共用，fail-closed）。 */
private fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain", "utf-8", 403, "Forbidden",
    mapOf("Cache-Control" to "no-store"),
    ByteArrayInputStream(ByteArray(0))
)

private fun webViewThemeRes(dark: Boolean): Int =
    if (dark) R.style.Theme_HuliCode_WebView_Dark else R.style.Theme_HuliCode_WebView

private const val BG_DARK = 0xFF0D1117.toInt()
private const val BG_LIGHT = 0xFFFFFFFF.toInt()
private const val TAG = "MarkdownPreview"
