package dev.enginehost

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class RuntimeShutdownTest {
    private class Clock {
        var time = 0L
        fun sleep(ms: Long) { time += ms }
    }

    @Test fun unknownInitialObservationDoesNotTouchRuntime() {
        val clock = Clock()
        var requested = false
        val result = RuntimeShutdown.stop({ null }, { error("no PID probe") }, { requested = true; true }, { clock.time }, clock::sleep)
        assertEquals(RuntimeShutdown.Result.Unconfirmed, result)
        assertFalse(requested)
    }

    @Test fun knownEmptyDoesNotTouchRuntime() {
        val clock = Clock()
        val result = RuntimeShutdown.stop({ emptySet() }, { error("no PID probe") }, { error("no stop request") }, { clock.time }, clock::sleep)
        assertEquals(RuntimeShutdown.Result.NotRunning, result)
    }

    @Test fun waitsForOriginalPidExitEvenAfterListIsEmpty() {
        val clock = Clock()
        var requested: Set<Int>? = null
        val result = RuntimeShutdown.stop(
            { if (requested == null) setOf(17) else emptySet() },
            { assertEquals(17, it); clock.time >= 150 },
            { requested = it; true }, { clock.time }, clock::sleep,
        )
        assertEquals(setOf(17), requested)
        assertEquals(RuntimeShutdown.Result.Ended, result)
        assertEquals(150L, clock.time)
    }

    @Test fun requiresKnownEmptyListAndAllOriginalPidsGone() {
        val original = setOf(11, 22)
        assertFalse(RuntimeShutdown.provenStopped(original, { null }, { true }))
        assertFalse(RuntimeShutdown.provenStopped(original, { setOf(33) }, { true }))
        assertFalse(RuntimeShutdown.provenStopped(original, { emptySet() }, { it == 11 }))
        assertFalse(RuntimeShutdown.provenStopped(emptySet(), { emptySet() }, { true }))
        assertFalse(RuntimeShutdown.provenStopped(setOf(0), { emptySet() }, { true }))
        assertTrue(RuntimeShutdown.provenStopped(original, { emptySet() }, { true }))
        var reads = 0
        assertFalse(RuntimeShutdown.provenStopped(original, { if (reads++ == 0) emptySet() else setOf(33) }, { true }))
    }

    @Test fun persistentUnknownOrNewRuntimeOrLivePidTimesOut() {
        for (condition in 0..2) {
            val clock = Clock()
            var requested = false
            val result = RuntimeShutdown.stop(
                { if (!requested) setOf(17) else when (condition) { 0 -> null; 1 -> setOf(31); else -> emptySet() } },
                { condition != 2 },
                { requested = true; true }, { clock.time }, clock::sleep,
            )
            assertEquals(RuntimeShutdown.Result.Unconfirmed, result)
            assertTrue(requested)
            assertEquals(RuntimeShutdown.TIMEOUT_MS, clock.time)
        }
    }

    @Test fun failedRequestOrProbeCannotClaimExit() {
        val clock = Clock()
        assertEquals(RuntimeShutdown.Result.Unconfirmed, RuntimeShutdown.stop(
            { setOf(17) }, { true }, { false }, { clock.time }, clock::sleep,
        ))
        assertFalse(RuntimeShutdown.provenStopped(setOf(17), { emptySet() }, { throw SecurityException() }))
    }

    @Test fun liveRealProcessCannotBeAcceptedByAnEmptyList() {
        // Synthetic child only, no Android device or user process touched.
        val process = ProcessBuilder("/bin/sleep", "30").start()
        try {
            // Unit tests execute on the host JDK, while Android's test bootclasspath lacks the Java 9 pid method.
            val pid = (java.lang.Process::class.java.getMethod("pid").invoke(process) as Number).toInt()
            assertFalse(RuntimeShutdown.provenStopped(setOf(pid), { emptySet() }, { !process.isAlive }))
            process.destroyForcibly()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertTrue(RuntimeShutdown.provenStopped(setOf(pid), { emptySet() }, { !process.isAlive }))
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
