package dev.enginehost

import java.util.concurrent.atomic.AtomicLong

/**
 * A one-value cache whose entries are stamped with the generation they were
 * loaded under. [invalidate] only bumps the generation: it takes no lock and
 * does no I/O, so a file observer thread can call it while a load is in flight.
 * An entry is served only while its stamp is still the current generation, so a
 * load or write-through that straddled an invalidation can never be served,
 * even if it publishes after the invalidation.
 */
internal class VersionedCache<T : Any>(private val loader: () -> T) {
    private class Entry<T>(val generation: Long, val value: T)

    private val generation = AtomicLong()
    @Volatile private var entry: Entry<T>? = null

    /** The generation to pass to [publish] for a value read from now on. */
    fun generation(): Long = generation.get()

    /** Drops the cached value, and any load or write already in flight. Nonblocking. */
    fun invalidate() {
        generation.incrementAndGet()
    }

    /** The cached value, or a fresh load that is cached only if nothing invalidated meanwhile. */
    fun get(): T {
        val current = generation.get()
        entry?.let { if (it.generation == current) return it.value }
        val loaded = loader()
        publish(current, loaded)
        return loaded
    }

    /**
     * Caches [value] if no [invalidate] happened since [stamp] was taken from
     * [generation]. Returns whether it was kept. (An invalidation racing just
     * after the check leaves an entry that [get] already refuses.)
     */
    fun publish(stamp: Long, value: T): Boolean {
        if (generation.get() != stamp) return false
        entry = Entry(stamp, value)
        return true
    }
}
