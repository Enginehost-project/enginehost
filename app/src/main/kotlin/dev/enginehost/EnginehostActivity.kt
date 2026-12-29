package dev.enginehost

import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.AdapterView
import android.widget.HorizontalScrollView
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * Every screen a person moves through in Enginehost, with the [HintRow]
 * docked under it: the printed buttons this screen answers to and what
 * each does here.
 *
 * Every screen names its [primaryAction], and that is where the pad
 * starts: the screen opens with it selected, the first D-pad press after
 * a touch lands on it, and A with nothing selected presses it. Without
 * that, a screen reached by touch (the window is then in touch mode, where
 * nothing is focused) ignored A entirely: the game screen's Play did not
 * answer the pad until something had been selected some other way (rig,
 * dq-coordinator-23 F12), and on Home the first press woke the update
 * notice rather than the library.
 *
 * All four face buttons are taken here rather than left to Android's
 * fallbacks. A's fallback is DPAD_CENTER, which in touch mode only leaves
 * touch mode and presses nothing; X's and Y's are DEL and SPACE, and SPACE
 * presses the focused view, so Y on a game row started the game, and X on
 * a text field deleted a character. B is left to Android, which turns it
 * into Back. A screen gives X and Y a meaning by listing them in [hints].
 * Keys reach these handlers only when no view took them, so a focused
 * view that answers a button itself still gets it first.
 *
 * The chrome follows the window it is in ([ShellPolicy]): a wide, short window (a handheld held
 * sideways) has the destination bar along the top and the hint row always shown; a tall or narrow
 * one has bottom navigation, and its hint row appears only while the controller is the last input
 * used ([ModalityTracker]) and goes again when touch returns. This class only watches input to
 * learn that: it never consumes, delays or synthesises an event, so the pad's presses and releases
 * reach the handlers below exactly as before.
 */
abstract class EnginehostActivity : AppCompatActivity() {

    private var hintRow: LinearLayout? = null

    /** Where this window puts its destinations, decided when its content is built; a size change recreates the screen. */
    private var placement = NavPlacement.TOP

    /** A finger is down: a hint strip that is about to hide or change waits, so the tap it is under still lands. */
    private var touchActive = false
    private var hintRebuildPending = false
    private var hintScroller: HorizontalScrollView? = null

    /** The view held down by the A press in progress, released and pressed on its up edge. */
    private var pressing: View? = null
    private var pressingItem: Any? = null
    private val heldButtons = mutableMapOf<Int, Int>()

    /**
     * The action this screen exists for, where the pad starts: Play on a
     * game's screen, the first game on Home. Null only while the screen
     * has nothing to act on yet (it is still loading).
     */
    protected abstract fun primaryAction(): View?

    /**
     * Which of the app's four destinations this screen is, or null for a screen opened inside
     * one. A destination screen gets the [DestinationBar] and answers L1 and R1 by moving to the
     * previous and next destination.
     */
    protected open val destination: Destination? = null

    /**
     * This screen's buttons, A first. A screen with a button of its own adds it. L1 and R1 are
     * printed at the two ends of the top bar ([DestinationBar]), so the row never names them; the
     * bottom navigation of a tall window prints no glyphs, and L1 and R1 work there all the same.
     * A button whose action the screen has no other touch control for is marked
     * [Hint.touchRoute], so a touch-first window that hides the row still shows it.
     */
    protected open fun hints(): List<Hint> = listOf(
        Hint("A", R.string.hint_select) {
            selection()?.let { target -> press(target, (target as? AdapterView<*>)?.let(::selectedItemKey)) }
        },
        Hint("B", R.string.back) { onBackPressedDispatcher.onBackPressed() },
    )

    /** Moves [steps] destinations along from this one (L1 is -1, R1 is +1). */
    private fun step(steps: Int) {
        val here = destination ?: return
        Destinations.open(this, here, Destinations.neighbour(here, steps))
    }

    /**
     * Redraws the row, for a screen whose buttons depend on what is focused. While a finger is
     * down on a bottom-navigation window the redraw waits for it to lift ([endTouch]): the row may
     * be about to appear or vanish, and doing that under the finger loses the tap or lands it on
     * whatever moved into its place.
     */
    protected fun refreshHints() {
        if (touchActive && placement == NavPlacement.BOTTOM) {
            hintRebuildPending = true
            return
        }
        hintRow?.let(::fill)
    }

    private fun endTouch() {
        touchActive = false
        if (hintRebuildPending) {
            hintRebuildPending = false
            hintRow?.let(::fill)
        }
    }

