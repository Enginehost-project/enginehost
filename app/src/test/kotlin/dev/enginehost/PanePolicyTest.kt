package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PanePolicyTest {
    @Test
    fun restoresSurvivingCardWithoutSelectingAnUnrelatedGame() {
        assertEquals("card", PanePolicy.returnFocus("card", { true }, { error("fallback wasn't needed") }))
    }

    @Test
    fun detachedRebuiltOrMissingCardUsesTheCurrentPrimaryAction() {
        assertEquals("primary", PanePolicy.returnFocus("removed", { false }, { "primary" }))
        assertEquals("primary", PanePolicy.returnFocus(null, { true }, { "primary" }))
        assertNull(PanePolicy.returnFocus<String>(null, { true }, { null }))
    }
}
