package dev.enginehost

import android.view.InputDevice
import android.view.KeyEvent

/** What an input event says about [InputModality]; null where it says nothing (the system's own keys, a resting stick). */
object InputSource {
    /** A stick or trigger moved less than this is drift, not a person using the pad. */
    const val DELIBERATE_AXIS = 0.5f

    private fun has(sources: Int, source: Int) = (sources and source) == source

    private fun isPad(sources: Int) = has(sources, InputDevice.SOURCE_GAMEPAD) || has(sources, InputDevice.SOURCE_JOYSTICK)

    /** The keys Android sends for its own navigation and volume, whatever device they come from. */
    private fun isSystemKey(keyCode: Int) = when (keyCode) {
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SLEEP, KeyEvent.KEYCODE_WAKEUP, KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST,
        KeyEvent.KEYCODE_UNKNOWN,
        -> true
        else -> false
    }

    /** The buttons only a pad has: A to Mode, and the numbered buttons beyond them. */
    private fun isPadButton(keyCode: Int) =
        keyCode in KeyEvent.KEYCODE_BUTTON_A..KeyEvent.KEYCODE_BUTTON_MODE ||
            keyCode in KeyEvent.KEYCODE_BUTTON_1..KeyEvent.KEYCODE_BUTTON_16

    /**
     * A key press. [eventSource] is the event's own source and [deviceSources] its device's, both
     * counted as [KeyEvent.isControllerInput] does, so the D-pad of a pad is controller input and
     * the arrow keys of a keyboard are not. Back, Home and volume are never evidence: a gesture
     * or a button on a pad's B all produce Back, and B has already said "controller" by itself.
     */
    fun fromKey(eventSource: Int, deviceSources: Int, keyCode: Int): InputModality? = when {
        isPadButton(keyCode) -> InputModality.CONTROLLER
        isSystemKey(keyCode) -> null
        isPad(eventSource) || isPad(deviceSources) -> InputModality.CONTROLLER
        else -> InputModality.KEYBOARD
    }

    /** A joystick or hat move: a deliberate one from a pad is controller input; touch, mouse and drift are not. */
    fun fromMotion(source: Int, strongestAxis: Float): InputModality? =
        if (isPad(source) && strongestAxis >= DELIBERATE_AXIS) InputModality.CONTROLLER else null

    /** Touching the screen, or pressing a mouse or stylus on it. */
    fun fromTouch(): InputModality = InputModality.TOUCH
}
