package io.github.a13e300.ksuwebui

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.topjohnwu.superuser.nio.FileSystemManager
import io.github.a13e300.ksuwebui.services.FileSystemService
import io.github.a13e300.ksuwebui.ui.MonetColorsProvider
import io.github.a13e300.ksuwebui.webui.WebUIState
import io.github.a13e300.ksuwebui.webui.initWebView
import io.github.a13e300.ksuwebui.webui.injectEruda
import io.github.a13e300.ksuwebui.webui.isWebDebuggingEnabled
import io.github.a13e300.ksuwebui.webui.prepareWebView
import io.github.a13e300.ksuwebui.webui.setupWebUIScreen

@SuppressLint("SetJavaScriptEnabled")
class WebUIActivity : ComponentActivity(), FileSystemService.Listener {

    private val webUIState = WebUIState()
    internal lateinit var fileChooserLauncher: ActivityResultLauncher<Intent>

    private var localNetworkPermissionRequested = false
    private var reloadOnLocalNetworkResume = false
    private var pendingLocalNetworkLoad: (() -> Unit)? = null
    private var pendingLocalNetworkUrl: String? = null

    private val localNetworkPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isDestroyed || isFinishing) return@registerForActivityResult

        val initialLoad = pendingLocalNetworkLoad
        pendingLocalNetworkLoad = null

        if (initialLoad != null) {
            if (isGranted) {
                pendingLocalNetworkUrl = null
                reloadOnLocalNetworkResume = false
            } else {
                reloadOnLocalNetworkResume = true
            }
            initialLoad()
            return@registerForActivityResult
        }

        if (isGranted) {
            reloadOnLocalNetworkResume = false
            val targetUrl = pendingLocalNetworkUrl
            pendingLocalNetworkUrl = null
            reloadWebView(targetUrl)
        } else {
            reloadOnLocalNetworkResume = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val webView = webUIState.webView
                if (webView?.canGoBack() == true) {
                    webView.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })

        MonetColorsProvider.updateCss(this)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        val progressLayout = FrameLayout(this).apply {
            addView(CircularProgressIndicator(this@WebUIActivity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            })
        }
        setContentView(progressLayout)

        fileChooserLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val uris: Array<Uri>? = when (result.resultCode) {
                RESULT_OK -> result.data?.let { data ->
                    when {
                        data.clipData != null -> {
                            Array(data.clipData!!.itemCount) { i ->
                                data.clipData!!.getItemAt(i).uri // Multiple files
                            }
                        }

                        data.data != null -> {
                            arrayOf(data.data!!)
                        } // Single file
                        else -> null
                    }
                }

                else -> null
            }
            webUIState.filePathCallback?.onReceiveValue(uris)
            webUIState.filePathCallback = null
        }

        if (prepareWebView(webUIState)) {
            val container = FrameLayout(this@WebUIActivity)
            setupWebUIScreen(webUIState, container)
            updateTaskDescription()
            if (webUIState.remoteUrl != null) {
                initWebView(null, webUIState)
            } else {
                FileSystemService.start(this@WebUIActivity)
            }
        }
    }

    private fun updateTaskDescription() {
        val name = webUIState.moduleName
        if (name.isNotEmpty()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                setTaskDescription(ActivityManager.TaskDescription(name))
            } else {
                val taskDescription = ActivityManager.TaskDescription.Builder().setLabel(name).build()
                setTaskDescription(taskDescription)
            }
        }
    }

    override fun onServiceAvailable(fs: FileSystemManager) {
        initWebView(fs, webUIState)
    }

    override fun onLaunchFailed() {
        Toast.makeText(this, R.string.please_grant_root, Toast.LENGTH_SHORT).show()
        finish()
    }

    fun enableEdgeToEdge(enable: Boolean = true) {
        runOnUiThread {
            if (enable) {
                (this as ComponentActivity).enableEdgeToEdge()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            webUIState.isEdgeToEdgeEnabled = enable
            val container = webUIState.webView?.parent as? android.view.View
            container?.let { ViewCompat.requestApplyInsets(it) }

            if (enable) {
                webUIState.webView?.evaluateJavascript(webUIState.insets.js, null)
            }
        }
    }

    internal fun hasLocalNetworkPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
    }

    internal fun loadWithLocalNetworkPermission(url: String, loadAction: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            hasLocalNetworkPermission() ||
            localNetworkPermissionRequested
        ) {
            loadAction()
            return
        }
        localNetworkPermissionRequested = true
        pendingLocalNetworkUrl = url
        pendingLocalNetworkLoad = loadAction
        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    internal fun requestLocalNetworkPermission(failingMainFrameUrl: String?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            hasLocalNetworkPermission()
        ) {
            return
        }
        if (failingMainFrameUrl != null) {
            pendingLocalNetworkUrl = failingMainFrameUrl
        }
        if (localNetworkPermissionRequested) {
            return
        }
        localNetworkPermissionRequested = true
        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    private fun reloadWebView(failingMainFrameUrl: String?) {
        val webView = webUIState.webView ?: return
        if (failingMainFrameUrl != null && webView.url != failingMainFrameUrl) {
            webView.loadUrl(failingMainFrameUrl)
        } else {
            webView.reload()
        }
    }

    override fun onResume() {
        super.onResume()
        var reloaded = false
        if (reloadOnLocalNetworkResume && hasLocalNetworkPermission()) {
            reloadOnLocalNetworkResume = false
            val targetUrl = pendingLocalNetworkUrl
            pendingLocalNetworkUrl = null
            reloadWebView(targetUrl)
            reloaded = true
        }
        val webView = webUIState.webView
        if (webView != null) {
            val enableWebDebugging = isWebDebuggingEnabled()
            WebView.setWebContentsDebuggingEnabled(enableWebDebugging)
            if (enableWebDebugging && !reloaded && webUIState.isPageFinished) {
                webView.evaluateJavascript("Boolean(window.eruda)") { result ->
                    if (!isDestroyed && !isFinishing && webUIState.webView === webView && result == "false") {
                        injectEruda(webView)
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        webUIState.webView?.settings?.textZoom = (newConfig.fontScale * 100).toInt()
        MonetColorsProvider.updateCss(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        FileSystemService.removeListener(this)
        pendingLocalNetworkLoad = null
        pendingLocalNetworkUrl = null
        reloadOnLocalNetworkResume = false
        webUIState.filePathCallback?.onReceiveValue(null)
        webUIState.filePathCallback = null
        webUIState.downloadInterface?.destroy()
        webUIState.downloadInterface = null
        webUIState.webViewInterface?.destroy()
        webUIState.webViewInterface = null
        webUIState.webView?.destroy()
        webUIState.webView = null
    }
}
