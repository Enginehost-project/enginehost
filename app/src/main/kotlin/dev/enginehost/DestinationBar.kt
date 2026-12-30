package dev.enginehost

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.graphics.Typeface
import android.widget.FrameLayout
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * The four [Destination]s of a destination screen, drawn for the window it is in ([ShellPolicy.navPlacement]).
 *
 * [NavPlacement.TOP] is the handheld's bar along the top: the four tabs in a row, icon beside
 * or above its label, this one marked, between the L1 and R1 glyphs that move left and right along it. The bar
 * runs the way the shoulder buttons move (owner, mytop-project/tracker#644: "move the enginehost
 * tab bar to the top or bottom, so it's more consistent with how it actually moves, mapped to l1
 * and r1"). [NavPlacement.BOTTOM] is the navigation bar of a tall window: four equal items, icon
 * above label, this one on the accent's container, and no shoulder glyphs, which a phone has no
 * use for there. Exactly one of the two is ever in a screen.
 *
 * Touch picks a tab or presses a glyph; no item takes focus, so the D-pad moves within a screen's
 * content and never into its chrome, and the selected item's fill is never mistaken for the
 * focus ring (which only content has). A screen reader reads each item as a selectable tab of
 * four.
 *
 * The bar sits in the window's content, so the system bars and their gestures keep the room the
 * window already leaves them: it adds no inset handling of its own.
 */
object DestinationBar {
    fun create(context: Context, current: Destination, placement: NavPlacement, onPick: (Destination) -> Unit): LinearLayout =
        when (placement) {
            NavPlacement.TOP -> top(context, current, onPick)
            NavPlacement.BOTTOM -> bottom(context, current, onPick)
        }

    private fun top(context: Context, current: Destination, onPick: (Destination) -> Unit): LinearLayout {
        val res = context.resources
        val gap = res.getDimensionPixelSize(R.dimen.eh_space_xs)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.eh_surface))
            val h = res.getDimensionPixelSize(R.dimen.eh_screen_padding_h)
            val vertical = res.getDimensionPixelSize(R.dimen.eh_chrome_padding_v)
            setPadding(h, vertical, h, vertical)
        }
        val previous = shoulder(context, "L1") { onPick(Destinations.neighbour(current, -1)) }
        val next = shoulder(context, "R1") { onPick(Destinations.neighbour(current, 1)) }
        val tabs = Destination.entries.map { tab(context, it, selected = it == current, onPick) }
        // Measure the actual translated, scaled labels before equal weights constrain them.
        // Keep all four icons aligned even when only the longest label needs extra room.
        val fixed = bar.paddingLeft + bar.paddingRight + naturalWidth(previous) + naturalWidth(next)
        val stack = needsRoom(context, tabs, fixed, gap)
        bar.addView(previous)
        tabs.forEach { item ->
            if (stack) {
                item.orientation = LinearLayout.VERTICAL
                item.getChildAt(1).setPadding(0, 0, 0, 0)
            }
            bar.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(gap, 0, gap, 0)
            })
        }
        bar.addView(next)
        describeAsTabs(bar)
        return bar
    }

    private fun naturalWidth(view: View): Int {
        val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(free, free)
        return view.measuredWidth
    }

    private fun needsRoom(context: Context, tabs: List<View>, fixed: Int, gap: Int): Boolean {
        val res = context.resources
        val window = (res.configuration.screenWidthDp * res.displayMetrics.density).toInt()
        return ShellPolicy.tabsNeedRoom(window, fixed, tabs.size, gap, tabs.maxOf { naturalWidth(it) })
    }

    private fun bottom(context: Context, current: Destination, onPick: (Destination) -> Unit): LinearLayout {
        val res = context.resources
        val gap = res.getDimensionPixelSize(R.dimen.eh_space_xs)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(ContextCompat.getColor(context, R.color.eh_surface))
            setPadding(gap, gap, gap, gap)
        }
        val tabs = Destination.entries.map { stackedTab(context, it, selected = it == current, onPick) }
        // Return horizontal gutters to the labels before wrapping. Preserve vertical padding and the icon pill.
        val compact = needsRoom(context, tabs, bar.paddingLeft + bar.paddingRight, gap)
        tabs.forEach { item ->
            if (compact) item.setPadding(0, gap, 0, gap)
            bar.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!compact) setMargins(gap, 0, gap, 0)
            })
        }
        describeAsTabs(bar)
        return bar
    }

    /** L1 or R1 as the hint row prints a button, pressable by touch like a hint. */
    private fun shoulder(context: Context, button: String, press: () -> Unit): View =
        TextView(context, null, 0, R.style.Widget_Enginehost_HintGlyph).apply {
            text = button
            gravity = Gravity.CENTER
            minimumHeight = resources.getDimensionPixelSize(R.dimen.eh_touch_target)
            minimumWidth = resources.getDimensionPixelSize(R.dimen.eh_touch_target)
            isClickable = true
            isFocusable = false
            contentDescription = context.getString(if (button == "L1") R.string.tab_previous else R.string.tab_next)
            setOnClickListener { press() }
        }

    /** The item every tab is: touch only, selected on the accent's container, named for a screen reader. */
    private fun baseItem(context: Context, destination: Destination, selected: Boolean, onPick: (Destination) -> Unit, showSelectedFill: Boolean = true): LinearLayout {
        val res = context.resources
        return LinearLayout(context).apply {
            gravity = Gravity.CENTER
            minimumHeight = res.getDimensionPixelSize(R.dimen.eh_touch_target)
            // Touch only: the pad changes destination with L1 and R1.
            isFocusable = false
            isClickable = true
            isSelected = selected
            contentDescription = context.getString(destination.label)
            background = if (selected && showSelectedFill) {
                GradientDrawable().apply {
                    setColor(AccentViewInflater.colour(context, R.color.eh_accent_container))
                    cornerRadius = res.getDimension(R.dimen.eh_corner_small)
                }
            } else {
                AccentViewInflater.drawable(context, R.drawable.eh_row_bg)
            }
            setOnClickListener { onPick(destination) }
            describeAsTab(this, destination.ordinal, selected)
        }
    }

    private fun icon(context: Context, destination: Destination, ink: Int): ImageView {
        return ImageView(context).apply {
            setImageResource(destination.icon)
            setColorFilter(ink)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun inkFor(context: Context, selected: Boolean): Int =
        AccentViewInflater.colour(context, if (selected) R.color.eh_on_accent_container else R.color.eh_text_secondary)

    /** The top bar's tab: icon beside label. */
    private fun tab(context: Context, destination: Destination, selected: Boolean, onPick: (Destination) -> Unit): LinearLayout {
        val res = context.resources
        val ink = inkFor(context, selected)
        val space = res.getDimensionPixelSize(R.dimen.eh_space_xs)
        val item = baseItem(context, destination, selected, onPick).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(space, 0, space, 0)
        }
        item.addView(
            icon(context, destination, ink),
            LinearLayout.LayoutParams(res.getDimensionPixelSize(R.dimen.eh_icon), res.getDimensionPixelSize(R.dimen.eh_icon)),
        )
        item.addView(
            TextView(context).apply {
                setText(destination.label)
                setTextAppearance(R.style.TextAppearance_Enginehost_Caption)
                setTextColor(ink)
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setPadding(space, 0, 0, 0)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return item
    }

    /** The bottom bar uses a selected icon pill and a label at the user's caption scale. */
    private fun stackedTab(context: Context, destination: Destination, selected: Boolean, onPick: (Destination) -> Unit): View {
        val res = context.resources
        val space = res.getDimensionPixelSize(R.dimen.eh_space_xs)
        val item = baseItem(context, destination, selected, onPick, showSelectedFill = false).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(space, space, space, space)
        }
        val plate = FrameLayout(context).apply {
            if (selected) background = GradientDrawable().apply {
                setColor(AccentViewInflater.colour(context, R.color.eh_accent_container))
                cornerRadius = res.getDimension(R.dimen.eh_corner_small)
            }
            val iconSize = res.getDimensionPixelSize(R.dimen.eh_icon)
            addView(icon(context, destination, inkFor(context, selected)), FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        }
        item.addView(plate, LinearLayout.LayoutParams(res.getDimensionPixelSize(R.dimen.eh_touch_target), res.getDimensionPixelSize(R.dimen.eh_icon) + space * 2))
        item.addView(
            TextView(context).apply {
                setText(destination.label)
                setTextAppearance(R.style.TextAppearance_Enginehost_Caption)
                setTextColor(AccentViewInflater.colour(context, if (selected) R.color.eh_accent else R.color.eh_text_secondary))
                if (selected) setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        return item
    }

    /** A screen reader reads a destination as "Library, tab, selected, 1 of 4", whichever bar it is in. */
    private fun describeAsTab(view: View, index: Int, selected: Boolean) {
        ViewCompat.setAccessibilityDelegate(
            view,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                    info.roleDescription = host.context.getString(R.string.nav_role_tab)
                    info.isSelected = selected
                    info.setCollectionItemInfo(AccessibilityNodeInfoCompat.CollectionItemInfoCompat.obtain(0, 1, index, 1, false, selected))
                }
            },
        )
    }

    private fun describeAsTabs(bar: View) {
        ViewCompat.setAccessibilityDelegate(
            bar,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.setCollectionInfo(
                        AccessibilityNodeInfoCompat.CollectionInfoCompat.obtain(
                            1, Destination.entries.size, false, AccessibilityNodeInfoCompat.CollectionInfoCompat.SELECTION_MODE_SINGLE,
                        ),
                    )
                }
            },
        )
    }

}
