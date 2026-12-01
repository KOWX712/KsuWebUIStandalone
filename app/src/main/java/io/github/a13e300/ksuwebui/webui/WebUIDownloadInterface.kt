package io.github.a13e300.ksuwebui.webui

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import io.github.a13e300.ksuwebui.R
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * JS bridge used by the injected assets/webview/download.js.
 *
 * HTTP(S) links are handed to the system DownloadManager. Bytes that only exist inside
 * the WebView (blob:/data: URLs) cannot be passed to DownloadManager (it only accepts
 * HTTP(S) source URIs), so those are streamed straight into the system Downloads
 * collection with no custom downloader service or HTTP client.
 */
class WebUIDownloadInterface(private val state: WebUIState) {
    private data class PendingDownload(
        val fileName: String,
        val target: WebUIDownloadTarget,
        val output: OutputStream,
    )

    private val pending = ConcurrentHashMap<String, PendingDownload>()

    private val context: Context? get() = state.webView?.context
    private val notificationManager: NotificationManager?
        get() = context?.getSystemService(NotificationManager::class.java)

    private var notificationSequence = 0
    private fun nextNotificationId(): Int = NOTIFICATION_ID_BASE + (notificationSequence++ % 100000)

    companion object {
        private const val TAG = "WebUIDownload"
        private const val CHANNEL_ID = "webui_download"
        private const val NOTIFICATION_ID_BASE = 200000
    }

    @JavascriptInterface
    fun openExternal(url: String) {
        val ctx = context ?: return
        val uri = runCatching { url.toUri() }.getOrNull() ?: return
        if (uri.scheme != "http" && uri.scheme != "https") return

        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.e(TAG, "Failed to open $url", it) }
    }

    /**
     * Hand a regular HTTP(S) download link to the system download manager.
     */
    @JavascriptInterface
    fun downloadUrl(url: String, fileName: String?) {
        val ctx = context ?: return
        val uri = runCatching { url.toUri() }.getOrNull() ?: return
        if (uri.scheme != "http" && uri.scheme != "https") {
            openExternal(url)
            return
        }

        val name = sanitizeWebUIDownloadFileName(fileName)
        val mimeType = resolveDownloadMimeType(name, null)
        runCatching {
            val request = DownloadManager.Request(uri)
                .setTitle(name)
                .setDescription(name)
                .setMimeType(mimeType)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(true)
            ctx.getSystemService(DownloadManager::class.java).enqueue(request)
        }.onFailure {
            Log.e(TAG, "Failed to enqueue system download for $url", it)
            openExternal(url)
        }
    }

    /**
     * Save a small blob that was fully read into a base64 string by download.js.
     */
    @JavascriptInterface
    fun save(base64: String, fileName: String?) {
        val ctx = context ?: return
        val name = sanitizeWebUIDownloadFileName(fileName)
        val mimeType = resolveDownloadMimeType(name, null)
        val notificationId = nextNotificationId()

        val target = createDownloadTarget(ctx, name, mimeType)
        val output = target?.openOutput()
        if (target == null || output == null) {
            target?.discard()
            Log.e(TAG, "Failed to create download target for $name")
            notifyFailed(ctx, notificationId, name)
            return
        }

        val success = runCatching {
            output.use { it.write(Base64.decode(base64, Base64.DEFAULT)) }
            target.publish()
        }.isSuccess

        if (success) {
            notifyCompleted(ctx, notificationId, name, target.uri)
            postToast(ctx.getString(R.string.webui_download_complete, name))
        } else {
            target.discard()
            notifyFailed(ctx, notificationId, name)
            postToast(ctx.getString(R.string.webui_download_failed, name))
        }
    }

    /**
     * Start a streaming download for a large blob. The returned id is passed back by
     * download.js to [writeDownloadChunk] and finally to [completeChunkedDownload].
     */
    @JavascriptInterface
    fun startChunkedDownload(fileName: String?, mimeType: String?): String {
        val ctx = context ?: return ""
        val name = sanitizeWebUIDownloadFileName(fileName)
        val resolvedMime = resolveDownloadMimeType(name, mimeType)

        val target = createDownloadTarget(ctx, name, resolvedMime)
        val output = target?.openOutput()
        if (target == null || output == null) {
            target?.discard()
            Log.e(TAG, "Failed to create chunked download target for $name")
            return ""
        }

        val id = UUID.randomUUID().toString()
        pending[id] = PendingDownload(name, target, output)
        return id
    }

    @JavascriptInterface
    fun writeDownloadChunk(id: String, base64Chunk: String): Boolean {
        val download = pending[id] ?: return false
        return synchronized(download) {
            runCatching {
                download.output.write(Base64.decode(base64Chunk, Base64.DEFAULT))
                true
            }.getOrElse {
                Log.e(TAG, "Failed to write chunk for $id", it)
                false
            }
        }
    }

    @JavascriptInterface
    fun completeChunkedDownload(id: String): Boolean {
        val download = pending.remove(id) ?: return false
        val ctx = context
        val notificationId = nextNotificationId()

        val success = runCatching {
            synchronized(download) {
                download.output.flush()
                download.output.close()
            }
            download.target.publish()
        }.isSuccess

        if (success) {
            if (ctx != null) {
                notifyCompleted(ctx, notificationId, download.fileName, download.target.uri)
                postToast(ctx.getString(R.string.webui_download_complete, download.fileName))
            }
        } else {
            download.target.discard()
            if (ctx != null) {
                notifyFailed(ctx, notificationId, download.fileName)
                postToast(ctx.getString(R.string.webui_download_failed, download.fileName))
            }
        }
        return success
    }

    @JavascriptInterface
    fun cancelChunkedDownload(id: String) {
        val download = pending.remove(id) ?: return
        runCatching {
            synchronized(download) { download.output.close() }
        }
        download.target.discard()
    }

    fun destroy() {
        pending.keys.toList().forEach { cancelChunkedDownload(it) }
    }

    private fun ensureNotificationChannel(context: Context) {
        notificationManager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.webui_download_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
    }

    private fun notifyCompleted(context: Context, id: Int, fileName: String, contentUri: Uri?) {
        ensureNotificationChannel(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.webui_download_complete_title))
            .setContentText(context.getString(R.string.webui_download_complete, fileName))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)

        if (contentUri != null) {
            val openIntent = Intent.createChooser(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, resolveDownloadMimeType(fileName, null))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                context.getString(R.string.webui_download_open),
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val pendingIntent = PendingIntent.getActivity(
                context,
                id,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(pendingIntent)
            builder.addAction(android.R.drawable.ic_menu_view, context.getString(R.string.webui_download_open), pendingIntent)
        }
        notificationManager?.notify(id, builder.build())
    }

    private fun notifyFailed(context: Context, id: Int, fileName: String) {
        ensureNotificationChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.webui_download_failed_title))
            .setContentText(context.getString(R.string.webui_download_failed, fileName))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .build()
        notificationManager?.notify(id, notification)
    }

    private fun postToast(message: String) {
        state.webView?.post {
            Toast.makeText(context ?: return@post, message, Toast.LENGTH_SHORT).show()
        }
    }
}
