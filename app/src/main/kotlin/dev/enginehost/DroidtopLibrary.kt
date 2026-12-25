package dev.enginehost

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OniiDroid's engine games offered over library.read list_engine_games
 * (tracker #547). Only paths travel; game configuration stays the person's.
 */
object DroidtopLibrary {
    private const val TAG = "EnginehostDroidtop"
    private const val PREFS = "droidtop-library"
    private const val REGISTERED = "registered"
    private const val LAST_SYNC = "lastSync"
    private const val RESUME_INTERVAL_MS = 10 * 60_000L
    private val observers = CopyOnWriteArrayList<() -> Unit>()
    private val refreshScheduled = AtomicBoolean(false)

    fun observeChanges(observer: () -> Unit) {
        observers.addIfAbsent(observer)
    }

    fun unobserveChanges(observer: () -> Unit) {
        observers.remove(observer)
    }

    /** Local library classification never waits for a remote library reply.
     * One background resume refresh is enough, even when the broker is slow. */
    fun requestIfDue(context: Context) {
        if (!refreshScheduled.compareAndSet(false, true)) return
        val app = context.applicationContext
        Async.run {
            try {
                syncIfDue(app)
            } catch (error: Exception) {
                Log.w(TAG, "Could not refresh offered engine games", error)
            } finally {
                refreshScheduled.set(false)
            }
        }
    }

    @Synchronized
    fun syncIfDue(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val elapsed = System.currentTimeMillis() - prefs.getLong(LAST_SYNC, 0)
        if (elapsed >= 0L && elapsed < RESUME_INTERVAL_MS) return false
        return sync(context)
    }

    @Synchronized
    fun sync(context: Context): Boolean {
        if (!DroidtopSaves.ensureConnected(context)) return false
        val reply = DroidtopLink.call("library.read", "list_engine_games", JSONObject()) ?: return false
        val data = reply.takeIf { it.opt("ok") == true }?.optJSONObject("data") ?: return false.also {
            Log.i(TAG, "OniiDroid did not list its engine games: ${reply.optJSONObject("error")?.optString("message")}")
        }
        val snapshot = OfferedEngineGames.parse(data) ?: return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val registered = prefs.getStringSet(REGISTERED, emptySet()).orEmpty().toMutableSet()
        val store = GameLibraryStore(context)
        val plan = OfferedEngineGames.plan(snapshot, store.addedPaths(), registered)
        store.addPaths(plan.added)
        registered += plan.added
        if (plan.dropped.isNotEmpty()) store.remove(plan.dropped)
        registered -= plan.dropped.toSet()
        prefs.edit().putStringSet(REGISTERED, registered).putLong(LAST_SYNC, System.currentTimeMillis()).apply()
        val changed = plan.added.isNotEmpty() || plan.dropped.isNotEmpty()
        if (changed) {
            Log.i(TAG, "OniiDroid's games: ${plan.added.size} registered, ${plan.dropped.size} dropped")
            observers.forEach { it() }
        }
        // A previously unknown game's pending save report can now be accepted
        // even if the same authenticated broker stayed connected during scans.
        Async.run { DroidtopSaves.flush(context.applicationContext) }
        return changed
    }
}

/** Reconciliation over the API's path-only snapshot. No game folder is written. */
internal object OfferedEngineGames {
    data class Snapshot(val paths: Set<String>, val complete: Boolean)
    data class Plan(val added: List<String>, val dropped: List<String>)

    fun parse(data: JSONObject): Snapshot? {
        if (data.has("ready") && data.opt("ready") != true) return null
        val games = data.optJSONArray("games") ?: return null
        val all = (0 until games.length()).mapNotNull { index ->
            (games.optJSONObject(index)?.opt("path") as? String)?.takeIf {
                it.isNotBlank() && File(it).isAbsolute
            }
        }
        // Absence must be authoritative, never inferred from a missing or
        // malformed completeness flag or a mixed-validity reply.
        return Snapshot(all.toSet(), data.opt("complete") == true && all.size == games.length())
    }

    fun plan(snapshot: Snapshot, onHome: Set<String>, registered: Set<String>): Plan {
        val offered = snapshot.paths
        // Existing identical paths need no filesystem work. Resolve aliases
        // only when a new path or possible removal makes comparison necessary.
        val additions = offered - onHome
        val possibleDrops = if (snapshot.complete) registered - offered else emptySet()
        val cache = HashMap<String, String>()
        fun identity(path: String): String = cache.getOrPut(path) {
            runCatching { File(path).canonicalPath }.getOrDefault(File(path).absolutePath)
        }
        val existing by lazy { onHome.mapTo(HashSet(), ::identity) }
        val added = additions.asSequence()
            .filter { File(it).isDirectory }
            .map { path -> identity(path) to path }
            .filterNot { it.first in existing }
            .distinctBy { it.first }
            // Keep the offered path exactly as OniiDroid supplied it. The
            // existing saves API matches the game's actual offered path;
            // canonical identity here only prevents duplicate local rows.
            .map { it.second }
            .toList()
        val offeredIdentities by lazy { offered.mapTo(HashSet(), ::identity) }
        val dropped = possibleDrops.filter { path ->
            val folder = File(path)
            // A missing mount or inaccessible parent is not evidence that a
            // game was removed. A manual row is never in registered.
            folder.parentFile?.isDirectory == true && !folder.exists() && identity(path) !in offeredIdentities
        }
        return Plan(added, dropped)
    }
}
