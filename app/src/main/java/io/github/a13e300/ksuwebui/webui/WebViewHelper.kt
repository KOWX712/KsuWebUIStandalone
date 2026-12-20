package io.github.a13e300.ksuwebui.webui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.InetAddresses
import android.net.Uri
import android.os.Build
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import androidx.webkit.WebViewAssetLoader
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.topjohnwu.superuser.nio.FileSystemManager
import io.github.a13e300.ksuwebui.BuildConfig
import io.github.a13e300.ksuwebui.WebUIActivity
import io.github.a13e300.ksuwebui.databinding.DialogJsPromptBinding
import io.github.a13e300.ksuwebui.services.AppInfo
import io.github.a13e300.ksuwebui.services.AppList
import io.github.a13e300.ksuwebui.ui.MonetColorsProvider
import io.github.a13e300.ksuwebui.util.AppIconUtil
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.Locale

private const val WEB_DOMAIN = "mui.kernelsu.org"
private const val KSU_SCHEME = "ksu"
private const val ICON_HOST = "icon"
private const val ERR_LOCAL_NETWORK_PERMISSION_MISSING = "ERR_LOCAL_NETWORK_PERMISSION_MISSING"

private fun loadDownloadJs(context: Context): String = runCatching {
    context.assets.open("webview/download.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
}.getOrDefault("")

private fun loadErudaJs(context: Context): String = runCatching {
    context.assets.open("eruda.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
}.getOrDefault("")

internal fun Context.isWebDebuggingEnabled(): Boolean {
    return getSharedPreferences("settings", Context.MODE_PRIVATE)
        .getBoolean("enable_web_debugging", BuildConfig.DEBUG)
}

internal fun Context.injectEruda(view: WebView?) {
    if (view == null) return
    val erudaJs = loadErudaJs(this)
    if (erudaJs.isEmpty()) return
    view.evaluateJavascript(
        "if (!window.eruda) {\n$erudaJs\nif (window.eruda) { window.eruda.init(); }\n}",
        null
    )
}

internal fun webUIApps(): List<AppInfo> = runBlocking {
    AppList.loadApps(useCache = true)
}

fun WebUIActivity.prepareWebView(state: WebUIState): Boolean {
    val remoteUrl = intent.getStringExtra("url")
    if (remoteUrl != null) {
        state.remoteUrl = remoteUrl
        state.moduleName = remoteUrl
        return true
    }

    val moduleId = intent.getStringExtra("id")
    if (moduleId == null) {
        finish()
        return false
    }
    state.moduleName = intent.getStringExtra("name") ?: moduleId
    state.moduleDir = "/data/adb/modules/$moduleId"
    return true
}

fun WebUIActivity.initWebView(fs: FileSystemManager?, state: WebUIState) {
    val assetLoader = if (state.remoteUrl == null && fs != null) {
        val webRoot = File("${state.moduleDir}/webroot")
        WebViewAssetLoader.Builder()
            .setDomain(WEB_DOMAIN)
            .addPathHandler(
                "/",
                RemoteFsPathHandler(
                    this,
                    webRoot,
                    fs,
                    { state.insets },
                    { enable -> enableEdgeToEdge(enable) }
                )
            )
            .build()
    } else {
        null
    }

    state.webView?.apply {
        val webViewInterface = WebViewInterface(state)
        val downloadInterface = WebUIDownloadInterface(state)
        state.webViewInterface = webViewInterface
        state.downloadInterface = downloadInterface

        addJavascriptInterface(webViewInterface, "ksu")
        addJavascriptInterface(downloadInterface, "ksu_download")
        setDownloadListener { url, _, _, _, _ ->
            val fileName = runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
            downloadInterface.downloadUrl(url, fileName)
        }
        setWebViewClient(createWebViewClient(state, assetLoader))
        webChromeClient = createWebChromeClient(state)
        val targetUrl = state.remoteUrl ?: "https://$WEB_DOMAIN/index.html"
        val performLoad = {
            loadUrl(targetUrl)
            evaluateJavascript(loadDownloadJs(context), null)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            state.remoteUrl != null &&
            !hasLocalNetworkPermission() &&
            isLocalNetworkUrl(targetUrl)
        ) {
            loadWithLocalNetworkPermission(targetUrl, performLoad)
        } else {
            performLoad()
        }
    }
}

private fun WebUIActivity.createWebViewClient(
    state: WebUIState,
    assetLoader: WebViewAssetLoader?,
): WebViewClient {
    return object : WebViewClient() {
        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest
        ): WebResourceResponse? {
            val url = request.url

            // Handle ksu://icon/[packageName] to serve app icon via WebView
            if (url.scheme.equals(KSU_SCHEME, ignoreCase = true) && url.host.equals(ICON_HOST, ignoreCase = true)) {
                val packageName = url.path?.substring(1)
                if (!packageName.isNullOrEmpty()) {
                    val icon = AppIconUtil.loadAppIconSync(this@createWebViewClient, packageName, 512)
                    if (icon != null) {
                        val stream = ByteArrayOutputStream()
                        icon.compress(Bitmap.CompressFormat.PNG, 100, stream)
                        return WebResourceResponse(
                            "image/png", null, 200, "OK",
                            mapOf("Access-Control-Allow-Origin" to "*"),
                            ByteArrayInputStream(stream.toByteArray())
                        )
                    }
                }
            }

            if (assetLoader != null) {
                assetLoader.shouldInterceptRequest(url)?.let { return it }
            } else if (url.host == WEB_DOMAIN) {
                val path = url.path?.removePrefix("/") ?: ""
                if (path == "internal/insets.css") {
                    MonetColorsProvider.updateCss(this@createWebViewClient)
                    enableEdgeToEdge(true)
                    val css = state.insets.css
                    return WebResourceResponse(
                        "text/css", "utf-8",
                        ByteArrayInputStream(css.toByteArray(Charsets.UTF_8))
                    )
                }
                if (path == "internal/colors.css") {
                    val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                    val enableMonet = prefs.getBoolean("enable_monet", true)
                    val css = if (enableMonet) MonetColorsProvider.getColorsCss() else ""
                    return WebResourceResponse(
                        "text/css", "utf-8",
                        ByteArrayInputStream(css.toByteArray(Charsets.UTF_8))
                    )
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                !hasLocalNetworkPermission() &&
                isLocalNetworkUri(url)
            ) {
                val failingMainFrameUrl = if (request.isForMainFrame) url.toString() else null
                view.post {
                    requestLocalNetworkPermission(failingMainFrameUrl)
                }
            }

            return null
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            super.onReceivedError(view, request, error)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                error.description?.toString()?.contains(ERR_LOCAL_NETWORK_PERMISSION_MISSING) == true
            ) {
                requestLocalNetworkPermission(
                    failingMainFrameUrl = if (request.isForMainFrame) request.url?.toString() else null
                )
            }
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            state.isPageFinished = false
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            state.isPageFinished = true
            if (isWebDebuggingEnabled()) {
                injectEruda(view)
            }
            view?.evaluateJavascript(loadDownloadJs(this@createWebViewClient), null)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            // Re-inject after in-page navigations; download.js guards against double injection.
            view?.evaluateJavascript(loadDownloadJs(this@createWebViewClient), null)
            super.doUpdateVisitedHistory(view, url, isReload)
        }
    }
}

private fun WebUIActivity.createWebChromeClient(state: WebUIState): WebChromeClient {
    return object : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            state.filePathCallback?.onReceiveValue(null)
            state.filePathCallback = filePathCallback
            val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                if (intent.type?.startsWith(".") == true) {
                    intent.type = "*/*"
                }
            }

            if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            try {
                fileChooserLauncher.launch(intent)
            } catch (_: ActivityNotFoundException) {
                state.filePathCallback?.onReceiveValue(null)
                state.filePathCallback = null
                return false
            }
            return true
        }

        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            MaterialAlertDialogBuilder(this@createWebChromeClient)
                .setTitle("Alert")
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                .setOnCancelListener { result?.cancel() }
                .show()
            return true
        }

        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            MaterialAlertDialogBuilder(this@createWebChromeClient)
                .setTitle("Confirm")
                .setMessage(message)
                .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                .setOnCancelListener { result?.cancel() }
                .show()
            return true
        }

        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
            val binding = DialogJsPromptBinding.inflate(layoutInflater)
            binding.input.setText(defaultValue)

            MaterialAlertDialogBuilder(this@createWebChromeClient)
                .setTitle("Prompt")
                .setMessage(message)
                .setView(binding.root)
                .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm(binding.input.text.toString()) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                .setOnCancelListener { result?.cancel() }
                .show()
            return true
        }
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
internal fun isLocalNetworkUrl(url: String): Boolean {
    val uri = runCatching { url.toUri() }.getOrNull() ?: return false
    return isLocalNetworkUri(uri)
}

