package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VersionedCacheTest {
    private fun CountDownLatch.await5() = assertTrue(await(5, TimeUnit.SECONDS))

    @Test
    fun aHitDoesNotLoadAgain() {
        val loads = AtomicInteger()
        val cache = VersionedCache { "v${loads.incrementAndGet()}" }
        assertEquals("v1", cache.get())
        assertEquals("v1", cache.get())
        assertEquals(1, loads.get())
    }

    @Test
    fun invalidationAfterAFillForcesAReload() {
        val loads = AtomicInteger()
        val cache = VersionedCache { "v${loads.incrementAndGet()}" }
        assertEquals("v1", cache.get())
        cache.invalidate()
        assertEquals("v2", cache.get())
        assertEquals("v2", cache.get())
        assertEquals(2, loads.get())
    }

    @Test
    fun invalidationDuringAnInFlightLoadIsNotLost() {
        val inLoad = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loads = AtomicInteger()
        val cache = VersionedCache {
            val n = loads.incrementAndGet()
            if (n == 1) {
                inLoad.countDown()
                release.await5()
                "old"
            } else "new"
        }
        var first: String? = null
        val reader = Thread { first = cache.get() }
        reader.start()
        inLoad.await5()
        cache.invalidate() // the only event, while old data is already read
        release.countDown()
        reader.join(5000)
        assertEquals("old", first) // that caller raced the change; fine
        assertEquals("new", cache.get()) // but the stale value was not kept
        assertEquals(2, loads.get())
    }

    @Test
    fun invalidationIsNotBlockedByALoad() {
        val inLoad = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cache = VersionedCache {
            inLoad.countDown()
            release.await5()
            "x"
        }
        val reader = Thread { cache.get() }
        reader.start()
        inLoad.await5()
        cache.invalidate() // returns while the load is still blocked
        release.countDown()
        reader.join(5000)
    }

    @Test
    fun aStaleWriteThroughIsRejected() {
        val cache = VersionedCache { "disk" }
        val stamp = cache.generation()
        cache.invalidate() // another writer's rename, seen by the observer
        assertFalse(cache.publish(stamp, "mine"))
        assertEquals("disk", cache.get())
    }

    @Test
    fun aWriteThroughWithNoInterveningInvalidationIsKept() {
        val loads = AtomicInteger()
        val cache = VersionedCache { loads.incrementAndGet() }
        val stamp = cache.generation()
        assertTrue(cache.publish(stamp, 42))
        assertEquals(42, cache.get())
        assertEquals(0, loads.get())
    }

    @Test
    fun anInvalidationAfterAWriteThroughDropsIt() {
        val cache = VersionedCache { "disk" }
        assertTrue(cache.publish(cache.generation(), "mine"))
        cache.invalidate()
        assertEquals("disk", cache.get())
    }
}
