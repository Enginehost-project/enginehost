package dev.enginehost

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.annotation.StringRes

/**
 * On a wide window, move the real settings groups into a category browser.
 * No second layout, settings state or action handlers. The two scroll areas
 * are siblings; the detail list never sits behind the destination bar.
 * Narrow windows keep the original normal settings list.
 */
internal class SettingsSectionHost private constructor(
    context: Context,
    scroll: ScrollView,
    initial: String,
) {
    private data class Section(
        val id: String,
        @StringRes val title: Int,
        val members: List<Int>,
    )

    private val sections = listOf(
        Section("storage", R.string.save_location, listOf(R.id.settingsStorageHeading, R.id.settingsStorageCard)),
        Section("updates", R.string.updates_section, listOf(R.id.settingsUpdatesHeading, R.id.settingsUpdatesCard)),
        Section("appearance", R.string.appearance_section, listOf(R.id.settingsAppearanceHeading, R.id.settingsAppearanceCard)),
        Section("launch", R.string.launch_access_section, listOf(R.id.settingsLaunchAccessHeading, R.id.settingsLaunchAccessCard)),
        Section("text", R.string.text_services_section, listOf(R.id.settingsTextServicesHeading, R.id.settingsTextServicesCard)),
        Section("privacy", R.string.privacy_section, listOf(R.id.privacySection)),
        Section("about", R.string.settings_about, listOf(R.id.settingsAboutHeading, R.id.settingsAboutCard)),
    )
    private val groups = linkedMapOf<String, LinearLayout>()
    private val buttons = linkedMapOf<String, Button>()
    var selected: String = initial
        private set

    val activeGroup: ViewGroup? get() = groups[selected]
    val root = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setBaselineAligned(false)
    }

    init {
        val content = scroll.findViewById<LinearLayout>(R.id.settingsContents)
        val header = content.findViewById<View>(R.id.settingsHeader)
        content.removeView(header)
        val nav = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = resources.getDimensionPixelSize(R.dimen.eh_screen_padding_h)
            setPadding(padding, resources.getDimensionPixelSize(R.dimen.eh_screen_padding_v), padding, 0)
            addView(header)
        }
        val navScroll = ScrollView(context).apply {
            isFillViewport = true
            addView(nav)
        }
        val widthDp = SizeClass.settingsRailWidthDp(context.resources.configuration.screenWidthDp)
        val widthPx = (widthDp * context.resources.displayMetrics.density).toInt()
        root.addView(navScroll, LinearLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.MATCH_PARENT))
        for (section in sections) {
            val group = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            for (id in section.members) {
                val member = content.findViewById<View>(id)
                content.removeView(member)
                group.addView(member)
                if (id == section.members.first()) {
                    (member.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = 0
                }
            }
            content.addView(group, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            groups[section.id] = group
            val button = Button(context, null, 0, R.style.Widget_Enginehost_Button_Tonal).apply {
                id = View.generateViewId()
                setText(section.title)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            nav.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.resources.getDimensionPixelSize(R.dimen.eh_space_xs)
            })
            buttons[section.id] = button
        }
        root.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        select(initial)
        // When a new category is selected, the detail page begins at its top.
        for ((id, button) in buttons) button.setOnClickListener {
            select(id)
            scroll.scrollTo(0, 0)
            if (!button.isInTouchMode) {
                val views = ArrayList<View>()
                groups[id]?.addFocusables(views, View.FOCUS_FORWARD, View.FOCUSABLES_ALL)
                views.firstOrNull { it.isShown }?.requestFocus()
            }
        }
    }

    private fun select(id: String) {
        selected = id.takeIf { buttons[it]?.visibility == View.VISIBLE } ?: sections.first().id
        for ((key, group) in groups) group.visibility = if (key == selected) View.VISIBLE else View.GONE
        for ((key, button) in buttons) {
            button.isSelected = key == selected
            val context = button.context
            button.background = AccentViewInflater.drawable(
                context,
                if (button.isSelected) R.drawable.eh_btn_tonal_bg else R.drawable.eh_btn_secondary_bg,
            )
            button.setTextColor(AccentViewInflater.colour(
                context,
                if (button.isSelected) R.color.eh_on_accent_container else R.color.eh_text_primary,
            ))
            button.typeface = Typeface.create("sans-serif-medium", if (button.isSelected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    /** This existing section is available only when SharedStats is enabled.
     * Do not create a redundant empty category or override its real visibility. */
    fun setPrivacyAvailable(available: Boolean) {
        buttons["privacy"]?.visibility = if (available) View.VISIBLE else View.GONE
        if (!available && selected == "privacy") select("storage")
    }

    companion object {
        fun create(context: Context, scroll: ScrollView, initial: String): SettingsSectionHost? =
            if (SizeClass.settingsCategories(context.resources.configuration.screenWidthDp)) SettingsSectionHost(context, scroll, initial) else null
    }
}
