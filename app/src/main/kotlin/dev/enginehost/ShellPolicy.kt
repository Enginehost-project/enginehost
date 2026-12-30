package dev.enginehost

/** Where the four destinations are drawn: a compact bar along the top, or Android-style navigation along the bottom. */
enum class NavPlacement { TOP, BOTTOM }

/**
 * What the person is using right now, which decides only whether the pad's hint strip is worth
 * its room on a touch-first window. It is a fact about the last input, never a setting: nothing
 * stores it, and a new process starts at [TOUCH].
 */
enum class InputModality { TOUCH, KEYBOARD, CONTROLLER }

/**
 * The shell's pure decisions, kept apart from any View so they can be tested: where the
 * destinations go for a window of a given size, which hints the strip shows for a given
 * modality, and what input source means which modality. They read the window's own width and
 * height in dp (see [SizeClass]), never the device, its brand or its orientation setting.
 */
object ShellPolicy {
    /** All dimensions in pixels. Each equal-width tab has a margin on both sides. */
    fun stackTopTabs(window: Int, fixed: Int, count: Int, gap: Int, widest: Int): Boolean =
        window > 0 && window - fixed < count * (widest + 2 * gap)


    /**
     * The narrowest window the compact top bar (L1, four icon-and-label tabs, R1) is laid out in
     * without clipping its labels. Narrower windows use bottom navigation whatever their height.
     */
    const val TOP_BAR_MIN_WIDTH_DP = 560

    /**
     * Top bar for a window at least [TOP_BAR_MIN_WIDTH_DP] wide that is not taller than it is
     * wide (853x480, 960x540, a wide tablet); bottom navigation for a tall window (360x780,
     * 400x860, a portrait tablet) and for one too narrow for the bar (a split-screen half).
     * A window whose size Android has not reported keeps the top bar, as every window had it
     * before.
     */
    fun navPlacement(widthDp: Int, heightDp: Int): NavPlacement = when {
        widthDp <= 0 || heightDp <= 0 -> NavPlacement.TOP
        widthDp < TOP_BAR_MIN_WIDTH_DP || heightDp > widthDp -> NavPlacement.BOTTOM
        else -> NavPlacement.TOP
    }

    /**
     * Which of a screen's [hints] the strip draws. The top-bar layout is the handheld one and
     * always shows all of them. A bottom-navigation window is touch-first: the strip appears,
     * with every hint, once the controller is used, and goes again when touch returns. A hint
     * that is a touch control's only route (one with no button or menu of its own on the screen)
     * stays whatever the modality, so hiding the strip never takes an action away.
     */
    fun <T> visibleHints(placement: NavPlacement, modality: InputModality, hints: List<T>, touchRoute: (T) -> Boolean): List<T> =
        if (placement == NavPlacement.TOP || modality == InputModality.CONTROLLER) hints else hints.filter(touchRoute)

}

/**
 * The last input's [InputModality], process-wide so that a controller moving between destinations
 * (each its own Activity) and a rotation (which recreates one) keep it. Memory only: it is not
 * saved, not a setting, and the next process starts at touch.
 */
class ModalityTracker(initial: InputModality = InputModality.TOUCH) {
    @Volatile
    var current: InputModality = initial
        private set

    /** Records [next] (null is no evidence and changes nothing); true when that changed the modality. */
    fun observe(next: InputModality?): Boolean {
        if (next == null || next == current) return false
        current = next
        return true
    }

    companion object {
        /** The one the shell reads and writes. */
        val shared = ModalityTracker()
    }
}