@RequiresApi(Build.VERSION_CODES.Q)
internal fun isLocalNetworkUri(uri: Uri): Boolean {
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https" && scheme != "ws" && scheme != "wss") {
        return false
    }
    val host = uri.host ?: return false
    return isLocalNetworkHost(host)
}

@RequiresApi(Build.VERSION_CODES.Q)
internal fun isLocalNetworkHost(rawHost: String): Boolean {
    val unbracketed = rawHost.trim().removePrefix("[").removeSuffix("]")
    if (unbracketed.isEmpty()) return false

    // Handle percent-encoded or raw IPv6 zone IDs (e.g. fe80::1%25wlan0 or fe80::1%wlan0)
    val ipCandidate = unbracketed.substringBefore('%')
    if (InetAddresses.isNumericAddress(ipCandidate)) {
        return isLocalNetworkAddress(InetAddresses.parseNumericAddress(ipCandidate))
    }

    val normalizedHost = unbracketed.trimEnd('.').lowercase(Locale.ROOT)
    return !(normalizedHost.isEmpty() || normalizedHost == "localhost" || normalizedHost.endsWith(".localhost")) && (normalizedHost == "local" ||
            normalizedHost.endsWith(".local") ||
            normalizedHost == "home.arpa" ||
            normalizedHost.endsWith(".home.arpa") ||
            normalizedHost.endsWith(".lan") ||
            !normalizedHost.contains('.'))
}

