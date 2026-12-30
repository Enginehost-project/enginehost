package dev.enginehost

import android.content.Context
import android.graphics.Typeface
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.appcompat.widget.SwitchCompat

/**
 * Both presentations move the original Settings views into one category host.
 * The same detail rows, IDs, action listeners and preference stores are used
 * regardless of width. Only navigation and visibility belong to this host.
 */
internal class SettingsSectionHost(
    private val context: Context,
    private val scroll: ScrollView,
    initial: String?,
    initiallyDetail: Boolean,
    privacyAvailable: Boolean,
) {
    private data class Section(
        val id: String,
        val title: Int,
        val description: Int,
        val buttonId: Int,
        val members: List<Int>,
    )

    private val sections = listOf(
        Section("storage", R.string.save_location, R.string.settings_category_saves_detail, R.id.settingsCategoryStorage, listOf(R.id.settingsStorageHeading, R.id.settingsStorageCard)),
        Section("updates", R.string.updates_section, R.string.settings_category_updates_detail, R.id.settingsCategoryUpdates, listOf(R.id.settingsUpdatesHeading, R.id.settingsUpdatesCard)),
        Section("appearance", R.string.appearance_section, R.string.settings_category_appearance_detail, R.id.settingsCategoryAppearance, listOf(R.id.settingsAppearanceHeading, R.id.settingsAppearanceCard)),
        Section("launch", R.string.launch_access_section, R.string.settings_category_launch_detail, R.id.settingsCategoryLaunch, listOf(R.id.settingsLaunchAccessHeading, R.id.settingsLaunchAccessCard)),
        Section("text", R.string.text_services_section, R.string.settings_category_reading_detail, R.id.settingsCategoryText, listOf(R.id.settingsTextServicesHeading, R.id.settingsTextServicesCard)),
        Section("privacy", R.string.privacy_section, R.string.settings_category_privacy_detail, R.id.settingsCategoryPrivacy, listOf(R.id.privacySection)),
        Section("about", R.string.settings_about, R.string.settings_category_about_detail, R.id.settingsCategoryAbout, listOf(R.id.settingsAboutHeading, R.id.settingsAboutCard)),
    )
    private val navigation = SettingsNavigation(
        SizeClass.settingsCategories(context.resources.configuration.screenWidthDp),
        initial, initiallyDetail, privacyAvailable,
    )
    val selected get() = navigation.selected
    val detailOpen get() = navigation.detailOpen
    val activeGroup: ViewGroup? get() = if (navigation.detailVisible) groups[selected] else null
    val activeCategory: View? get() = if (navigation.categoriesVisible) buttons[selected] else null
    private val groups = linkedMapOf<String, LinearLayout>()
    private val buttons = linkedMapOf<String, Button>()
    private val dividers = linkedMapOf<String, View>()
    private val navScroll = ScrollView(context).apply { isFillViewport = true }
    private val detailHeader: View
    private val railDivider = View(context).apply {
        setBackgroundColor(AccentViewInflater.colour(context, R.color.eh_outline))
    }
    val root = object : LinearLayout(context) {
        private val consumedRailKeys = mutableMapOf<Pair<Int, Int>, Long>()
        private val rtl get() = layoutDirection == View.LAYOUT_DIRECTION_RTL

        /** A deliberate DPAD press toward the detail pane from a focused rail
         * category opens that category; its whole key sequence is consumed. */
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val key = event.keyCode
            val identity = event.deviceId to key
            val consumedDown = consumedRailKeys[identity]
            if (consumedDown == event.downTime) {
                if (event.action == KeyEvent.ACTION_UP) {
                    consumedRailKeys.remove(identity)
                    return true
                }
                if (event.action == KeyEvent.ACTION_DOWN) return true
            } else if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                consumedRailKeys.remove(identity)
            }
            val toDetail = if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
            if (navigation.wide && key == toDetail && event.action == KeyEvent.ACTION_DOWN &&
                event.repeatCount == 0 && event.hasNoModifiers() && enterFocusedCategory()) {
                consumedRailKeys[identity] = event.downTime
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        override fun focusSearch(focused: View?, direction: Int): View? {
            if (navigation.wide && focused != null) {
                val toDetail = if (rtl) View.FOCUS_LEFT else View.FOCUS_RIGHT
                val toRail = if (rtl) View.FOCUS_RIGHT else View.FOCUS_LEFT
                if (direction == toRail && belongsTo(focused, activeGroup)) return activeCategory
                if (direction == toDetail && buttons.values.any { it === focused }) {
                    // A focus query cannot choose a category. Do not return a
                    // detail from the stale selection when another rail row has focus.
                    return if (focused === buttons[selected]) firstDetail() ?: focused else focused
                }
            }
            return super.focusSearch(focused, direction)
        }
    }.apply {
        orientation = if (navigation.wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        setBaselineAligned(false)
    }

    init {
        val content = scroll.findViewById<LinearLayout>(R.id.settingsContents)
        detailHeader = content.findViewById<View>(R.id.settingsHeader)
        // In portrait this is the one "Back to Settings" action. In wide
        // mode Settings is a top-level destination; no redundant arrow.
        (detailHeader as ViewGroup).getChildAt(1).let { (it as TextView).setTextAppearance(R.style.TextAppearance_Enginehost_Body) }
        detailHeader.findViewById<View>(R.id.backButton).setOnClickListener { back() }

        val nav = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dim(R.dimen.eh_screen_padding_h)
            setPadding(padding, dim(R.dimen.eh_screen_padding_v), padding, dim(R.dimen.eh_screen_padding_v))
            if (navigation.wide) setBackgroundColor(AccentViewInflater.colour(context, R.color.eh_surface))
        }
        nav.addView(TextView(context).apply {
            setText(R.string.settings_title)
            applySettingsTitle()
            ViewCompat.setAccessibilityHeading(this, true)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dim(R.dimen.eh_settings_category_heading_gap) })
        val categoryList = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (!navigation.wide) {
                background = AccentViewInflater.drawable(context, R.drawable.eh_card_bg)
                val padding = dim(R.dimen.eh_space_xs)
                setPadding(padding, padding, padding, padding)
            }
        }
        nav.addView(categoryList, LinearLayout.LayoutParams(-1, -2))
        navScroll.addView(nav)
        for (section in sections) {
            val group = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            for (id in section.members) {
                val member = content.findViewById<View>(id)
                content.removeView(member)
                group.addView(member)
                if (id == R.id.settingsUpdatesCard || id == R.id.settingsTextServicesCard) {
                    (member as LinearLayout).apply {
                        dividerDrawable = GradientDrawable().apply {
                            setColor(AccentViewInflater.colour(context, R.color.eh_outline))
                            setSize(1, 1)
                        }
                        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
                        dividerPadding = dim(R.dimen.eh_space_s)
                    }
                }
                applyDetailFocus(member)
                if (id == section.members.first()) {
                    val heading = if (member is TextView) member else (member as ViewGroup).getChildAt(0) as TextView
                    heading.applySettingsTitle()
                    heading.setAllCaps(false)
                    ViewCompat.setAccessibilityHeading(heading, true)
                    (heading.layoutParams as? ViewGroup.MarginLayoutParams)?.apply {
                        topMargin = 0
                        marginStart = 0
                    }
                }
            }
            content.addView(group, LinearLayout.LayoutParams(-1, -2))
            groups[section.id] = group
            if (!navigation.wide && section != sections.first()) {
                dividers[section.id] = divider().also { categoryList.addView(it, LinearLayout.LayoutParams(-1, 1).apply {
                    marginStart = dim(R.dimen.eh_space_s)
                    marginEnd = dim(R.dimen.eh_space_s)
                }) }
            }
            val button = Button(context, null, 0, R.style.Widget_Enginehost_Button_Tonal).apply {
                id = section.buttonId
                setAllCaps(false)
                minHeight = dim(R.dimen.eh_touch_target)
                minimumHeight = minHeight
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextAppearance(R.style.TextAppearance_Enginehost_Body)
                setPadding(dim(R.dimen.eh_space_m), dim(R.dimen.eh_row_padding_v), dim(R.dimen.eh_space_s), dim(R.dimen.eh_row_padding_v))
                if (!navigation.wide) {
                    compoundDrawablePadding = dim(R.dimen.eh_space_s)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron, 0)
                    compoundDrawableTintList = android.content.res.ColorStateList.valueOf(AccentViewInflater.colour(context, R.color.eh_text_secondary))
                }
                setOnClickListener { if (navigation.select(section.id)) showSelected() }
            }
            categoryList.addView(button, LinearLayout.LayoutParams(-1, -2).apply {
                if (navigation.wide) topMargin = dim(R.dimen.eh_settings_category_gap)
            })
            buttons[section.id] = button
        }
        if (navigation.wide) {
            val widthDp = SizeClass.settingsRailWidthDp(context.resources.configuration.screenWidthDp)
            root.addView(navScroll, LinearLayout.LayoutParams((widthDp * context.resources.displayMetrics.density).toInt(), -1))
            root.addView(railDivider, LinearLayout.LayoutParams(1, -1))
            root.addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
        } else {
            root.addView(navScroll, LinearLayout.LayoutParams(-1, 0, 1f))
            root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        render()
    }

    /** Keep existing action/pressed semantics, but use the Settings detail
     * focus outline rather than the selected rail's leading marker. */
    fun applyDetailFocus(view: View) {
        if (view.isFocusable && view.isClickable && (view !is Button || view is SwitchCompat)) {
            val padding = intArrayOf(view.paddingStart, view.paddingTop, view.paddingEnd, view.paddingBottom)
            fun shape(color: Int, focused: Boolean = false) = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dim(R.dimen.eh_corner_small).toFloat()
                if (focused) setStroke(dim(R.dimen.eh_focus_stroke), AccentViewInflater.colour(context, R.color.eh_focus_ring))
            }
            view.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), shape(AccentViewInflater.colour(context, R.color.eh_surface_variant)))
                addState(intArrayOf(android.R.attr.state_focused), shape(AccentViewInflater.colour(context, R.color.eh_focus_fill), true))
                addState(intArrayOf(), shape(Color.TRANSPARENT))
            }
            view.setPaddingRelative(padding[0], padding[1], padding[2], padding[3])
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) applyDetailFocus(view.getChildAt(i))
        }
    }

    private fun dim(id: Int) = context.resources.getDimensionPixelSize(id)
    private fun divider() = View(context).apply {
        setBackgroundColor(AccentViewInflater.colour(context, R.color.eh_outline))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun belongsTo(view: View, group: ViewGroup?): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === group) return true
            current = current.parent as? View
        }
        return false
    }

    private fun firstDetail(): View? {
        val candidates = ArrayList<View>()
        activeGroup?.addFocusables(candidates, View.FOCUS_FORWARD, View.FOCUSABLES_ALL)
        return candidates.firstOrNull { it.isShown && it.isEnabled }
    }

    /** The one path for showing the selected category: render it, reset the
     * detail scroll and, for controllers, focus that category's own first detail. */
    private fun showSelected() {
        render()
        scroll.scrollTo(0, 0)
        if (!root.isInTouchMode) firstDetail()?.requestFocus()
    }

    private fun enterFocusedCategory(): Boolean {
        val focused = root.findFocus()?.takeIf { it.isShown && it.isEnabled }
        val id = buttons.entries.firstOrNull { it.value === focused }?.key
        if (!navigation.enterFocused(id)) return false
        showSelected()
        return true
    }

    private fun TextView.applySettingsTitle() {
        setTextAppearance(R.style.TextAppearance_Enginehost_ScreenTitle)
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.eh_settings_title_text))
    }

    private fun render() {
        navScroll.visibility = if (navigation.categoriesVisible) View.VISIBLE else View.GONE
        scroll.visibility = if (navigation.detailVisible) View.VISIBLE else View.GONE
        detailHeader.visibility = if (!navigation.wide && navigation.detailVisible) View.VISIBLE else View.GONE
        for (section in sections) {
            val id = section.id
            val available = id in navigation.available
            groups[id]?.visibility = if (available && id == selected) View.VISIBLE else View.GONE
            dividers[id]?.visibility = if (available) View.VISIBLE else View.GONE
            val button = buttons.getValue(id)
            button.visibility = if (available) View.VISIBLE else View.GONE
            button.isSelected = id == selected
            val railSelected = navigation.wide && button.isSelected
            button.background = AccentViewInflater.drawable(context, if (railSelected) R.drawable.eh_btn_tonal_bg else R.drawable.eh_row_bg)
            button.setPadding(dim(R.dimen.eh_space_m), dim(R.dimen.eh_row_padding_v), dim(R.dimen.eh_space_s), dim(R.dimen.eh_row_padding_v))
            if (navigation.wide) {
                button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (railSelected) R.drawable.ic_chevron else 0, 0)
                button.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(AccentViewInflater.colour(context, R.color.eh_on_accent_container))
            }
            button.setTextColor(AccentViewInflater.colour(context, if (railSelected) R.color.eh_on_accent_container else R.color.eh_text_primary))
            button.typeface = Typeface.create("sans-serif", if (railSelected || !navigation.wide) Typeface.BOLD else Typeface.NORMAL)
            button.text = if (navigation.wide) context.getText(section.title) else {
                val title = context.getText(section.title)
                val description = context.getText(section.description)
                SpannableString("$title\n$description").apply {
                    val start = title.length + 1
                    setSpan(RelativeSizeSpan(0.82f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(AccentViewInflater.colour(context, R.color.eh_text_secondary)), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(android.text.style.StyleSpan(Typeface.NORMAL), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
    }

    fun back(): Boolean {
        if (!navigation.back()) return false
        render()
        if (!root.isInTouchMode) activeCategory?.requestFocus()
        return true
    }

    fun setPrivacyAvailable(available: Boolean) {
        val before = selected
        navigation.setPrivacyAvailable(available)
        render()
        if (before != selected && !root.isInTouchMode) (activeCategory ?: firstDetail())?.requestFocus()
    }
}
