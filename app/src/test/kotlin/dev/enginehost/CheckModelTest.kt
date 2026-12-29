package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-update check's presentation state, without Android. */
class CheckModelTest {
    private fun completed(model: CheckModel<String>): Result<String> =
        (model.state as CheckStatus.Completed<String>).result

    @Test
    fun beginRejectsADuplicateWhileInFlight() {
        val model = CheckModel<String>()
        assertTrue(model.begin())
        assertFalse(model.begin())
        assertFalse(model.clear())
        assertEquals(CheckStatus.Checking, model.state)
    }

    @Test
    fun resultSurvivesAnObserverChangeAndArrivesOnce() {
        val model = CheckModel<String>()
        val first = mutableListOf<CheckStatus<String>>()
        val firstObserver: (CheckStatus<String>) -> Unit = { first += it }
        model.attach(firstObserver)
        model.begin()
        model.detach(firstObserver)
        assertTrue(model.complete(Result.success("2.0")))
        assertFalse(model.complete(Result.success("3.0")))
        assertEquals(listOf(CheckStatus.Idle, CheckStatus.Checking), first)
        val second = mutableListOf<CheckStatus<String>>()
        model.attach { second += it }
        assertEquals(1, second.size)
        assertEquals("2.0", completed(model).getOrNull())
        assertEquals("2.0", (second.single() as CheckStatus.Completed<String>).result.getOrNull())
    }

    @Test
    fun recheckClearsTheOldCandidateAndAFailureLeavesNone() {
        val model = CheckModel<String>()
        model.begin()
        model.complete(Result.success("2.0"))
        assertEquals("2.0", completed(model).getOrNull())
        assertTrue(model.begin())
        assertEquals(CheckStatus.Checking, model.state)
        model.complete(Result.failure(java.io.IOException("offline")))
        assertTrue(completed(model).isFailure)
        assertNull(completed(model).getOrNull())
    }

    @Test
    fun retryAfterFailureAndClear() {
        val model = CheckModel<String>()
        model.begin()
        model.complete(Result.failure(java.io.IOException("offline")))
        assertTrue(model.begin())
        model.complete(Result.success("2.1"))
        assertEquals("2.1", completed(model).getOrNull())
        assertTrue(model.clear())
        assertEquals(CheckStatus.Idle, model.state)
        assertFalse(model.complete(Result.success("late")))
        assertEquals(CheckStatus.Idle, model.state)
    }

    @Test
    fun restoreOnlyOverIdleAndDetachIgnoresAnotherObserver() {
        val model = CheckModel<String>()
        assertTrue(model.restore("2.0"))
        assertFalse(model.restore("3.0"))
        assertEquals("2.0", completed(model).getOrNull())
        val seen = mutableListOf<CheckStatus<String>>()
        val old: (CheckStatus<String>) -> Unit = {}
        val current: (CheckStatus<String>) -> Unit = { seen += it }
        model.attach(old)
        model.attach(current)
        model.detach(old)
        model.clear()
        assertEquals(CheckStatus.Idle, seen.last())
    }
}
