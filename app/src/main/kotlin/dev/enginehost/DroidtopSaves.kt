package dev.enginehost

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import dev.droidtop.pluginhost.IAppInterfaceDoor
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Saves go where droidtop keeps them, whichever app started the game
 * (mytop-project/tracker#547; droidtop docs/plugin-api.md A7a; docs/contract.md
 * "droidtop's plugin interface"). The owner, 2026-10-23: "It shouldn't matter,
 * honestly. The two applications should detect and work with each other over
 * the plugin API so no matter what, saves go where they're needed".
 *
 * Before a launch droidtop did not make, Enginehost asks droidtop's `saves where`
 * and launches with the answer exactly as if the caller had passed it
 * (`saveRoot`, `savesSynced`: the one mechanism a caller's save folder already has).
 * After any game ends it tells droidtop with `saves report_changed`, kept until droidtop takes it
 * ([SavesOutbox], mytop-project/tracker#885).
 * Without droidtop installed, or with no answer, legacy games retain their existing behavior.
 * A game previously admitted to negotiated prelaunch requires a fresh response.
 */
object DroidtopSaves {
    private const val TAG = "EnginehostDroidtop"
    private const val DOOR_ACTION = "dev.droidtop.plugin.APP_INTERFACE_DOOR"

    /** How long a broker may take to arrive after a knock. */
    private const val CONNECT_MS = 5_000L

    /** droidtop may sync a game's saves down first, and may ask the person about a conflict. */
    private const val WHERE_MS = 120_000L

    fun installed(context: Context): Boolean =
        DroidtopLink.isInstalled(context)

    /**
     * Admission and [inlineJson] with droidtop's save folder for [gameFolder] added,
     * when droidtop keeps one; else [inlineJson] unchanged or a blocked managed launch. Only for a launch droidtop did not
     * make ([callerPackage]) that names no `saveRoot` of its own. Blocks: off the main thread.
     */
    internal fun withDroidtopSaveRoot(context: Context, gameFolder: File, inlineJson: String?, callerPackage: String?): SavePrelaunch.Result {
        if (callerPackage != null && TrustedCallers.isDroidtop(context.packageManager, callerPackage))
            return SavePrelaunch.Result.Proceed(inlineJson)
        val inline = inlineJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (inlineJson != null && inline == null) return SavePrelaunch.Result.Proceed(inlineJson)
        if (inline?.has(SaveRoot.KEY) == true) return SavePrelaunch.Result.Proceed(inlineJson)
        val prefs = context.getSharedPreferences("save-prelaunch-v1", Context.MODE_PRIVATE)
        val key = gameFolder.canonicalPath
        val managed = prefs.getBoolean(key, false)
        val reply = if (installed(context) && ensureConnected(context)) withDeadline(WHERE_MS) {
            DroidtopLink.call("saves", "where", JSONObject().put("path", gameFolder.absolutePath).put(SavePrelaunch.VERSION, 1))
        } else null
        val result = SavePrelaunch.resolve(inlineJson, reply, managed)
        val remember = when (result) {
            is SavePrelaunch.Result.Proceed -> result.managed
            is SavePrelaunch.Result.Block -> true.takeIf { result.rememberManaged }
        }
        if (remember != null && remember != managed) {
            // Persist before proceeding so a later interrupted launch cannot silently downgrade.
            if (!prefs.edit().putBoolean(key, remember).commit()) return SavePrelaunch.Result.Block()
        }
        return result
    }

    /**
     * Tells droidtop that the game at [gameFolder] wrote saves in [saveFolder], for every game that ends,
     * a game droidtop launched included. droidtop trusts its GAME_ENDED broadcast only for the folder it
     * passed as saveRoot (mytop-project/tracker#885), so for saves anywhere else this report is the only way
     * in, and it must not be lost: it is kept in [SavesOutbox] until droidtop takes it, and sent again
     * when droidtop connects ([flush]) if droidtop was not there or not ready. Runs off the main thread.
     */
    fun reportChanged(context: Context, gameFolder: File, saveFolder: String, reason: String, endedAtMs: Long) {
        val app = context.applicationContext
        Async.run {
            runCatching {
                SavesOutbox.add(outbox(app), SavesOutbox.Report(gameFolder.absolutePath, saveFolder, reason, endedAtMs))
            }.onFailure { Log.w(TAG, "could not keep the save report for $saveFolder", it) }
            flush(app)
        }
    }

    /** Where reports wait until droidtop takes them. */
    fun outbox(context: Context): File = File(context.applicationContext.noBackupFilesDir, "droidtop-saves-outbox.json")

    private val flushing = SaveFlushGate()

    /** Coalesce arrivals into another round; no report is lost because a
     * slow Binder call was already in progress. Runs off the main thread. */
    fun flush(context: Context) {
        val app = context.applicationContext
        if (!flushing.start()) return
        do {
            try {
                flushOnce(app)
            } catch (error: Exception) {
                Log.w(TAG, "could not send the save reports", error)
            }
        } while (flushing.finishRound())
    }

    private fun flushOnce(app: Context) {
        val file = outbox(app)
        val waiting = SavesOutbox.pending(file)
        if (waiting.isEmpty()) return
        if (!ensureConnected(app)) {
            Log.i(TAG, "OniiDroid is not connected; ${waiting.size} save report(s) wait for it")
            return
        }
        val delivered = SavesOutbox.deliver(file, send = { report ->
            DroidtopLink.call("saves", "report_changed", report.args())
        }, log = { Log.i(TAG, it) })
        val left = SavesOutbox.pending(file).size
        Log.i(TAG, "told OniiDroid about $delivered save report(s)" + if (left > 0) "; $left wait for it" else "")
    }

    /**
     * Announces Enginehost to droidtop once as the app starts: apps with an
     * application-interface layer register themselves (owner, mytop-project/tracker#547).
     * One knock, off the main thread, only when droidtop is installed and has not
     * connected; the answer is not needed (true: droidtop connected; false: it is
     * not added yet, and droidtop tells the person).
     */
    fun announce(context: Context) {
        val app = context.applicationContext
        Async.run {
            // Reports a game left while droidtop was away go first; sending them knocks if need be.
            runCatching { flush(app) }
            runCatching { TrustedCallers.preferredPackage(app.packageManager)?.let {
                if (!DroidtopLink.isConnected(it)) knock(app, it)
            } }
        }
    }

    /**
     * A broker, knocking on droidtop's door when there is none (droidtop binds
     * this app's service and hands one over). False when none came in time.
     */
    fun ensureConnected(context: Context): Boolean {
        val packageName = TrustedCallers.preferredPackage(context.packageManager) ?: return false
        if (DroidtopLink.isConnected(packageName)) return true
        if (!knock(context, packageName)) return false
        // Only the authenticated selected package's broker arrival completes this wait.
        return DroidtopLink.awaitConnected(CONNECT_MS, packageName)
    }

    /** droidtop's door (`IAppInterfaceDoor.knock`): it carries no data; droidtop decides whether to bind back. */
    private fun knock(context: Context, packageName: String): Boolean {
        val connected = CountDownLatch(1)
        var door: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                door = service
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val intent = Intent(DOOR_ACTION).setPackage(packageName)
        val bound = runCatching { context.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) return false
        return try {
            connected.await(CONNECT_MS, TimeUnit.MILLISECONDS)
            door?.let { runCatching { IAppInterfaceDoor.Stub.asInterface(it).knock() }.getOrDefault(false) } ?: false
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    /** [block] on its own thread, waited for at most [ms]; null when it took longer or failed. */
    private fun <T> withDeadline(ms: Long, block: () -> T?): T? {
        var result: T? = null
        val worker = Thread { result = runCatching(block).getOrNull() }
        worker.start()
        worker.join(ms)
        return if (worker.isAlive) null else result
    }
}
