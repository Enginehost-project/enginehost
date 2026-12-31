package dev.enginehost

import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The staging files of one runtime session's writes through [HostFileBroker]: each write goes to a
 * fresh file beside its destination and becomes that file only on [commit] (the "no partial write is
 * ever visible" contract of plugin-api's EngineFileBroker).
 *
 * Every stage name carries this session's token, so two sessions writing the same save at once (a
 * restart while the old runtime is still going away) never share, truncate or publish each other's
 * stage; before, both used `<name>.isolated-write`. A stage that will not be published is deleted
 * ([abort], [discardAll] when the session ends), where before it stayed in the save folder for good.
 * [sweep] removes what an earlier session that died with writes open left behind.
 *
 * Plain JVM, no Binder, so the unit tests run all of it.
 */
internal class WriteStages(private val token: String = newToken()) {
    private val open = ConcurrentHashMap<String, File>()

    init {
        live.add(token)
    }

    /** A fresh, empty stage for [target], replacing any earlier stage this session had for [relative]. */
    @Synchronized
    fun stage(relative: String, target: File): File {
        open.remove(relative)?.delete()
        val stage = File(target.parentFile, "${target.name}.$token$SUFFIX")
        stage.delete()
        open[relative] = stage
        return stage
    }

    /** Puts [relative]'s stage in place as [target]. Throws when there is none or it cannot be moved. */
    @Synchronized
    fun commit(relative: String, target: File) {
        val stage = open.remove(relative) ?: throw IOException("no write is open for $relative")
        if (!stage.renameTo(target)) {
            stage.delete()
            throw IOException("could not put $relative in place")
        }
    }

    /** Drops [relative]'s stage unpublished; nothing under its name changes. */
    @Synchronized
    fun abort(relative: String) {
        open.remove(relative)?.delete()
    }

    /** The session is over: every stage still open is deleted, and the token is no longer live. */
    @Synchronized
    fun discardAll() {
        open.values.forEach { it.delete() }
        open.clear()
        live.remove(token)
    }

    /** How many writes are open, for the tests and the runtime's own log. */
    val openCount: Int get() = open.size

    companion object {
        const val SUFFIX = ".isolated-write"

        /** A stage untouched this long, by no session alive in this process, is left over. */
        const val STALE_MS = 10L * 60 * 1000

        private const val SWEEP_DEPTH = 4
        private const val SWEEP_ENTRIES = 4096

        /** Tokens of the sessions alive in this process: their stages are never swept. */
        private val live: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private fun newToken(): String = UUID.randomUUID().toString().replace("-", "").take(12)

        fun isStage(name: String): Boolean = name.endsWith(SUFFIX)

        /**
         * Deletes stages under [root] left by sessions that are gone: not live in this process and
         * untouched for [STALE_MS], so a session ending in another process at the same moment keeps
         * its write. Bounded to [SWEEP_DEPTH] levels and [SWEEP_ENTRIES] entries; answers how many it
         * deleted.
         */
        fun sweep(root: File, now: Long = System.currentTimeMillis()): Int {
            var deleted = 0
            var seen = 0
            fun walk(dir: File, depth: Int) {
                val children = dir.listFiles() ?: return
                for (child in children) {
                    if (++seen > SWEEP_ENTRIES) return
                    if (child.isDirectory) {
                        if (depth < SWEEP_DEPTH) walk(child, depth + 1)
                    } else if (isStage(child.name) && !ownedByLive(child.name) && now - child.lastModified() >= STALE_MS) {
                        if (child.delete()) deleted++
                    }
                }
            }
            walk(root, 1)
            return deleted
        }

        private fun ownedByLive(name: String): Boolean {
            val stem = name.removeSuffix(SUFFIX)
            val token = stem.substringAfterLast('.', "")
            return token in live
        }
    }
}
