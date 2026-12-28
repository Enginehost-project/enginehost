package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SizeClassTest {
    @Test
    fun shortHandheldsUseFullLibraryAndTallWindowsMayShowAnExplicitGamePane() {
        assertFalse(SizeClass.gamePane(853, 480))
        assertFalse(SizeClass.gamePane(960, 540))
        assertFalse(SizeClass.gamePane(1280, 599))
        assertFalse(SizeClass.gamePane(839, 800))
        assertFalse(SizeClass.gamePane(900, 1400))
        assertFalse(SizeClass.gamePane(900, 900))
        assertTrue(SizeClass.gamePane(840, 600))
        assertTrue(SizeClass.gamePane(1280, 800))
        assertEquals(2, SizeClass.columns(853 - 32, 320, 16))
    }

    @Test
    fun aGridFitsAsManyColumnsAsTheWidthAllowsAndAlwaysOne() {
        // 320dp cards with a 16dp gap, in px at 1x.
        assertEquals(1, SizeClass.columns(360, 320, 16))
        assertEquals(1, SizeClass.columns(100, 320, 16))
        assertEquals(2, SizeClass.columns(700, 320, 16))
        assertEquals(3, SizeClass.columns(1000, 320, 16))
        assertEquals(1, SizeClass.columns(800, 0, 16))
    }
}
