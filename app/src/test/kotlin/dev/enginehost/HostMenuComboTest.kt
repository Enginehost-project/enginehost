package dev.enginehost

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule the host menu shortcut lives by: the press that completes the
 * combination never reaches the game, nor does anything else the person
 * does with those buttons until they let go, and the one press that did
 * reach the game is released rather than left held down.
 */
class HostMenuComboTest {
    private val select = KeyEvent.KEYCODE_BUTTON_SELECT
    private val start = KeyEvent.KEYCODE_BUTTON_START
    private val a = KeyEvent.KEYCODE_BUTTON_A

    private fun combo() = HostMenuCombo(HostMenuHotkeyStore.DEFAULT_COMBO)

    @Test
    fun `the default combination is select and start`() {
        assertEquals(setOf(select, start), HostMenuHotkeyStore.DEFAULT_COMBO)
    }

    @Test
    fun `a button outside the combination is never touched`() {
        val combo = combo()
        assertTrue(combo.down(a) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.up(a) is HostMenuCombo.Verdict.Pass)
    }

    @Test
    fun `the first press reaches the game and the completing press does not`() {
        val combo = combo()
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        val opened = combo.down(start)
        assertTrue(opened is HostMenuCombo.Verdict.Open)
        assertEquals(setOf(select), (opened as HostMenuCombo.Verdict.Open).stuck)
    }

    @Test
    fun `every release of a member is consumed once the menu has opened`() {
        val combo = combo()
        combo.down(select)
        combo.down(start)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Consume)
    }

    @Test
    fun `holding the combination does not open the menu twice`() {
        val combo = combo()
        combo.down(select)
        combo.down(start)
        // Android repeats ACTION_DOWN while a button is held.
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Consume)
    }

    @Test
    fun `letting go re-arms the shortcut`() {
        val combo = combo()
        combo.down(select)
        combo.down(start)
        combo.up(start)
        combo.up(select)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Open)
    }

    @Test
    fun `a member pressed and released on its own is ordinary input`() {
        val combo = combo()
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Pass)
    }

    @Test
    fun `a one button shortcut opens on its own press and leaves nothing stuck`() {
        val combo = HostMenuCombo(setOf(select))
        val opened = combo.down(select)
        assertTrue(opened is HostMenuCombo.Verdict.Open)
        assertEquals(emptySet<Int>(), (opened as HostMenuCombo.Verdict.Open).stuck)
    }

    private fun openChord(combo: HostMenuCombo) {
        combo.down(select)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Open)
    }

    @Test
    fun `focus lost while open then no old releases, a fresh full chord opens at once`() {
        val combo = combo()
        openChord(combo)
        combo.focusLost()
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        val opened = combo.down(start)
        assertTrue(opened is HostMenuCombo.Verdict.Open)
        assertEquals(setOf(select), (opened as HostMenuCombo.Verdict.Open).stuck)
    }

    @Test
    fun `late old releases and repeats after focus loss are consumed`() {
        val combo = combo()
        openChord(combo)
        combo.focusLost()
        assertTrue(combo.down(select, repeated = true) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.down(start, repeated = true) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Consume)
        // Each orphan is spent once; the shortcut then behaves normally.
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Open)
    }

    @Test
    fun `a late old release does not disturb a fresh chord of the other member`() {
        val combo = combo()
        openChord(combo)
        combo.focusLost()
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Open)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Consume)
    }

    @Test
    fun `after focus loss a new chord still releases and re-arms normally`() {
        val combo = combo()
        openChord(combo)
        combo.focusLost()
        combo.down(select)
        combo.down(start)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Open)
    }

    @Test
    fun `a member pressed again before the others are released stays suppressed`() {
        val combo = combo()
        openChord(combo)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Consume)
        combo.focusLost()
        assertTrue(combo.down(start, repeated = true) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.up(start) is HostMenuCombo.Verdict.Consume)
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Open)
    }

    @Test
    fun `focus loss outside an engaged chord changes nothing`() {
        val combo = combo()
        combo.focusLost()
        assertTrue(combo.down(a) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.up(a) is HostMenuCombo.Verdict.Pass)
        // A lone held member stays held: its partner still completes the chord.
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        combo.focusLost()
        assertTrue(combo.down(start) is HostMenuCombo.Verdict.Open)
        // A repeat of a member with nothing abandoned is still ordinary.
        val fresh = combo()
        combo.up(start)
        combo.up(select)
        fresh.focusLost()
        assertTrue(fresh.down(select, repeated = true) is HostMenuCombo.Verdict.Pass)
        assertTrue(fresh.up(select) is HostMenuCombo.Verdict.Pass)
    }

    @Test
    fun `back opens the host menu on release only`() {
        val back = KeyEvent.KEYCODE_BACK
        assertTrue(HostBack.opensMenu(back, KeyEvent.ACTION_UP, cancelled = false))
        assertFalse(HostBack.opensMenu(back, KeyEvent.ACTION_DOWN, cancelled = false))
        assertFalse(HostBack.opensMenu(back, KeyEvent.ACTION_UP, cancelled = true))
        assertFalse(HostBack.opensMenu(a, KeyEvent.ACTION_UP, cancelled = false))
    }

    @Test
    fun `a frame that is all black is blank and one lit pixel is not`() {
        val black = IntArray(256) { 0xFF000000.toInt() }
        assertTrue(isBlankFrame(black))
        val lit = black.copyOf().also { it[17] = 0xFF204080.toInt() }
        assertFalse(isBlankFrame(lit))
    }

    @Test
    fun `an empty shortcut never fires`() {
        val combo = HostMenuCombo(emptySet())
        assertTrue(combo.down(select) is HostMenuCombo.Verdict.Pass)
        assertTrue(combo.up(select) is HostMenuCombo.Verdict.Pass)
    }
}
