package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Real XML resources and the width policy the Settings Activity consumes. */
class SettingsPresentationTest {
    private val root = File("src/main/res")
    private val ns = "http://schemas.android.com/apk/res/android"
    private fun xml(path: String): Element =
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(root, path)).documentElement

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
    private fun Element.id(): String = getAttributeNS(ns, "id").removePrefix("@+id/")
    private fun dim(path: String, name: String): String =
        xml(path).children().single { it.getAttribute("name") == name }.textContent.trim()

    @Test
    fun narrowAndWideUseOneSettingsSourceWithEachCategoryMemberExactlyOnce() {
        assertFalse(File(root, "layout-w600dp/activity_settings.xml").exists())
        val scroll = xml("layout/activity_settings.xml")
        assertEquals("settingsScroll", scroll.id())
        assertEquals("true", scroll.getAttributeNS(ns, "fillViewport"))
        assertEquals("vertical", scroll.getAttributeNS(ns, "scrollbars"))
        val expected = listOf(
            "settingsHeader",
            "settingsStorageHeading", "settingsStorageCard",
            "settingsUpdatesHeading", "settingsUpdatesCard",
            "settingsAppearanceHeading", "settingsAppearanceCard",
            "settingsLaunchAccessHeading", "settingsLaunchAccessCard",
            "settingsTextServicesHeading", "settingsTextServicesCard", "privacySection",
            "settingsAboutHeading", "settingsAboutCard",
        )
        assertEquals(expected, scroll.children().single().children().map { it.id() })
        val ids = scroll.getElementsByTagName("*")
        val actual = (0 until ids.length).mapNotNull { (ids.item(it) as? Element)?.id()?.takeIf(String::isNotBlank) }
        assertEquals(actual.distinct(), actual)
        for (id in listOf("saveRootRow", "updateFrequencyRow", "appearanceRow", "launchAccessRow", "readAloudSwitch", "privacySection", "appVersionRow", "installAppUpdateButton", "backButton")) {
            assertTrue(id, id in actual)
        }
    }

    @Test
    fun offerUsesCurrentPublicProjectNameAndNoNewPreferenceKey() {
        val strings = xml("values/strings.xml")
        for (name in listOf("droidtop_line", "droidtop_get", "droidtop_open", "droidtop_suggest")) {
            val value = strings.children().single { it.getAttribute("name") == name }.textContent
            assertTrue(value.contains("OniiDroid"))
            assertFalse(value.contains("droidtop", ignoreCase = true))
        }
        val source = File("src/main/kotlin/dev/enginehost/DroidtopOffer.kt").readText()
        assertTrue(source.contains("https://github.com/mytop-project/oniidroid/releases"))
        assertTrue(source.contains("""PREFERENCES = "droidtop-offer""""))
    }

    @Test
    fun libraryLeavesAllWidthToRealGameArtBeforeAnExplicitPaneSelection() {
        val main = xml("layout/activity_main.xml")
        val nodes = main.getElementsByTagName("*")
        val elements = (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
        val library = elements.single { it.id() == "libraryColumn" }
        val pane = elements.single { it.id() == "gamePane" }
        assertEquals("1", library.getAttributeNS(ns, "layout_weight"))
        assertEquals("gone", pane.getAttributeNS(ns, "visibility"))
        assertTrue(pane.children().isEmpty())
        assertTrue(elements.none { it.id() == "gamePaneEmpty" })
    }

    @Test
    fun handheldAndDockedWidthsLeaveRoomForActualSettingsDetails() {
        assertFalse(SizeClass.settingsCategories(400))
        for (width in listOf(600, 853, 960, 1280)) {
            assertTrue(SizeClass.settingsCategories(width))
            val rail = SizeClass.settingsRailWidthDp(width)
            assertTrue(rail in 180..252)
            assertTrue(width - rail >= 420)
        }
    }

    @Test
    fun shortSettingsRailBudgetsSixFullTouchTargetsBelowTheTitle() {
        val compact = "values-land/dimens.xml"
        val standard = "values/dimens.xml"
        val tall = "values-h600dp-land/dimens.xml"
        fun dp(file: String, key: String) = dim(file, key).removeSuffix("dp").toInt()

        // 450dp less status, navigation and controller hints. Allow 30dp for
        // the default-scale heading. Larger fonts can still scroll the rail.
        val row = dp(standard, "eh_touch_target") + dp(compact, "eh_settings_category_gap")
        val header = dp(compact, "eh_screen_padding_v") + 30 + dp(compact, "eh_settings_category_heading_gap")
        assertEquals("22sp", dim(compact, "eh_settings_title_text"))
        assertTrue(header + 6 * row <= 450 - 24 - 48 - 48)
        for (role in listOf("eh_settings_category_gap", "eh_settings_category_heading_gap", "eh_settings_title_text")) {
            assertEquals(dim(standard, role), dim(tall, role))
        }
    }

    @Test
    fun compactLandscapeRetainsTouchAndAccessibleSpRolesAndTallLandscapeRestoresDefaults() {
        val standard = "values/dimens.xml"
        val compact = "values-land/dimens.xml"
        val tall = "values-h600dp-land/dimens.xml"
        assertEquals("48dp", dim(standard, "eh_touch_target"))
        assertEquals("48dp", dim(compact, "eh_row_height"))
        assertEquals("56dp", dim(tall, "eh_row_height"))
        assertEquals("12dp", dim(compact, "eh_settings_section_gap"))
        assertEquals("24dp", dim(tall, "eh_settings_section_gap"))
        for (name in listOf("eh_screen_title_text", "eh_item_title_text", "eh_body_text")) {
            val original = dim(standard, name)
            val reduced = dim(compact, name)
            assertTrue(original.endsWith("sp") && reduced.endsWith("sp"))
            assertTrue(reduced.removeSuffix("sp").toInt() >= 16)
            assertTrue(reduced.removeSuffix("sp").toInt() < original.removeSuffix("sp").toInt())
            assertEquals(original, dim(tall, name))
        }
        assertTrue(xml(compact).children().none { it.getAttribute("name") == "eh_touch_target" })
        assertTrue(xml(tall).children().none { it.getAttribute("name") == "eh_touch_target" })
    }
}
