package dev.enginehost

import org.junit.Assert.*
import org.junit.Test

class SettingsNavigationTest {
    @Test fun portraitStartsAtListAndBackRestoresTheSameCategory() {
        val nav = SettingsNavigation(false, null, false, false)
        assertTrue(nav.categoriesVisible)
        assertFalse(nav.detailVisible)
        assertTrue(nav.select("updates"))
        assertFalse(nav.categoriesVisible)
        assertTrue(nav.detailVisible)
        assertTrue(nav.back())
        assertTrue(nav.categoriesVisible)
        assertEquals("updates", nav.selected)
        assertFalse(nav.back())
    }

    @Test fun landscapeKeepsRailAndDetailAndDoesNotPopCategory() {
        val nav = SettingsNavigation(true, "storage", true, false)
        assertTrue(nav.categoriesVisible)
        assertTrue(nav.detailVisible)
        assertTrue(nav.select("text"))
        assertEquals("text", nav.selected)
        assertTrue(nav.categoriesVisible)
        assertTrue(nav.detailVisible)
        assertFalse(nav.back())
    }

    @Test fun selectedDetailSurvivesWindowChangesAndListReturn() {
        val wide = SettingsNavigation(true, null, true, false)
        wide.select("updates")
        val portrait = SettingsNavigation(false, wide.selected, wide.detailOpen, false)
        assertTrue(portrait.detailVisible)
        assertEquals("updates", portrait.selected)
        portrait.back()
        val wideAgain = SettingsNavigation(true, portrait.selected, portrait.detailOpen, false)
        assertTrue(wideAgain.detailVisible)
        assertTrue(wideAgain.categoriesVisible)
        val portraitAgain = SettingsNavigation(false, wideAgain.selected, wideAgain.detailOpen, false)
        assertFalse(portraitAgain.detailVisible)
        assertEquals("updates", portraitAgain.selected)
    }

    @Test fun unavailablePrivacyCannotBeOpenedOrRestored() {
        val hidden = SettingsNavigation(false, "privacy", false, false)
        assertFalse(hidden.available.contains("privacy"))
        assertEquals("storage", hidden.selected)
        assertFalse(hidden.select("privacy"))
        hidden.setPrivacyAvailable(true)
        assertTrue(hidden.select("privacy"))
        hidden.setPrivacyAvailable(false)
        assertEquals("storage", hidden.selected)
        assertTrue(hidden.categoriesVisible)
        assertFalse(hidden.detailVisible)
        assertFalse(hidden.select("unknown"))
        assertEquals(listOf("storage", "updates", "appearance", "launch", "text", "about"), hidden.available)
    }

    @Test fun deepLinkOpensSameAboutOrSavesDetailInCompactMode() {
        for (id in listOf("about", "storage")) {
            val nav = SettingsNavigation(false, id, true, false)
            assertEquals(id, nav.selected)
            assertTrue(nav.detailVisible)
            assertTrue(nav.back())
        }
    }
}
