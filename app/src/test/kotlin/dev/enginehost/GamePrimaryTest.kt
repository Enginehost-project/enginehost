package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GamePrimaryTest {
    @Test
    fun theButtonFollowsWhetherACoreFitsAndMayRun() {
        assertEquals(GamePrimary.GET_CORE, GamePrimary.forResolved(resolved = false, approved = false))
        assertEquals(GamePrimary.APPROVE_CORE, GamePrimary.forResolved(resolved = true, approved = false))
        assertEquals(GamePrimary.PLAY, GamePrimary.forResolved(resolved = true, approved = true))
    }

    @Test
    fun everyCombinationOfMissingStaleApprovedAndUnapproved() {
        // resolved, approved, stale -> button. A runnable core always wins over a stale one.
        val expected = mapOf(
            Triple(false, false, false) to GamePrimary.GET_CORE,
            Triple(false, false, true) to GamePrimary.UPDATE_CORE,
            Triple(false, true, false) to GamePrimary.GET_CORE,
            Triple(false, true, true) to GamePrimary.UPDATE_CORE,
            Triple(true, false, false) to GamePrimary.APPROVE_CORE,
            Triple(true, false, true) to GamePrimary.APPROVE_CORE,
            Triple(true, true, false) to GamePrimary.PLAY,
            Triple(true, true, true) to GamePrimary.PLAY,
        )
        expected.forEach { (input, button) ->
            val (resolved, approved, stale) = input
            assertEquals(input.toString(), button, GamePrimary.forResolved(resolved, approved, stale))
        }
    }

    @Test
    fun theOldTwoArgumentFormTreatsAMissingCoreAsAbsent() {
        assertEquals(GamePrimary.GET_CORE, GamePrimary.forResolved(resolved = false, approved = true))
    }

    @Test
    fun aButtonThatCannotActIsDisabledAndTheOthersAreNot() {
        assertFalse(GamePrimary.FOLDER_MISSING.enabled)
        assertFalse(GamePrimary.NOT_SUPPORTED.enabled)
        listOf(GamePrimary.PLAY, GamePrimary.GET_CORE, GamePrimary.UPDATE_CORE, GamePrimary.APPROVE_CORE, GamePrimary.SET_UP)
            .forEach { assertTrue(it.name, it.enabled) }
    }
}
