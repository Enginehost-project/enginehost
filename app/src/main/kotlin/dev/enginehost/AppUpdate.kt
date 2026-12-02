package dev.enginehost

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import dev.droidtop.shared.net.BoundedStreamCopy
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Update story for the Enginehost APK itself.
 *
 * What Android actually allows a normally-installed app: it may download a new
 * APK of itself and open a PackageInstaller session for it, and the system
 * asks the user to confirm ("install unknown apps" must be enabled for
 * Enginehost the first time). Silent self-replacement is only possible once
 * Enginehost is its own installer of record -- true after the first in-app
 * update -- on Android 12+ via UPDATE_PACKAGES_WITHOUT_USER_ACTION; the
 * session requests that and the system falls back to the confirmation dialog
 * whenever the conditions do not hold. Signature continuity is enforced by
 * Android itself: a downloaded APK not signed with the same persistent CI key
 * simply refuses to install over the existing app.
 *
 * "Is this newer" is answered by versionCode, which CI sets to the workflow
 * run number -- a plain monotonic integer -- and publishes alongside the APK
 * in release-info.json on the installed APK's release channel. The check is one
 * unauthenticated download of that small file; nothing is sent.
 *
 * The release carries two APKs, the release build and the debug build (for
 * test rigs), and an install updates to the build type it already is: a
 * debug install that updated itself to release would lose the adb harness
 * its rig depends on, and a person's release install never becomes debug.
 */
