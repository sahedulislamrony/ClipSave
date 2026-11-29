package com.sahedul.clipsave.core

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import com.sahedul.clipsave.BuildConfig
import com.sahedul.clipsave.ClipSaveApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipFile

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    /** Couldn't reach the update server; the app stays usable. */
    data class CheckFailed(val message: String) : UpdateState

    /** A newer release the user put off with "Update later"; the app carries on as normal. */
    data class Postponed(val release: Release) : UpdateState

    /** Everything below means a newer release is on offer and the update screen is showing. */
    sealed interface Pending : UpdateState { val release: Release }
    data class Available(override val release: Release, val error: String? = null) : Pending
    data class Downloading(override val release: Release, val progress: Float) : Pending
    data class Installing(override val release: Release) : Pending
}

data class Release(val version: String, val asset: GithubRelease.Asset)

/**
 * Updates the app from GitHub Releases. The newest version comes from clipsave.link/api/version, which reads GitHub at
 * most hourly for everyone, so phones never run into GitHub's per-network limit; the APK itself still downloads from
 * GitHub. Each release ships four APKs (three ABI splits plus a
 * universal one); we download the same kind that's installed, so a phone on the 60 MB arm64 build
 * never pulls the 200 MB universal one. Android only accepts it if it's signed with the same key.
 */
class AppUpdater(private val app: Application, private val scope: CoroutineScope, private val prefs: Prefs) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state
    private val busy = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val dir = File(app.cacheDir, "update")

    /** Which of the release's APKs this install came from. */
    val installedVariant: String by lazy {
        runCatching {
            ZipFile(app.applicationInfo.sourceDir).use { zip ->
                AppRelease.variantFor(AppRelease.abisIn(zip.entries().asSequence().map { it.name }))
            }
        }.getOrDefault(AppRelease.UNIVERSAL)
    }

    /**
     * Looks for a newer release. Ignored while a check, download or install is already underway.
     * A [manual] check (Settings) offers a version even if the user put it off before.
     */
    fun check(manual: Boolean = false) {
        if (_state.value is UpdateState.Downloading || _state.value is UpdateState.Installing) return
        if (!busy.tryLock()) return
        val before = _state.value
        if (before !is UpdateState.Pending) _state.value = UpdateState.Checking
        scope.launch(Dispatchers.IO) {
            try {
                val latest = fetchLatest(manual)
                val asset = AppRelease.assetFor(latest, installedVariant)
                _state.value = when {
                    !AppRelease.isNewer(latest.version, BuildConfig.VERSION_NAME) -> UpdateState.UpToDate
                    asset == null -> UpdateState.CheckFailed("No $installedVariant APK in ${latest.tag}")
                    // Keep any error message from a cancelled install of the same version.
                    before is UpdateState.Available && before.release.version == latest.version -> before
                    !AppRelease.shouldPrompt(latest.version, prefs.dismissedUpdate, manual) ->
                        UpdateState.Postponed(Release(latest.version, asset))
                    else -> UpdateState.Available(Release(latest.version, asset))
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Update check failed", e)
                // Going offline doesn't take away an update screen that's already showing.
                if (before !is UpdateState.Pending) _state.value = UpdateState.CheckFailed(e.message ?: "Network error")
            } finally {
                busy.unlock()
            }
        }
    }

    /** "Update later": closes the update screen, and the start-up check stops offering this version. */
    fun postpone() {
        val pending = _state.value as? UpdateState.Available ?: return
        prefs.dismissedUpdate = pending.release.version
        _state.value = UpdateState.Postponed(pending.release)
    }

    /** Downloads the pending release's APK (reusing a finished download) and hands it to the system installer. */
    fun install() {
        val pending = _state.value as? UpdateState.Available ?: return
        if (!busy.tryLock()) return
        val release = pending.release
        _state.value = UpdateState.Downloading(release, 0f)
        scope.launch(Dispatchers.IO) {
            try {
                val apk = download(release)
                _state.value = UpdateState.Installing(release)
                commit(apk)
            } catch (e: Throwable) {
                Log.w(TAG, "Update failed", e)
                _state.value = UpdateState.Available(release, e.message ?: "Download failed")
            } finally {
                busy.unlock()
            }
        }
    }

    /** Called by [InstallResultReceiver] when the installer gives up or the user cancels. */
    internal fun onInstallFailed(message: String) {
        val s = _state.value as? UpdateState.Pending ?: return
        _state.value = UpdateState.Available(s.release, message)
    }

    /**
     * Asks clipsave.link for the newest release. The request also tells it the install's random ID, the app version
     * and the kind of phone, which it counts for active installs; its answer uses GitHub's field names.
     */
    private fun fetchLatest(manual: Boolean): GithubRelease {
        val report = buildJsonObject {
            put("installId", prefs.installId)
            put("client", "android")
            put("manual", manual)
            put("appVersion", BuildConfig.VERSION_NAME)
            put("variant", installedVariant)
            put("os", "Android")
            put("osVersion", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("device", if (app.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "mobile")
            put("locale", Locale.getDefault().toLanguageTag())
        }
        val conn = (URL(LATEST_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "ClipSave/${BuildConfig.VERSION_NAME}")
        }
        try {
            conn.outputStream.use { it.write(report.toString().toByteArray()) }
            if (conn.responseCode != 200) error("Update server returned ${conn.responseCode}")
            return json.decodeFromString(GithubRelease.serializer(), conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun download(release: Release): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val asset = release.asset
        val out = File(dir, asset.name)
        if (out.length() == asset.size) return@withContext out
        // Drop APKs from older releases or interrupted downloads.
        dir.listFiles()?.forEach { it.delete() }

        val part = File(dir, "${asset.name}.part")
        val conn = (URL(asset.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ClipSave/${BuildConfig.VERSION_NAME}")
        }
        try {
            if (conn.responseCode != 200) error("Download failed (${conn.responseCode})")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: asset.size
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            _state.value = UpdateState.Downloading(release, (done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (part.length() != asset.size) {
            part.delete()
            error("Download incomplete")
        }
        part.renameTo(out)
        out
    }

    private fun commit(apk: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            // The installer fills in the result extras, so the PendingIntent must be mutable.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val callback = PendingIntent.getBroadcast(app, id, Intent(app, InstallResultReceiver::class.java), flags)
            session.commit(callback.intentSender)
        }
    }

    companion object {
        private const val TAG = "AppUpdater"
        private const val LATEST_URL = "https://clipsave.link/api/version"
    }
}

/** Receives the system installer's verdict: shows its confirmation screen, or reports a failure. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updater = (context.applicationContext as ClipSaveApp).container.updater
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    updater.onInstallFailed("Installer didn't respond")
                } else {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            // On success Android replaces and restarts the app, so there's nothing to do.
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> updater.onInstallFailed("Update cancelled")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Log.w("AppUpdater", "Install failed: $status $msg")
                updater.onInstallFailed(
                    if (status == PackageInstaller.STATUS_FAILURE_CONFLICT) "This build can't be updated in place (different signature)"
                    else msg ?: "Install failed",
                )
            }
        }
    }
}
