package app.axzora.chat.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import app.axzora.chat.BuildConfig
import app.axzora.chat.net.OkHttpProvider
import app.axzora.chat.util.AppConstants
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    data class Available(val info: UpdateInfo) : UpdateState()
    data class Downloading(val progress: Float, val info: UpdateInfo) : UpdateState()
    data class ReadyToInstall(val info: UpdateInfo, val apkPath: String) : UpdateState()
    data class Installing(val info: UpdateInfo) : UpdateState()
    data class PendingUserAction(val info: UpdateInfo) : UpdateState()
    object Success : UpdateState()
    data class Error(val message: String) : UpdateState()
}

enum class UpdateSource { PLAY_STORE, GITHUB }

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val releaseNotes: String,
    val forceUpdate: Boolean,
    val sha256: String = "",
    val source: UpdateSource = UpdateSource.GITHUB
)

class UpdateManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "UpdateManager"
        const val ACTION_UPDATE_STATUS = "app.axzora.chat.UPDATE_STATUS"
        const val EXTRA_SESSION_ID = "session_id"
        private const val PREFS_NAME = "update_prefs"
        private const val PREF_CACHED_APK_PATH = "cached_apk_path"
        private const val PREF_CACHED_VERSION_CODE = "cached_version_code"
        private const val PREF_CACHED_VERSION_NAME = "cached_version_name"
        private const val PREF_LAST_CHECK_TIME = "last_check_time"
        private const val PREF_CUSTOM_FEED_URL = "custom_feed_url"
        private const val PREF_DISMISSED_VERSION_CODE = "dismissed_version_code"

        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")
        private val ALLOWED_GITHUB_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )

        @Volatile
        private var INSTANCE: UpdateManager? = null

        fun getInstance(context: Context): UpdateManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: UpdateManager(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun getInstanceOrNull(): UpdateManager? = INSTANCE
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    /**
     * Build an OkHttpClient derived from OkHttpProvider so Tor SOCKS proxy settings are always honored,
     * and disable HTTPS->HTTP downgrade redirects.
     */
    private fun updateHttpClient(): OkHttpClient {
        return OkHttpProvider.httpClient().newBuilder()
            .connectTimeout(AppConstants.Update.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(AppConstants.Update.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(AppConstants.Update.WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }

    private fun userAgent(): String = "Axzora-Chat/${getCurrentVersionName()}"

    private fun isValidHttpsUrl(url: String): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.host.isNotBlank()
    }

    private fun isAllowedGitHubUrl(url: String): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        if (!parsed.isHttps) return false
        val host = parsed.host.lowercase()
        return host in ALLOWED_GITHUB_HOSTS ||
            host.endsWith(".githubusercontent.com") ||
            host.endsWith(".github.com")
    }

    private val playAppUpdateManager: AppUpdateManager by lazy {
        AppUpdateManagerFactory.create(context)
    }

    private var currentUpdateInfo: UpdateInfo? = null
    private var periodicCheckJob: Job? = null
    private var downloadJob: Job? = null
    private var isPeriodicCheckRunning = false

    init {
        restoreCachedState()
        startPeriodicChecks()
    }

    fun startPeriodicChecks() {
        if (isPeriodicCheckRunning) return
        isPeriodicCheckRunning = true
        periodicCheckJob = scope.launch {
            while (isActive) {
                val lastCheckTime = prefs.getLong(PREF_LAST_CHECK_TIME, 0)
                if (System.currentTimeMillis() - lastCheckTime >= AppConstants.Update.MIN_CHECK_INTERVAL_MS) {
                    performUpdateCheck(ignoreDismissed = false)
                    prefs.edit().putLong(PREF_LAST_CHECK_TIME, System.currentTimeMillis()).apply()
                }
                delay(AppConstants.Update.CHECK_INTERVAL_MS)
            }
        }
    }

    fun stopPeriodicChecks() {
        periodicCheckJob?.cancel()
        periodicCheckJob = null
        isPeriodicCheckRunning = false
    }

    private fun restoreCachedState() {
        val cachedPath = prefs.getString(PREF_CACHED_APK_PATH, null)
        val cachedVersionCode = prefs.getInt(PREF_CACHED_VERSION_CODE, -1)
        val cachedVersionName = prefs.getString(PREF_CACHED_VERSION_NAME, null)
        val dismissedVersionCode = prefs.getInt(PREF_DISMISSED_VERSION_CODE, -1)

        if (cachedPath != null && cachedVersionCode > 0 && cachedVersionName != null) {
            val apkFile = File(cachedPath)
            if (apkFile.exists() && apkFile.length() > 0 && cachedVersionCode > getCurrentVersionCode()) {
                if (!verifyApkPackageAndSignature(apkFile)) {
                    Log.w(TAG, "Cached APK failed package/signature verification; deleting")
                    clearCachedApk()
                    return
                }
                val info = UpdateInfo(cachedVersionCode, cachedVersionName, "", "", false, source = UpdateSource.GITHUB)
                currentUpdateInfo = info
                if (cachedVersionCode == dismissedVersionCode) {
                    _updateState.value = UpdateState.Idle
                } else {
                    _updateState.value = UpdateState.ReadyToInstall(info, cachedPath)
                }
                return
            }
        }
        clearCachedApk()
    }

    fun getCurrentVersionCode(): Int {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pInfo.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pInfo.versionCode
        } catch (e: Exception) { 0 }
    }

    fun getCurrentVersionName(): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
        } catch (e: Exception) { "unknown" }
    }

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { context.packageManager.canRequestPackageInstalls() } catch (_: SecurityException) { false }
        } else true
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            cm.activeNetwork?.let { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } ?: false
        } else {
            @Suppress("DEPRECATION") cm.activeNetworkInfo?.isConnected == true
        }
    }

    fun checkForUpdate(ignoreDismissed: Boolean = false) {
        val state = _updateState.value
        if (state is UpdateState.Downloading || state is UpdateState.Installing || state is UpdateState.ReadyToInstall) return
        scope.launch { performUpdateCheck(ignoreDismissed = ignoreDismissed) }
    }

    private suspend fun performUpdateCheck(ignoreDismissed: Boolean = false) {
        val state = _updateState.value
        if (state is UpdateState.Downloading || state is UpdateState.Installing || state is UpdateState.ReadyToInstall) return
        if (!isNetworkAvailable()) return

        try {
            _updateState.value = UpdateState.Checking

            val playStoreUpdate = tryPlayStoreCheck()
            if (playStoreUpdate != null) {
                currentUpdateInfo = playStoreUpdate
                _updateState.value = UpdateState.Available(playStoreUpdate)
                return
            }

            val latest = fetchLatestUpdate()
            if (latest == null) {
                _updateState.value = UpdateState.Idle
                return
            }

            if (latest.versionCode <= getCurrentVersionCode()) {
                _updateState.value = UpdateState.Idle
                return
            }

            val dismissedVersionCode = prefs.getInt(PREF_DISMISSED_VERSION_CODE, -1)
            if (!ignoreDismissed && !latest.forceUpdate && latest.versionCode == dismissedVersionCode) {
                Log.d(TAG, "Skipping update ${latest.versionName} (dismissed by user)")
                _updateState.value = UpdateState.Idle
                return
            }

            // If a newer version arrived or user manually forced check, clear dismissal
            if (latest.versionCode != dismissedVersionCode || ignoreDismissed) {
                prefs.edit().remove(PREF_DISMISSED_VERSION_CODE).apply()
            }

            // If this exact version is already cached & verified on disk, surface ReadyToInstall directly
            val cachedPath = prefs.getString(PREF_CACHED_APK_PATH, null)
            val cachedVersionCode = prefs.getInt(PREF_CACHED_VERSION_CODE, -1)
            if (cachedPath != null && cachedVersionCode == latest.versionCode) {
                val cachedFile = File(cachedPath)
                if (cachedFile.exists() &&
                    cachedFile.length() > 0 &&
                    SHA256_REGEX.matches(latest.sha256) &&
                    sha256Of(cachedFile).equals(latest.sha256, ignoreCase = true) &&
                    verifyApkPackageAndSignature(cachedFile)
                ) {
                    currentUpdateInfo = latest
                    _updateState.value = UpdateState.ReadyToInstall(latest, cachedPath)
                    return
                }
            }

            currentUpdateInfo = latest
            _updateState.value = UpdateState.Available(latest)
            downloadUpdate(latest)

        } catch (e: Exception) {
            Log.e(TAG, "Update check failed", e)
            if (_updateState.value is UpdateState.Checking) _updateState.value = UpdateState.Idle
        }
    }

    private suspend fun tryPlayStoreCheck(): UpdateInfo? = suspendCancellableCoroutine { continuation ->
        try {
            playAppUpdateManager.appUpdateInfo
                .addOnSuccessListener { info: AppUpdateInfo ->
                    if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                        info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)) {
                        continuation.resume(UpdateInfo(info.availableVersionCode(), "Play Store Update", "", "", false, source = UpdateSource.PLAY_STORE))
                    } else {
                        continuation.resume(null)
                    }
                }
                .addOnFailureListener { continuation.resume(null) }
        } catch (e: Exception) {
            continuation.resume(null)
        }
    }

    /**
     * Resolution order: custom self-hosted HTTPS JSON feed (if configured) -> GitHub Releases.
     */
    private suspend fun fetchLatestUpdate(): UpdateInfo? {
        val customUrl = getCustomFeedUrl()
        if (customUrl.isNotBlank()) {
            val custom = fetchFromCustomFeed(customUrl)
            if (custom != null) return custom
        }
        return fetchGitHubVersionInfo()
    }

    private suspend fun fetchFromCustomFeed(url: String): UpdateInfo? = withContext(Dispatchers.IO) {
        if (!isValidHttpsUrl(url)) {
            Log.w(TAG, "Rejecting non-HTTPS custom update feed URL")
            return@withContext null
        }

        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent())
            .build()

        try {
            updateHttpClient().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.body?.string() ?: return@withContext null
                val json = JSONObject(body)
                val versionCode = json.optInt("versionCode", 0)
                val versionName = json.optString("versionName", "")
                val apkUrl = json.optString("apkUrl", "").trim()
                val sha256 = json.optString("sha256", "").trim().lowercase()
                val releaseNotes = json.optString("releaseNotes", "")
                val forceUpdate = json.optBoolean("forceUpdate", false)
                if (versionCode <= 0 || !isValidHttpsUrl(apkUrl) || !SHA256_REGEX.matches(sha256)) {
                    Log.w(TAG, "Rejecting custom update feed entry: invalid version, non-HTTPS apkUrl, or missing SHA-256")
                    return@withContext null
                }
                UpdateInfo(versionCode, versionName, apkUrl, releaseNotes, forceUpdate, sha256, UpdateSource.GITHUB)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch custom update feed", e)
            null
        }
    }

    private suspend fun fetchGitHubVersionInfo(): UpdateInfo? = withContext(Dispatchers.IO) {
        if (!isAllowedGitHubUrl(AppConstants.Update.GITHUB_API_URL)) return@withContext null

        val request = Request.Builder()
            .url(AppConstants.Update.GITHUB_API_URL)
            .header("Accept", "application/vnd.github.v3+json")
            .header("User-Agent", userAgent())
            .build()

        try {
            updateHttpClient().newCall(request).execute().use { response ->
                if (response.code == 403) return@withContext null
                if (!response.isSuccessful) return@withContext null

                val body = response.body?.string() ?: return@withContext null
                val json = JSONObject(body)
                val tagName = json.getString("tag_name")
                val releaseNotes = json.optString("body", "")
                val assets = json.getJSONArray("assets")
                val (apkName, apkUrl) = findBestApkAsset(assets) ?: return@withContext null
                if (!isAllowedGitHubUrl(apkUrl)) {
                    Log.w(TAG, "Rejecting GitHub release APK URL outside allowlisted hosts")
                    return@withContext null
                }
                val versionCode = parseSemanticVersionCode(tagName)
                val sha256 = extractSha256ForAsset(releaseNotes, apkName)

                UpdateInfo(versionCode, tagName.removePrefix("v"), apkUrl, releaseNotes, false, sha256, UpdateSource.GITHUB)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch GitHub release", e)
            null
        }
    }

    private fun extractSha256ForAsset(releaseNotes: String, apkName: String): String {
        val escapedName = Regex.escape(apkName)
        // Format 1: "<64-hex>  <apkName>" (sha256sum output)
        Regex("(?i)\\b([0-9a-f]{64})\\s+\\*?`?$escapedName`?").find(releaseNotes)
            ?.groupValues?.get(1)?.lowercase()?.let { return it }
        // Format 2: "<apkName> ... sha256: <64-hex>" or "<apkName>: <64-hex>"
        Regex("(?i)`?$escapedName`?[^\\n]*?\\b([0-9a-f]{64})\\b").find(releaseNotes)
            ?.groupValues?.get(1)?.lowercase()?.let { return it }
        // Fallback: generic "sha256: <64-hex>"
        return Regex("(?i)sha256\\s*[:=]\\s*([0-9a-f]{64})").find(releaseNotes)
            ?.groupValues?.get(1)?.lowercase() ?: ""
    }

    private fun parseSemanticVersionCode(tagName: String): Int {
        return try {
            val parts = tagName.removePrefix("v").trim().split(".")
            when (parts.size) {
                1 -> parts[0].toInt() * 10000
                2 -> parts[0].toInt() * 10000 + parts[1].toInt() * 100
                else -> parts[0].toInt() * 10000 + parts[1].toInt() * 100 + (parts.getOrNull(2)?.toIntOrNull() ?: 0)
            }
        } catch (e: Exception) { 0 }
    }

    private fun findBestApkAsset(assets: JSONArray): Pair<String, String>? {
        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        var universalAsset: Pair<String, String>? = null

        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.getString("name")
            if (!name.endsWith(".apk")) continue
            val url = asset.getString("browser_download_url")
            if (!isAllowedGitHubUrl(url)) continue
            when {
                primaryAbi == "arm64-v8a" && name.contains(AppConstants.Update.APK_ARM64_PATTERN) -> return name to url
                primaryAbi == "armeabi-v7a" && name.contains(AppConstants.Update.APK_ARMV7_PATTERN) -> return name to url
                primaryAbi == "x86_64" && name.contains(AppConstants.Update.APK_X86_64_PATTERN) -> return name to url
                primaryAbi == "x86" && name.contains(AppConstants.Update.APK_X86_PATTERN) && !name.contains("x86_64") -> return name to url
                name.contains(AppConstants.Update.APK_UNIVERSAL_PATTERN) -> universalAsset = name to url
            }
        }
        return universalAsset
    }

    private fun downloadUpdate(info: UpdateInfo) {
        if (!isNetworkAvailable()) {
            _updateState.value = UpdateState.Error("No network connection")
            return
        }

        // Fail closed on non-HTTPS URLs or untrusted hosts for default GitHub feed
        val isCustomFeed = getCustomFeedUrl().isNotBlank()
        val urlAllowed = if (isCustomFeed) isValidHttpsUrl(info.apkUrl) else isAllowedGitHubUrl(info.apkUrl)
        if (!urlAllowed) {
            _updateState.value = UpdateState.Error("Update rejected: insecure or untrusted download URL")
            return
        }

        // Mandatory integrity gate: fail closed when SHA-256 checksum is missing or malformed
        if (!SHA256_REGEX.matches(info.sha256)) {
            _updateState.value = UpdateState.Error("Update rejected: missing valid SHA-256 checksum")
            return
        }

        downloadJob = scope.launch {
            try {
                _updateState.value = UpdateState.Downloading(0f, info)

                cleanupStalePartialApks(info.versionCode)
                val apkFile = downloadApk(info.apkUrl, info.versionCode) { progress ->
                    _updateState.value = UpdateState.Downloading(progress, info)
                }

                // Mandatory SHA-256 verification: mismatch -> delete file and fail closed
                val actual = sha256Of(apkFile)
                if (actual.isBlank() || !MessageDigest.isEqual(
                        actual.lowercase().toByteArray(Charsets.UTF_8),
                        info.sha256.lowercase().toByteArray(Charsets.UTF_8)
                    )
                ) {
                    apkFile.delete()
                    clearCachedApk()
                    val exp = info.sha256.take(12)
                    val got = if (actual.isBlank()) "(unreadable)" else actual.take(12)
                    _updateState.value = UpdateState.Error("Checksum mismatch: expected $exp…, got $got…")
                    return@launch
                }

                // Verify APK packageName and signing certificate match the currently installed app
                if (!verifyApkPackageAndSignature(apkFile)) {
                    apkFile.delete()
                    clearCachedApk()
                    _updateState.value = UpdateState.Error("Update rejected: APK package or signing certificate mismatch")
                    return@launch
                }

                prefs.edit()
                    .putString(PREF_CACHED_APK_PATH, apkFile.absolutePath)
                    .putInt(PREF_CACHED_VERSION_CODE, info.versionCode)
                    .putString(PREF_CACHED_VERSION_NAME, info.versionName)
                    .apply()

                _updateState.value = UpdateState.ReadyToInstall(info, apkFile.absolutePath)

            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    _updateState.value = UpdateState.Idle
                } else {
                    _updateState.value = UpdateState.Error(e.message ?: "Download failed")
                }
            }
        }
    }

    private fun cleanupStalePartialApks(keepVersionCode: Int) {
        val targetName = "pending_update_${keepVersionCode}.apk"
        context.filesDir.listFiles { file ->
            file.isFile &&
                file.name.startsWith("pending_update") &&
                file.name.endsWith(".apk") &&
                file.name != targetName
        }?.forEach { stale ->
            runCatching { stale.delete() }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _updateState.value = UpdateState.Idle
    }

    private suspend fun downloadApk(url: String, versionCode: Int, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        if (!isValidHttpsUrl(url)) {
            throw IOException("Refusing to download APK over non-HTTPS URL")
        }

        val apkFile = File(context.filesDir, "pending_update_${versionCode}.apk")
        val existingBytes = if (apkFile.exists()) apkFile.length() else 0L

        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent())
        if (existingBytes > 0) requestBuilder.header("Range", "bytes=$existingBytes-")

        updateHttpClient().newCall(requestBuilder.build()).execute().use { response ->
            val isResuming = response.code == 206
            if (!response.isSuccessful && response.code != 206) {
                if (existingBytes > 0) {
                    apkFile.delete()
                    return@use downloadApkFresh(url, apkFile, onProgress)
                }
                throw IOException("Download failed: HTTP ${response.code}")
            }

            val body = response.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength()
            val totalSize = if (isResuming && contentLength > 0) existingBytes + contentLength else contentLength

            if (!isResuming && apkFile.exists()) apkFile.delete()

            FileOutputStream(apkFile, isResuming).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Long = if (isResuming) existingBytes else 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        bytesRead += read
                        onProgress(if (totalSize > 0) (bytesRead.toFloat() / totalSize).coerceIn(0f, 1f) else -1f)
                    }
                }
            }
            apkFile
        }
    }

    private suspend fun downloadApkFresh(url: String, apkFile: File, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        if (!isValidHttpsUrl(url)) {
            throw IOException("Refusing to download APK over non-HTTPS URL")
        }

        val request = Request.Builder().url(url).header("User-Agent", userAgent()).build()
        updateHttpClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Download failed: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength()
            FileOutputStream(apkFile).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(8192)
                    var bytesRead = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        bytesRead += read
                        onProgress(if (contentLength > 0) (bytesRead.toFloat() / contentLength).coerceIn(0f, 1f) else -1f)
                    }
                }
            }
            apkFile
        }
    }

    fun installUpdate() {
        val state = _updateState.value
        val apkPath = (state as? UpdateState.ReadyToInstall)?.apkPath ?: return
        val info = currentUpdateInfo ?: return

        if (!canRequestPackageInstalls()) {
            _updateState.value = UpdateState.Error("Install permission required")
            return
        }

        scope.launch {
            try {
                val apkFile = File(apkPath)
                if (!apkFile.exists() || !verifyApkPackageAndSignature(apkFile)) {
                    apkFile.delete()
                    clearCachedApk()
                    _updateState.value = UpdateState.Error("Update rejected: APK verification failed")
                    return@launch
                }
                _updateState.value = UpdateState.Installing(info)
                installApk(apkFile)
            } catch (e: Exception) {
                _updateState.value = UpdateState.Error(e.message ?: "Installation failed")
            }
        }
    }

    fun checkAndInstallUpdate() {
        prefs.edit().remove(PREF_DISMISSED_VERSION_CODE).apply()
        if (_updateState.value is UpdateState.ReadyToInstall) {
            installUpdate()
        } else {
            checkForUpdate(ignoreDismissed = true)
        }
    }

    fun testShowUpdateDialog() {
        if (!BuildConfig.DEBUG) return
        // Simulate a ReadyToInstall state for UI testing in debug builds only
        val info = UpdateInfo(
            versionCode = getCurrentVersionCode() + 1,
            versionName = "test-dialog",
            apkUrl = "",
            releaseNotes = "This is a test update dialog",
            forceUpdate = false,
            source = UpdateSource.GITHUB
        )
        currentUpdateInfo = info
        _updateState.value = UpdateState.ReadyToInstall(info, "")
    }

    private suspend fun installApk(apkFile: File) = withContext(Dispatchers.IO) {
        if (!verifyApkPackageAndSignature(apkFile)) {
            throw SecurityException("APK package name or signing certificate does not match installed app")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            installViaPackageInstaller(apkFile)
        } else {
            withContext(Dispatchers.Main) { installViaIntent(apkFile) }
        }
    }

    private fun verifyApkPackageAndSignature(apkFile: File): Boolean {
        return try {
            if (!apkFile.exists() || !apkFile.isFile || apkFile.length() <= 0L) return false
            val pm = context.packageManager

            val archiveInfo: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            } ?: return false

            if (archiveInfo.packageName != context.packageName) {
                Log.w(TAG, "APK packageName mismatch: expected=${context.packageName}, actual=${archiveInfo.packageName}")
                return false
            }

            val installedInfo: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }

            val archiveCertHashes = extractCertSha256Set(archiveInfo)
            val installedCertHashes = extractCertSha256Set(installedInfo)

            if (archiveCertHashes.isEmpty() || installedCertHashes.isEmpty()) {
                Log.w(TAG, "Missing signing certificates during APK verification")
                return false
            }

            val matches = archiveCertHashes == installedCertHashes
            if (!matches) {
                Log.w(TAG, "APK signing certificate SHA-256 mismatch")
            }
            matches
        } catch (e: Exception) {
            Log.e(TAG, "APK package/signature verification failed", e)
            false
        }
    }

    private fun extractCertSha256Set(packageInfo: PackageInfo): Set<String> {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = packageInfo.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            } ?: return emptySet()
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures ?: return emptySet()
        }

        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            digest.reset()
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun installViaPackageInstaller(apkFile: File) {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = packageInstaller.createSession(params)
        packageInstaller.openSession(sessionId).use { session ->
            session.openWrite("update.apk", 0, apkFile.length()).use { output ->
                apkFile.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(context, UpdateReceiver::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            session.commit(pendingIntent.intentSender)
        }
    }

    private fun installViaIntent(apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        currentUpdateInfo?.let { _updateState.value = UpdateState.PendingUserAction(it) }
    }

    internal fun onInstallStatusReceived(status: Int, message: String?) {
        val info = currentUpdateInfo
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                clearCachedApk()
                _updateState.value = UpdateState.Success
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (info != null) _updateState.value = UpdateState.PendingUserAction(info)
            }
            else -> {
                _updateState.value = UpdateState.Error(message ?: "Installation failed (status: $status)")
            }
        }
    }

    private fun sha256Of(file: File): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.e(TAG, "sha256 computation failed", e)
            ""
        }
    }

    fun getCustomFeedUrl(): String = prefs.getString(PREF_CUSTOM_FEED_URL, "") ?: ""

    fun setCustomFeedUrl(url: String): Boolean {
        val cleaned = url.trim().ifBlank { "" }
        if (cleaned.isNotBlank() && !isValidHttpsUrl(cleaned)) {
            Log.w(TAG, "Refusing to save non-HTTPS custom update feed URL")
            _updateState.value = UpdateState.Error("Update feed URL must use https://")
            return false
        }
        prefs.edit().putString(PREF_CUSTOM_FEED_URL, cleaned).apply()
        Log.i(TAG, if (cleaned.isBlank()) "Custom update feed cleared" else "Custom update feed set to $cleaned")
        return true
    }

    private fun clearCachedApk() {
        prefs.getString(PREF_CACHED_APK_PATH, null)?.let { File(it).delete() }
        prefs.edit().remove(PREF_CACHED_APK_PATH).remove(PREF_CACHED_VERSION_CODE).remove(PREF_CACHED_VERSION_NAME).apply()
    }

    fun dismissUpdate() {
        when (val state = _updateState.value) {
            is UpdateState.ReadyToInstall -> {
                prefs.edit().putInt(PREF_DISMISSED_VERSION_CODE, state.info.versionCode).apply()
                _updateState.value = UpdateState.Idle
            }
            is UpdateState.Available -> {
                prefs.edit().putInt(PREF_DISMISSED_VERSION_CODE, state.info.versionCode).apply()
                _updateState.value = UpdateState.Idle
            }
            is UpdateState.PendingUserAction -> {
                currentUpdateInfo?.let {
                    prefs.edit().putInt(PREF_DISMISSED_VERSION_CODE, it.versionCode).apply()
                }
                _updateState.value = UpdateState.Idle
            }
            is UpdateState.Error -> _updateState.value = UpdateState.Idle
            else -> {}
        }
    }

    fun hasCachedUpdate(): Boolean = _updateState.value is UpdateState.ReadyToInstall

    fun resetState() { _updateState.value = UpdateState.Idle }
}