object AppUpdate {
    private const val RELEASES = "https://github.com/mytop-project/enginehost/releases/download"
    private const val CHANNEL_METADATA = "dev.enginehost.UPDATE_CHANNEL"
    private val channels = setOf("stable", "testing", "unstable")
    private val versionedRelease = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,79}-dev\\.[0-9]+")

    data class Info(
        val versionCode: Long,
        val versionName: String,
        val apkName: String,
        val apkSha256: String,
    ) {
        // The rolling channel can change while the confirmation is open.
        val apkUrl: String get() = "$RELEASES/v$versionName/$apkName"
    }

    fun installedVersionCode(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    /** Fetches the rolling release for this install's channel and build type. Throws on any failure. */
    fun fetch(context: Context): Info {
        // A non-2xx answer throws GitHubHttpException with its status; the update never sends the person's token.
        @Suppress("DEPRECATION")
        val channel = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
            .metaData?.getString(CHANNEL_METADATA)?.takeIf { it in channels } ?: "latest"
        val release = "$RELEASES/$channel"
        val json = JSONObject(checkNotNull(GithubClients.anonymous().get("$release/release-info.json")).text())
        require(json.getInt("formatVersion") == 1) { "Unsupported release info" }
        val debug = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val apkName = json.requiredString(if (debug) "debugApkName" else "apkName")
        require(apkName == if (debug) "enginehost-latest-debug.apk" else "enginehost-latest.apk") {
            "Unexpected APK asset for the installed build type"
        }
        val versionCode = json.getLong("versionCode")
        val versionName = json.requiredString("versionName")
        require(versionCode > 0 && versionedRelease.matches(versionName) && versionName.endsWith("-dev.$versionCode")) {
            "Invalid versioned Enginehost release"
        }
        return Info(versionCode, versionName, apkName, json.requiredSha256(if (debug) "debugApkSha256" else "apkSha256"))
    }

    /**
     * Downloads the release APK, verifies its digest against the published
     * release info, and hands it to the system installer. The system takes it
     * from there; [onStatus] narrates, [onError] reports any failure, and
     * [onHandedOver] says the session is committed. Nothing comes back after
     * that when the install does not happen: the confirmation can be
     * dismissed, and the "install unknown apps" round-trip can return to the
     * app with the install never started (rig, tracker#401). The caller
     * decides when the hand-over is over.
     */
    fun downloadAndInstall(
        activity: Activity,
        info: Info,
        attempt: String,
        onStatus: (String) -> Unit,
        onError: (String) -> Unit,
        onHandedOver: () -> Unit,
    ) {
        // The work holds the application, not the screen, and every callback
        // runs on the main thread and only while the screen still exists: the
        // download can outlast the screen that started it (review, 2026-10-16).
        val context = activity.applicationContext
        fun post(block: () -> Unit) = Async.onMain(activity, block)
        fun updateStillNeeded(): Boolean {
            if (info.versionCode > installedVersionCode(context)) return true
            post { onError(context.getString(R.string.app_update_none)) }
            return false
        }
        if (!stagingUpdate.compareAndSet(false, true)) {
            post { onError(context.getString(R.string.app_update_in_progress)) }
            return
        }
        Async.run {
            runCatching {
                if (context.packageManager.packageInstaller.mySessions.any { it.appPackageName == context.packageName }) {
                    post { onError(context.getString(R.string.app_update_in_progress)) }
                    return@runCatching
                }
                if (!updateStillNeeded()) return@runCatching
                val downloading = context.getString(R.string.app_update_downloading, info.versionName)
                post { onStatus(downloading) }
                val apk = download(context, info)
                if (!updateStillNeeded()) return@runCatching
                val handing = context.getString(R.string.app_update_handing_to_installer)
                post { onStatus(handing) }
                commitSession(context, apk, info.apkSha256, attempt)
                post(onHandedOver)
            }.onFailure { error ->
                android.util.Log.w(TAG, "App update failed", error)
                val message = context.getString(R.string.app_update_failed)
                post { onError(message) }
            }.also {
                stagingUpdate.set(false)
            }
        }
    }

    private val stagingUpdate = AtomicBoolean()
    private const val TAG = "enginehost-app-update"

    /** Screens waiting on an install session they handed over; see [sessionEnded]. */
    internal const val EXTRA_UPDATE_ATTEMPT = "dev.enginehost.extra.APP_UPDATE_ATTEMPT"
    internal const val EXTRA_UPDATE_SESSION = "dev.enginehost.extra.APP_UPDATE_SESSION"
    private val sessionListeners = java.util.concurrent.ConcurrentHashMap<String, (String) -> Unit>()

    fun addSessionEndListener(attempt: String, listener: (String) -> Unit) {
        sessionListeners[attempt] = listener
    }

    fun removeSessionEndListener(attempt: String) {
        sessionListeners.remove(attempt)
    }

    internal fun sessionEnded(attempt: String?, message: String): Boolean {
        val listener = attempt?.let(sessionListeners::remove) ?: return false
        listener(message)
        return true
    }

    private fun download(context: Context, info: Info): File {
        val directory = File(context.cacheDir, "app-updates").apply { mkdirs() }
        val digest = info.apkSha256.uppercase()
        require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'A'..'F' }) {
            "Invalid update digest"
        }
        val apk = File(directory, "enginehost-${info.versionCode}-$digest.apk")
        if (apk.isFile && apk.length() in 1..MAX_APK_BYTES) {
            try {
                if (sha256(apk) == digest) return apk
            } catch (error: IOException) {
                android.util.Log.w(TAG, "Could not read the cached update; downloading it again", error)
            }
        }
        val temporary = File.createTempFile("enginehost-${info.versionCode}-", ".partial", directory)
        try {
            temporary.outputStream().buffered().use { output ->
                GithubClients.anonymous().download(info.apkUrl, output, MAX_APK_BYTES)
            }
            // The digest published next to the APK is the gate: bytes that do
            // not match it are discarded, whatever served them.
            require(sha256(temporary) == digest) { "Downloaded APK does not match the published digest" }
            // Replace atomically within the cache directory. Another installer may be opening the same verified APK.
            require(temporary.renameTo(apk)) { "Could not retain downloaded APK" }
            return apk
        } finally {
            temporary.delete()
        }
    }

    /** Far more than any build of Enginehost, small enough to refuse a runaway download. */
    private const val MAX_APK_BYTES = 1024L * 1024 * 1024

    private fun commitSession(context: Context, apk: File, publishedDigest: String, attempt: String) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                // Silent only when the system itself decides Enginehost is
                // eligible (its own installer of record, and so on); otherwise
                // the normal confirmation dialog appears.
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                val length = apk.length()
                require(length in 1..MAX_APK_BYTES) { "Invalid staged APK length" }
                val digest = MessageDigest.getInstance("SHA-256")
                apk.inputStream().use { input ->
                    session.openWrite("enginehost.apk", 0, length).use { output ->
                        BoundedStreamCopy.copy(input, DigestOutputStream(output, digest), MAX_APK_BYTES, length)
                        require(digest.digest().hex().equals(publishedDigest, ignoreCase = true)) {
                            "Staged APK does not match the published digest"
                        }
                        session.fsync(output)
                    }
                }
                val intent = Intent(context, AppUpdateStatusReceiver::class.java)
                    .setPackage(context.packageName)
                    .putExtra(EXTRA_UPDATE_ATTEMPT, attempt)
                    .putExtra(EXTRA_UPDATE_SESSION, sessionId)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                session.commit(PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender)
                committed = true
            }
        } finally {
            if (!committed) {
                runCatching { installer.abandonSession(sessionId) }
                    .onFailure { android.util.Log.w(TAG, "Could not abandon failed update session", it) }
            }
        }
    }
}

/**
 * Receives PackageInstaller's verdict. The one status that needs code is
 * PENDING_USER_ACTION: the system hands over its confirmation UI to launch.
 * Success needs none -- the process is replaced mid-update.
 */
class AppUpdateStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val failed = context.getString(R.string.app_update_failed)
        val attempt = intent.getStringExtra(AppUpdate.EXTRA_UPDATE_ATTEMPT)
        fun ended() {
            if (!AppUpdate.sessionEnded(attempt, failed)) {
                android.widget.Toast.makeText(context, failed, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (runCatching { context.startActivity(confirm) }.isSuccess) return
                }
                val sessionId = intent.getIntExtra(AppUpdate.EXTRA_UPDATE_SESSION, -1)
                val installer = context.packageManager.packageInstaller
                runCatching {
                    if (sessionId >= 0 && installer.mySessions.any {
                            it.sessionId == sessionId && it.appPackageName == context.packageName
                        }
                    ) {
                        installer.abandonSession(sessionId)
                    }
                }.onFailure {
                    android.util.Log.w("enginehost-app-update", "Could not abandon the update after confirmation failed", it)
                }
                ended()
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                // The installer's own text is for the log, not the person.
                android.util.Log.w(
                    "enginehost-app-update",
                    "Install session ended with status $status: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
                )
                ended()
            }
        }
    }
}