    /** Learns what the person is using from an event on its way to the views, and passes nothing on or back. */
    private fun noteInput(next: InputModality?) {
        if (ModalityTracker.shared.observe(next)) refreshHints()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            noteInput(InputSource.fromKey(event.source, InputDevice.getDevice(event.deviceId)?.sources ?: 0, event.keyCode))
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_MOVE && ev.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
            noteInput(InputSource.fromMotion(ev.source, PAD_AXES.maxOf { abs(ev.getAxisValue(it)) }))
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touchActive = true
            // The modality changes now; the row follows when the finger lifts.
            noteInput(InputSource.fromTouch())
        }
        val handled = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) endTouch()
        return handled
    }

    /**
     * Selects [primaryAction] when nothing is selected. A screen whose
     * primary action appears later (a list filled off the main thread)
     * calls this once it is there.
     */
    protected fun selectPrimaryAction() {
        if (currentFocus?.isShown != true) primaryAction()?.requestFocus()
    }

    /** The first view the pad can select inside [group], for a screen whose primary action is a list's first row. */
    protected fun firstSelectable(group: ViewGroup?): View? {
        group ?: return null
        val views = ArrayList<View>()
        group.addFocusables(views, View.FOCUS_DOWN, View.FOCUSABLES_ALL)
        return views.firstOrNull { it.isShown }
    }

    /** Set once the screen has first been shown, when its selection is the primary action whatever Android chose. */
    private var opened = false

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        window.decorView.viewTreeObserver.addOnTouchModeChangeListener(touchModeListener)
    }

    override fun onDestroy() {
        window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnTouchModeChangeListener(touchModeListener)
        super.onDestroy()
    }

    /** The view currently marked as the window's default focus. */
    private var defaultFocus: View? = null

    /**
     * Leaving touch mode is announced before Android picks the view to
     * focus, so the primary action is made the window's default focus here
     * and Android's own choice lands on it. Focusing it directly instead
     * (as this did first) left Android nothing to choose, so it did not
     * consume the D-pad press that left touch mode, and that press then
     * moved on from the primary action: the ring landed on the SECOND item
     * of Home, Settings and Controller, and on Test in Game setup (rig,
     * dq-ehfix-01).
     */
    private val touchModeListener = ViewTreeObserver.OnTouchModeChangeListener { inTouchMode ->
        if (inTouchMode || currentFocus?.isShown == true) return@OnTouchModeChangeListener
        val primary = primaryAction() ?: return@OnTouchModeChangeListener
        if (defaultFocus !== primary) {
            defaultFocus?.isFocusedByDefault = false
            primary.isFocusedByDefault = true
            defaultFocus = primary
        }
    }

    /**
     * Whether this screen tells the person about a game that crashed while it
     * was away. The launch screen normally does that itself, but Android
     * finishes the launch screen too when the game crashes before it draws
     * (it finishes every not-yet-stopped activity under a crashed one), and
     * the person then lands here with nothing said (rig, dq-ehfix-02).
     */
    protected open val reportsRuntimeCrashes = true

    /** The accent this screen was drawn in ([Accent.generation]); a change since redraws it. */
    private var accentGeneration = Accent.generation

    override fun onResume() {
        super.onResume()
        if (accentGeneration != Accent.generation) {
            accentGeneration = Accent.generation
            recreate()
            return
        }
        // Enginehost's own crash is unconditional -- it does not belong to
        // any one screen the way a game's runtime crash belongs to whatever
        // screen was watching it launch -- so it is not gated on
        // reportsRuntimeCrashes, and checked before that early return.
        HostCrashWatch.consume(this)?.let { crash ->
            Sheet(this)
                .title(getString(R.string.host_stopped_title))
                .message(getString(R.string.launch_crashed, crash.reason))
                .choice(R.string.action_report) {
                    startActivity(ProblemReportActivity.intent(this, gameFolder = null, crashReason = crash.reason, crashTrace = crash.trace))
                }
                .show()
        }
        if (!reportsRuntimeCrashes) return
        val crash = CrashWatch.consume(this) ?: return
        Sheet(this)
            .title(getString(R.string.game_stopped_title, crash.gameFolder.name))
            .message(CrashWatch.sentence(this, crash))
            .choice(R.string.action_report) {
                startActivity(ProblemReportActivity.intent(this, crash.gameFolder, crash.reason, crash.trace))
            }
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            heldButtons.clear()
            clearControllerPress()
            endTouch()
            return
        }
        refreshHints()
        if (opened) {
            selectPrimaryAction()
        } else {
            // Android's own first choice is simply the first focusable view
            // (a back arrow, a notice), so the screen's is put in its place.
            opened = true
            primaryAction()?.requestFocus()
        }
    }

    override fun setContentView(layoutResID: Int) {
        setContentView(layoutInflater.inflate(layoutResID, FrameLayout(this), false))
    }

    override fun setContentView(view: View) {
        super.setContentView(withHintRow(view))
    }

    override fun setContentView(view: View, params: ViewGroup.LayoutParams) {
        view.layoutParams = params
        super.setContentView(withHintRow(view))
    }

    private fun owns(keyCode: Int): Boolean =
        keyCode in OWNED_BUTTONS || (destination != null && keyCode in SECTION_BUTTONS) ||
            (keyCode == KeyEvent.KEYCODE_BUTTON_START && hints().any { it.button == START }) ||
            (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT && hints().any { it.button == SELECT })

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!owns(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) heldButtons[keyCode] = event.deviceId
        if (keyCode == KeyEvent.KEYCODE_BUTTON_A && event.repeatCount == 0) {
            clearControllerPress()
            pressing = selection()?.also { it.isPressed = true }
            pressingItem = (pressing as? AdapterView<*>)?.let { target ->
                if (!target.isFocused) target.requestFocusFromTouch()
                selectedItemKey(target)
            }
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val startedHere = heldButtons[keyCode] == event.deviceId
        if (!startedHere) {
            return if (owns(keyCode)) true else super.onKeyUp(keyCode, event)
        }
        heldButtons.remove(keyCode)
        if (keyCode in SECTION_BUTTONS) {
            if (!event.isCanceled) step(if (keyCode == KeyEvent.KEYCODE_BUTTON_R1) 1 else -1)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_A) {
            val target = pressing
            val item = pressingItem
            clearControllerPress()
            if (target != null && !event.isCanceled) press(target, item)
            return true
        }
        val button = when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_X -> "X"
            KeyEvent.KEYCODE_BUTTON_START -> START
            KeyEvent.KEYCODE_BUTTON_SELECT -> SELECT
            else -> "Y"
        }
        if (!event.isCanceled) hints().firstOrNull { it.button == button }?.press?.invoke()
        return true
    }

    private fun clearControllerPress() {
        pressing?.isPressed = false
        pressing = null
        pressingItem = null
    }

    /**
     * What A acts on: the focused view once the pad is in use, and the
     * primary action while the screen is still being touched (the focus a
     * touch leaves behind, such as a text field Android focused on its
     * own, is not a selection the person made).
     */
    private fun selection(): View? {
        val focused = currentFocus?.takeIf { it.isShown }
        return if (window.decorView.isInTouchMode) primaryAction() ?: focused else focused ?: primaryAction()
    }

    private fun selectedItemKey(target: AdapterView<*>): Any? =
        target.selectedItem?.let { item -> if (item is GameRow) item.path else item }

    /**
     * Shows [target] as the selection (leaving touch mode) and presses it.
     * A focused list or grid holds focus itself and selects a row inside, so
     * A presses that row: performClick on the list did nothing, and A on the
     * library grid opened no game (review, 2026-10-16).
     */
    private fun press(target: View, item: Any?) {
        if (!target.isShown || !target.isEnabled) return
        if (!target.isFocused) target.requestFocusFromTouch()
        if (target is AdapterView<*>) {
            val position = target.selectedItemPosition
            if (position != AdapterView.INVALID_POSITION && item != null && item == selectedItemKey(target)) {
                target.performItemClick(target.selectedView, position, target.getItemIdAtPosition(position))
            }
            return
        }
        target.performClick()
    }

    private fun withHintRow(content: View): View {
        val background = ContextCompat.getColor(this, R.color.eh_background)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(background)
        }
        // The window's own size decides where a destination screen's bar goes: along the top with the
        // content under it, or along the bottom under the hint row. Either way the system bars keep
        // their own room, which the window already leaves outside this column.
        val size = resources.configuration
        placement = ShellPolicy.navPlacement(size.screenWidthDp, size.screenHeightDp)
        val bar = destination?.let { here ->
            DestinationBar.create(this, here, placement) { to -> Destinations.open(this, here, to) }
        }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        if (bar != null && placement == NavPlacement.TOP) {
            column.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap))
        }
        column.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val row = HintRow.create(this)
        val scroller = HorizontalScrollView(this).apply {
            isFillViewport = true
            isFocusable = false
            isHorizontalScrollBarEnabled = false
            addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, wrap))
        }
        hintScroller = scroller
        column.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap))
        if (bar != null && placement == NavPlacement.BOTTOM) {
            column.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wrap))
        }
        hintRow = row
        fill(row)
        return column
    }

    /** Draws the hints this window shows now: all of them, or on a touch-first window only the ones touch has no other route to. */
    private fun fill(row: LinearLayout) {
        val shown = ShellPolicy.visibleHints(placement, ModalityTracker.shared.current, hints()) { it.touchRoute }
        HintRow.fill(row, shown, placement == NavPlacement.TOP || ModalityTracker.shared.current == InputModality.CONTROLLER)
        hintScroller?.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
    }

    protected companion object {
        /** A screen's one way to add something (Home's Add games), on the hint row and on Start. */
        const val START = "Start"
        const val SELECT = "Select"

        val OWNED_BUTTONS = setOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y)

        /** Taken only by a destination screen, where they move between destinations. */
        val SECTION_BUTTONS = setOf(KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1)

        /** The axes a pad's sticks, hat and triggers report on, read to tell a deliberate move from drift. */
        private val PAD_AXES = intArrayOf(
            MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER,
        )
    }
}
