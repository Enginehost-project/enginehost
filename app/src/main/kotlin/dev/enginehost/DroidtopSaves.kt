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

    /** Actual current local identity, no directory creation and no alias resolution. */
    internal fun identifyManagedRoot(path: String): ManagedSaveReceipt.Root? = runCatching {
        val file = File(path)
        val real = file.canonicalFile
        if (real.path != path || !SaveRoot.acceptable(real.path) || !real.isDirectory || !real.canWrite()) return@runCatching null
        val stat = android.system.Os.stat(path)
        ManagedSaveReceipt.Root(path, stat.st_dev, stat.st_ino)
    }.getOrNull()

    /** Strict own-UID census: an orphan native guest is not an ended game. This
     * applies only to the qualified same-UID host runtime, never an isolated UID. */
    private fun noOwnedGuestProcesses(context: Context): Boolean {
        val own = android.os.Process.myUid()
        val self = android.os.Process.myPid()
        val executable = runCatching { android.system.Os.stat("/proc/self/exe") }.getOrNull() ?: return false
        val entries = File("/proc").listFiles { f -> f.name.all(Char::isDigit) } ?: return false
        fun gone(pid: Int): Boolean = try { android.system.Os.kill(pid, 0); false }
        catch (e: android.system.ErrnoException) { e.errno == android.system.OsConstants.ESRCH }
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: return false
            if (pid == self) continue
            val stat = try { android.system.Os.stat(entry.path) }
            catch (_: android.system.ErrnoException) { if (gone(pid)) continue else return false }
            if (stat.st_uid != own) continue
            val command = runCatching {
                File(entry, "cmdline").inputStream().use { stream ->
                    val bytes = ByteArray(4096)
                    val count = stream.read(bytes)
                    if (count <= 0) null else String(bytes, 0, count, Charsets.UTF_8).substringBefore('\u0000')
                }
            }.getOrNull()
            if (command == null) { if (gone(pid)) continue else return false }
            // A fork without exec can retain the host runtime's argv/executable,
            // even after Android no longer has a :runtime activity to list.
            if (command == context.packageName + ":runtime") return false
            if (command != context.packageName && !command.startsWith(context.packageName + ":")) return false
            val identity = try { android.system.Os.stat(File(entry, "exe").path) }
            catch (_: android.system.ErrnoException) { if (gone(pid)) continue else return false }
            if (identity.st_dev != executable.st_dev || identity.st_ino != executable.st_ino) return false
        }
        return true
    }

    private fun managedFinishProven(context: Context, witness: ManagedRuntimeWitness): Boolean = runCatching {
        RuntimeProcess.provenStopped(context, setOf(witness.pid)) && noOwnedGuestProcesses(context) &&
            identifyManagedRoot(witness.receipt.root.path) == witness.receipt.root &&
            RuntimeProcess.provenStopped(context, setOf(witness.pid))
    }.getOrDefault(false)

    fun installed(context: Context): Boolean =
        DroidtopLink.isInstalled(context)

    /**
     * Admission and [inlineJson] with droidtop's save folder for [gameFolder] added,
     * when droidtop keeps one; else [inlineJson] unchanged or a blocked managed launch. Only for a launch droidtop did not
     * make ([callerPackage]) that names no `saveRoot` of its own. Blocks: off the main thread.
     */
    internal fun withDroidtopSaveRoot(context: Context, gameFolder: File, inlineJson: String?, callerPackage: String?): SavePrelaunch.Result {
        val prefs = context.getSharedPreferences("save-prelaunch-v1", Context.MODE_PRIVATE)
        val key = gameFolder.canonicalPath
        val managed = prefs.getBoolean(key, false)
        // A legacy caller-supplied root (including OniiDroid's old direct launch)
        // cannot downgrade a previously negotiated managed game.
        if (!managed && callerPackage != null && TrustedCallers.isDroidtop(context.packageManager, callerPackage))
            return SavePrelaunch.Result.Proceed(inlineJson)
        val inline = inlineJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (inlineJson != null && inline == null) return if (managed) SavePrelaunch.Result.Block() else SavePrelaunch.Result.Proceed(inlineJson)
        if (!managed && inline?.has(SaveRoot.KEY) == true) return SavePrelaunch.Result.Proceed(inlineJson)
        val reply = if (installed(context) && ensureConnected(context)) withDeadline(WHERE_MS) {
            DroidtopLink.call("saves", "where", JSONObject().put("path", gameFolder.absolutePath).put(SavePrelaunch.VERSION, 1))
        } else null
        val result = SavePrelaunch.resolve(inlineJson, reply, managed, ::identifyManagedRoot)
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

    /** Only the actual runtime's exact spawn witness can be journalled as a managed finish. */
    internal fun reportManagedChanged(context: Context, receipt: ManagedSaveReceipt, gameFolder: File, saveFolder: String, reason: String, endedAtMs: Long) {
        val app = context.applicationContext
        Async.run {
            val path = runCatching { gameFolder.canonicalPath }.getOrNull() ?: return@run
            val folder = runCatching { File(saveFolder).canonicalPath }.getOrNull() ?: return@run
            val witness = ManagedRuntimeWitness.read(app.noBackupFilesDir, receipt)
            if (witness == null || !witness.matches(receipt, path) || folder != receipt.root.path) {
                Log.w(TAG, "Managed save finish has no matching runtime witness or exact root; no legacy report sent")
                if (witness != null) ManagedRuntimeWitness.retire(app.noBackupFilesDir, receipt, blocked = true)
                return@run
            }
            val stored = runCatching {
                SavesOutbox.add(outbox(app), SavesOutbox.Report(path, folder, reason, endedAtMs, witness = witness))
            }.onFailure { Log.w(TAG, "Could not retain managed save finish", it) }.isSuccess
            if (stored) {
                ManagedRuntimeWitness.retire(app.noBackupFilesDir, receipt)
                val deadline = android.os.SystemClock.elapsedRealtime() + 2_500L
                while (!managedFinishProven(app, witness) && android.os.SystemClock.elapsedRealtime() < deadline) {
                    try { Thread.sleep(50) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
                }
            }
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
        // The main launch screen may die before reporting an actual stopped
        // host. Recover only an admitted runtime witness with the same exact
        // root and affirmative native process-stop proof. Mark its token spent
        // after journalling, never convert it into a legacy save report.
        for (witness in ManagedRuntimeWitness.pending(app.noBackupFilesDir)) {
            if (!managedFinishProven(app, witness)) continue
            val stored = runCatching {
                SavesOutbox.add(file, SavesOutbox.Report(witness.gamePath, witness.receipt.root.path,
                    "recovered-stop", System.currentTimeMillis(), witness = witness))
            }.onFailure { Log.w(TAG, "Could not retain stopped managed runtime witness", it) }.isSuccess
            if (stored) ManagedRuntimeWitness.retire(app.noBackupFilesDir, witness.receipt)
        }
        val waiting = SavesOutbox.pending(file)
        if (waiting.isEmpty()) return
        if (!ensureConnected(app)) {
            Log.i(TAG, "OniiDroid is not connected; ${waiting.size} save report(s) wait for it")
            return
        }
        val delivered = SavesOutbox.deliver(file, eligible = { report ->
            val witness = report.witness
            // A lifecycle callback may arrive while crash_dump or the actual
            // runtime still lives. Keep the durable report until the native
            // process authority and exact root both prove completion; unrelated
            // legacy reports can proceed without this receipt.
            witness == null || managedFinishProven(app, witness)
        }, send = { report -> DroidtopLink.call("saves", "report_changed", report.args()) }, log = { Log.i(TAG, it) })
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
