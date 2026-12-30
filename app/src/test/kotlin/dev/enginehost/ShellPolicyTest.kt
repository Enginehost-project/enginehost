package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ShellPolicyTest {
    @Test
    fun portraitReclaimsGuttersOnlyWhenTheScaledTabNeedsThem() {
        // 360dp phone at 320dpi. The widest tab includes its own internal padding.
        assertFalse(ShellPolicy.tabsNeedRoom(720, 16, 4, 8, 160))
        assertTrue(ShellPolicy.tabsNeedRoom(720, 16, 4, 8, 161))
        assertFalse(ShellPolicy.tabsNeedRoom(800, 16, 4, 8, 161))
    }

    @Test
    fun landscapeKeepsShouldersAndFitsTheWidestScaledLabel() {
        // 560dp at 320dpi, 16dp edges, two 48dp shoulders, four tabs with 4dp margins.
        assertFalse(ShellPolicy.tabsNeedRoom(1120, 256, 4, 8, 200))
        assertTrue(ShellPolicy.tabsNeedRoom(1120, 256, 4, 8, 201))
        assertTrue(ShellPolicy.tabsNeedRoom(1120, 256, 4, 8, 220))
        assertFalse(ShellPolicy.tabsNeedRoom(1706, 256, 4, 8, 220))
        assertTrue(ShellPolicy.tabsNeedRoom(560, 128, 4, 4, 110))
        assertFalse(ShellPolicy.tabsNeedRoom(0, 256, 4, 8, 220))
    }

    // --- Where the destinations go, from the window's own size ---------------------------------

    @Test
    fun landscapeHandheldsKeepTheCompactTopBar() {
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(853, 480))
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(960, 540))
    }

    @Test
    fun tallPhoneWindowsGetBottomNavigation() {
        assertEquals(NavPlacement.BOTTOM, ShellPolicy.navPlacement(360, 780))
        assertEquals(NavPlacement.BOTTOM, ShellPolicy.navPlacement(400, 860))
    }

    @Test
    fun wideAndTallWindowsAreJudgedByTheirOwnDimensionsNotTheDevice() {
        // A landscape tablet or desktop window keeps the top bar; a portrait tablet is a tall window.
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(1280, 800))
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(1920, 1080))
        assertEquals(NavPlacement.BOTTOM, ShellPolicy.navPlacement(800, 1280))
        // Square is not taller than wide, and 600dp holds the bar.
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(600, 600))
        assertEquals(NavPlacement.BOTTOM, ShellPolicy.navPlacement(600, 601))
    }

    @Test
    fun splitScreenHalvesFollowTheSpaceTheyReallyHave() {
        // Half of a 853x480 handheld: too narrow for the bar, and taller than wide.
        assertEquals(NavPlacement.BOTTOM, ShellPolicy.navPlacement(426, 480))
        // Half of a 960x540 window stacked above the other: still wide enough for the bar.
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(960, 270))
        // Too narrow for the bar even though short and wide-ish.
        assertEquals(NavPlacement.BOTTOM, ShellPolicy.navPlacement(559, 400))
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(ShellPolicy.TOP_BAR_MIN_WIDTH_DP, 400))
    }

    @Test
    fun aWindowWhoseSizeIsNotReportedKeepsTheTopBar() {
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(0, 0))
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(0, 780))
        assertEquals(NavPlacement.TOP, ShellPolicy.navPlacement(360, 0))
    }

    // --- The hint strip ----------------------------------------------------------------------

    private class Hit(val name: String, val touchRoute: Boolean = false)

    private val hits = listOf(Hit("A"), Hit("B"), Hit("X"), Hit("Y", touchRoute = true))

    private fun shown(placement: NavPlacement, modality: InputModality) =
        ShellPolicy.visibleHints(placement, modality, hits) { it.touchRoute }.map { it.name }

    @Test
    fun theTopBarLayoutAlwaysShowsEveryHint() {
        for (modality in InputModality.entries) {
            assertEquals(listOf("A", "B", "X", "Y"), shown(NavPlacement.TOP, modality))
        }
    }

    @Test
    fun theBottomNavigationLayoutShowsTheStripOnlyForTheController() {
        assertEquals(listOf("A", "B", "X", "Y"), shown(NavPlacement.BOTTOM, InputModality.CONTROLLER))
        // Touch and keyboard hide the strip, but a hint touch has no other route to stays.
        assertEquals(listOf("Y"), shown(NavPlacement.BOTTOM, InputModality.TOUCH))
        assertEquals(listOf("Y"), shown(NavPlacement.BOTTOM, InputModality.KEYBOARD))
        assertEquals(emptyList<String>(), ShellPolicy.visibleHints(NavPlacement.BOTTOM, InputModality.TOUCH, listOf(Hit("A"))) { it.touchRoute }.map { it.name })
    }

    // --- Modality transitions -----------------------------------------------------------------

    @Test
    fun aNewTrackerStartsAtTouchAndOnlyRealChangesAreReported() {
        val tracker = ModalityTracker()
        assertEquals(InputModality.TOUCH, tracker.current)
        assertFalse(tracker.observe(null))
        assertFalse(tracker.observe(InputModality.TOUCH))
        assertTrue(tracker.observe(InputModality.CONTROLLER))
        assertFalse(tracker.observe(InputModality.CONTROLLER))
        assertFalse("a system key says nothing", tracker.observe(null))
        assertEquals(InputModality.CONTROLLER, tracker.current)
        assertTrue(tracker.observe(InputModality.TOUCH))
        assertEquals(InputModality.TOUCH, tracker.current)
    }

    @Test
    fun theStripAppearsWithTheControllerStaysAcrossDestinationSwitchesAndGoesWhenTouchReturns() {
        val tracker = ModalityTracker()
        fun strip() = ShellPolicy.visibleHints(NavPlacement.BOTTOM, tracker.current, hits) { it.touchRoute }.map { it.name }

        // Opened by touch in a portrait window: no strip.
        assertEquals(emptyList<String>(), strip().filterNot { it == "Y" })
        // A and L1 on the pad: the strip is there, and the next destination's screen, which reads the same
        // tracker when it builds its content, starts with it still shown.
        tracker.observe(InputModality.CONTROLLER)
        assertEquals(listOf("A", "B", "X", "Y"), strip())
        val nextScreenSeesTheController = tracker.current
        assertEquals(InputModality.CONTROLLER, nextScreenSeesTheController)
        // Keyboard arrows after the pad are keyboard use: strip goes, then the pad brings it back.
        tracker.observe(InputModality.KEYBOARD)
        assertEquals(listOf("Y"), strip())
        tracker.observe(InputModality.CONTROLLER)
        assertEquals(listOf("A", "B", "X", "Y"), strip())
        // A tap puts it away again.
        tracker.observe(InputModality.TOUCH)
        assertEquals(listOf("Y"), strip())
    }

    // --- The shell's resources and sources -----------------------------------------------------

    private val main = File("src/main")

    @Test
    fun navigationItemsAreAtLeast48dpAndCarryTheirNames() {
        assertTrue("run from the app module: ${main.absolutePath}", main.isDirectory)
        val dimens = File(main, "res/values/dimens.xml").readText()
        val target = Regex("""<dimen name="eh_touch_target">(\d+)dp</dimen>""").find(dimens)?.groupValues?.get(1)?.toInt()
        assertTrue("eh_touch_target is ${target}dp", target != null && target >= 48)
        val strings = File(main, "res/values/strings.xml").readText() + File(main, "res/values/shell_navigation_strings.xml").readText()
        for (name in listOf("nav_library", "nav_cores", "nav_controls", "nav_settings", "tab_previous", "tab_next", "nav_role_tab")) {
            assertTrue("string $name", strings.contains("""name="$name">"""))
        }
    }

    @Test
    fun theShellDrawsOnlyWithTheSemanticPaletteNotNewColours() {
        for (name in listOf("DestinationBar.kt", "ShellPolicy.kt", "EnginehostActivity.kt")) {
            val source = File(main, "kotlin/dev/enginehost/$name").readText()
            assertFalse("$name has a literal colour", Regex("""Color\.parseColor|Color\.rgb|Color\.argb|0x[fF]{2}[0-9a-fA-F]{6}|"#[0-9a-fA-F]{6,8}"""").containsMatchIn(source))
        }
    }
}
