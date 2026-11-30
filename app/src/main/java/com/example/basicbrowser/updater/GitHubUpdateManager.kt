package com.example.basicbrowser.updater

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.basicbrowser.BuildConfig
import com.example.basicbrowser.MainActivity
import com.example.basicbrowser.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAtMs: Long) : UpdateState
    data class UpdateAvailable(val release: GitHubReleaseInfo) : UpdateState
    data class Downloading(
        val release: GitHubReleaseInfo,
        val progressPercent: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long
    ) : UpdateState
    data class ReadyToInstall(val release: GitHubReleaseInfo, val apkFile: File) : UpdateState
    data class Error(val message: String) : UpdateState
}

/**
 * Singleton self-updater querying GitHub Releases directly via [Proxy.NO_PROXY]
 * so update traffic never traverses the local 127.0.0.1:8080 MITM proxy.
 */
class GitHubUpdateManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val isBusy = AtomicBoolean(false)

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _autoCheckEnabled = MutableStateFlow(prefs.getBoolean(KEY_AUTO_CHECK_ENABLED, true))
    val autoCheckEnabled: StateFlow<Boolean> = _autoCheckEnabled.asStateFlow()

    private val _lastCheckedMs = MutableStateFlow(prefs.getLong(KEY_LAST_CHECKED_MS, 0L))
    val lastCheckedMs: StateFlow<Long> = _lastCheckedMs.asStateFlow()

    private val _installPermissionPrompt = MutableStateFlow<String?>(null)
    val installPermissionPrompt: StateFlow<String?> = _installPermissionPrompt.asStateFlow()

    companion object {
        private const val TAG = "GitHubUpdateManager"
        private const val PREFS_NAME = "abs_updater_prefs"
        private const val KEY_AUTO_CHECK_ENABLED = "auto_check_enabled"
        private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
        private const val AUTO_CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L // 12 hours
        private const val CHANNEL_ID = "abs_updates"
        private const val CHANNEL_NAME = "App Updates"
        private const val NOTIFICATION_ID = 4001
        private const val EXTRA_OPEN_UPDATES = "open_updates"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
        private const val MAX_REDIRECT_HOPS = 5

        @Volatile
        private var instance: GitHubUpdateManager? = null

        fun getInstance(context: Context): GitHubUpdateManager {
            return instance ?: synchronized(this) {
                instance ?: GitHubUpdateManager(context).also { instance = it }
            }
        }
    }

    fun setAutoCheckEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CHECK_ENABLED, enabled).apply()
        _autoCheckEnabled.value = enabled
    }

    fun checkInBackgroundIfDue() {
        if (!_autoCheckEnabled.value) return
        val now = System.currentTimeMillis()
        val last = _lastCheckedMs.value
        if (last > 0L && (now - last) < AUTO_CHECK_INTERVAL_MS) return
        checkForUpdates(silent = true)
    }

    fun checkForUpdates(silent: Boolean = false) {
        if (!isBusy.compareAndSet(false, true)) return
        _installPermissionPrompt.value = null
        if (!silent) {
            _state.value = UpdateState.Checking
        }

        val worker = Thread({
            var conn: HttpsURLConnection? = null
            try {
                val endpoint = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"
                conn = (URL(endpoint).openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "ABS-Android-Updater")
                }

                val responseCode = conn.responseCode
                val now = System.currentTimeMillis()

                if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                    recordLastChecked(now)
                    if (!silent) {
                        _state.value = UpdateState.Error("No releases published on GitHub yet")
                    }
                    return@Thread
                }

                if (responseCode !in 200..299) {
                    if (!silent) {
                        _state.value = UpdateState.Error("Update check failed (HTTP $responseCode)")
                    }
                    return@Thread
                }

                val jsonBody = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                recordLastChecked(now)

                val release = GitHubReleaseParser.parseLatestReleaseJson(jsonBody)
                if (release == null) {
                    if (!silent) {
                        _state.value = UpdateState.UpToDate(now)
                    }
                    return@Thread
                }

                if (GitHubReleaseParser.compareVersions(release.versionName, BuildConfig.VERSION_NAME) > 0) {
                    _state.value = UpdateState.UpdateAvailable(release)
                    postUpdateNotification(release)
                } else {
                    if (!silent) {
                        _state.value = UpdateState.UpToDate(now)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed: ${e.message}")
                if (!silent) {
                    _state.value = UpdateState.Error(e.message ?: "Network error while checking updates")
                }
            } finally {
                conn?.disconnect()
                isBusy.set(false)
            }
        }, "AbsGitHubUpdateCheck")
        worker.isDaemon = true
        worker.start()
    }

    fun downloadAndInstall(release: GitHubReleaseInfo) {
        if (!isBusy.compareAndSet(false, true)) return
        _installPermissionPrompt.value = null
        val declaredTotal = release.apkSizeBytes.coerceAtLeast(0L)
        _state.value = UpdateState.Downloading(release, 0, 0L, declaredTotal)

        val worker = Thread({
            var conn: HttpURLConnection? = null
            try {
                val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
                // Remove stale cached APKs before downloading
                updatesDir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".apk", ignoreCase = true)) {
                        file.delete()
                    }
                }

                val safeName = File(release.apkFileName).name.ifBlank { "abs-update.apk" }
                val targetFile = File(updatesDir, safeName)

                conn = openNoProxyFollowingRedirects(release.apkDownloadUrl)
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("Download failed (HTTP $code)")
                }

                val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: declaredTotal
                var downloaded = 0L
                var lastReportedPercent = -1

                conn.inputStream.use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val pct = if (contentLength > 0L) {
                                ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (pct != lastReportedPercent || downloaded == contentLength) {
                                lastReportedPercent = pct
                                _state.value = UpdateState.Downloading(release, pct, downloaded, contentLength)
                            }
                        }
                        output.flush()
                    }
                }

                if (!targetFile.exists() || targetFile.length() <= 0L) {
                    throw IOException("Downloaded APK file is empty")
                }

                _state.value = UpdateState.ReadyToInstall(release, targetFile)
                isBusy.set(false)
                installApk(targetFile)
            } catch (e: Exception) {
                Log.w(TAG, "APK download failed: ${e.message}")
                _state.value = UpdateState.Error(e.message ?: "APK download failed")
                isBusy.set(false)
            } finally {
                conn?.disconnect()
            }
        }, "AbsGitHubApkDownload")
        worker.isDaemon = true
        worker.start()
    }

    fun installApk(apkFile: File) {
        if (!apkFile.exists()) {
            _state.value = UpdateState.Error("Update APK file not found; please re-download")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            _installPermissionPrompt.value = "Allow 'Install unknown apps' for ABS in system settings, then tap Install Update."
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(settingsIntent)
            return
        }

        _installPermissionPrompt.value = null
        val contentUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(installIntent)
    }

    private fun openNoProxyFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0 until MAX_REDIRECT_HOPS) {
            val conn = (URL(currentUrl).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("User-Agent", "ABS-Android-Updater")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect ($code) missing Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }
            return conn
        }
        throw IOException("Too many redirects while downloading APK")
    }

    private fun recordLastChecked(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_CHECKED_MS, timestampMs).apply()
        _lastCheckedMs.value = timestampMs
    }

    private fun postUpdateNotification(release: GitHubReleaseInfo) {
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifications when a new version of ABS is published on GitHub"
                }
                manager.createNotificationChannel(channel)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_UPDATES, true)
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_nav_settings)
                .setContentTitle("ABS ${release.versionName} Available")
                .setContentText("Tap to view release notes and install update")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to post update notification: ${e.message}")
        }
    }
}