private fun isLocalNetworkAddress(address: InetAddress): Boolean {
    val bytes = address.address
    return when (bytes.size) {
        4 -> isLocalNetworkIpv4(bytes, 0)
        16 -> isLocalNetworkIpv6(bytes)
        else -> false
    }
}

private fun isLocalNetworkIpv4(bytes: ByteArray, offset: Int): Boolean {
    val b0 = bytes[offset].toInt() and 0xFF
    val b1 = bytes[offset + 1].toInt() and 0xFF
    val b2 = bytes[offset + 2].toInt() and 0xFF
    val b3 = bytes[offset + 3].toInt() and 0xFF
    return when (b0) {
        10 -> true // 10.0.0.0/8 (RFC 1918)
        172 if b1 in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
        192 if b1 == 168 -> true // 192.168.0.0/16 (RFC 1918)
        169 if b1 == 254 -> true // 169.254.0.0/16 (link-local)
        100 if b1 in 64..127 -> true // 100.64.0.0/10 (CGNAT)
        in 224..239 -> true // 224.0.0.0/4 (multicast)
        255 if b1 == 255 && b2 == 255 && b3 == 255 -> true // broadcast
        else -> false
    }
}

private fun isLocalNetworkIpv6(bytes: ByteArray): Boolean {
    // IPv4-mapped IPv6 (::ffff:0:0/96)
    var isIpv4Mapped = true
    for (i in 0 until 10) {
        if (bytes[i].toInt() != 0) {
            isIpv4Mapped = false
            break
        }
    }
    if (isIpv4Mapped && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
        return isLocalNetworkIpv4(bytes, 12)
    }

    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return when {
        (b0 and 0xFE) == 0xFC -> true // fc00::/7 (unique local)
        b0 == 0xFE && (b1 and 0xC0) == 0x80 -> true // fe80::/10 (link-local)
        b0 == 0xFF -> true // ff00::/8 (multicast)
        else -> false
    }
}
