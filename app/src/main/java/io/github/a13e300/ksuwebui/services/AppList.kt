package io.github.a13e300.ksuwebui.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.topjohnwu.superuser.ipc.RootService
import io.github.a13e300.ksuwebui.App
import io.github.a13e300.ksuwebui.IKsuWebuiStandaloneInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class AppInfo(val packageInfo: PackageInfo, val label: String) {
    val packageName: String get() = packageInfo.packageName
    val uid: Int get() = packageInfo.applicationInfo?.uid ?: 0
}

object AppList {
    private val lock = Any()
    private var cachedApps: List<AppInfo> = emptyList()
    private var appListScan: Deferred<List<AppInfo>>? = null
    private val scanScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getApplist(): List<AppInfo> = synchronized(lock) { cachedApps }

    // Callers join a scan in flight instead of starting a parallel one. useCache = false
    // still rescans when none is running, so a fresh screen sees newly installed apps.
    suspend fun loadApps(useCache: Boolean = true): List<AppInfo> {
        if (useCache) {
            synchronized(lock) {
                if (cachedApps.isNotEmpty()) return cachedApps
            }
        }
        val scan = synchronized(lock) {
            appListScan?.takeIf { it.isActive } ?: scanScope.async {
                getApps(App.instance).also { apps ->
                    synchronized(lock) { cachedApps = apps }
                }
            }.also { appListScan = it }
        }
        return scan.await()
    }

    suspend fun getApps(context: Context): List<AppInfo> {
        val result = connectRootServiceAsync(context) ?: return emptyList()

        val (binder, _) = result
        try {
            val rootService = IKsuWebuiStandaloneInterface.Stub.asInterface(binder)
            val slice = rootService.getPackages(PackageManager.GET_META_DATA)
            val packages = slice.list
            val pm = context.packageManager
            return packages.map { pkg ->
                val label = pm.getApplicationLabel(pkg.applicationInfo!!).toString()
                AppInfo(pkg, label)
            }
        } catch (_: Exception) {
            return emptyList()
        } finally {
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                stopRootService(context)
            }
        }
    }

    private suspend fun connectRootServiceAsync(context: Context): Pair<IBinder, ServiceConnection>? = suspendCoroutine { continuation ->
        var connectedBinder: IBinder? = null
        var connectedConnection: ServiceConnection?

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                connectedBinder = binder
                connectedConnection = this
                continuation.resume(connectedBinder!! to connectedConnection)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (connectedBinder == null) {
                    continuation.resume(null)
                }
            }
        }

        val intent = Intent(context, RootServices::class.java)
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            RootService.bind(intent, connection)
        }
    }

    private fun stopRootService(context: Context) {
        val intent = Intent(context, RootServices::class.java)
        RootService.stop(intent)
    }
}
