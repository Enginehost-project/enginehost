package dev.enginehost

/**
 * The one place a layout decision reads the window's size (mytop-project/tracker#234).
 * Layouts key off the window's own width and height in dp, which Android
 * reports per window, so a tablet, a foldable, a split-screen half and a
 * freeform window each get the answer for the space they really have, where
 * `layout` and `layout-land` only know which way the device is turned.
 * Width classes are the Material ones: compact under 600dp, medium to 839dp,
 * expanded from 840dp.
 */
object SizeClass {
    const val EXPANDED_MIN_DP = 840

    /** A wide settings window uses a category rail and one complete detail pane. */
    fun settingsCategories(widthDp: Int): Boolean = widthDp >= 600

    /** Leave most of the real window for the detail pane, not the category rail. */
    fun settingsRailWidthDp(widthDp: Int): Int = (widthDp * 0.30f).toInt().coerceIn(180, 252)

    /** Short windows show one shelf and keep game details as a separate screen. */
    const val SHORT_HEIGHT_DP = 600

    /** A detail pane must have both width and height; it is shown only after a game is chosen. */
    fun gamePane(widthDp: Int, heightDp: Int): Boolean =
        widthDp >= EXPANDED_MIN_DP && heightDp >= SHORT_HEIGHT_DP && widthDp > heightDp

    /**
     * How many columns of at least [minColumnPx] fit in [widthPx], and always one. A grid sizes
     * itself by the room it has, not by a column count written for one orientation.
     */
    fun columns(widthPx: Int, minColumnPx: Int, gapPx: Int): Int =
        if (minColumnPx <= 0) 1 else ((widthPx + gapPx) / (minColumnPx + gapPx)).coerceAtLeast(1)
}
