package dev.enginehost

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ShellInputSourceTest {
    // --- Which input means which modality ------------------------------------------------------

    private val pad = InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_DPAD or InputDevice.SOURCE_JOYSTICK
    private val keyboard = InputDevice.SOURCE_KEYBOARD

    @Test
    fun padButtonsAreControllerInputFromAnySource() {
        for (key in listOf(
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_1, KeyEvent.KEYCODE_BUTTON_16,
        )) {
            assertEquals(InputModality.CONTROLLER, InputSource.fromKey(pad, pad, key))
            // `adb shell input gamepad` and some handhelds report the pad's buttons from a keyboard device.
            assertEquals(InputModality.CONTROLLER, InputSource.fromKey(keyboard, keyboard, key))
        }
    }

    @Test
    fun aPadsDpadIsControllerInputAndAKeyboardsArrowsAreNot() {
        assertEquals(InputModality.CONTROLLER, InputSource.fromKey(pad, pad, KeyEvent.KEYCODE_DPAD_DOWN))
        // The event says keyboard but its device is a pad, as the existing isControllerInput rule counts it.
        assertEquals(InputModality.CONTROLLER, InputSource.fromKey(keyboard, pad, KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(InputModality.KEYBOARD, InputSource.fromKey(keyboard, keyboard, KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(InputModality.KEYBOARD, InputSource.fromKey(keyboard, keyboard, KeyEvent.KEYCODE_ENTER))
        assertEquals(InputModality.KEYBOARD, InputSource.fromKey(keyboard, keyboard, KeyEvent.KEYCODE_TAB))
        assertEquals(InputModality.KEYBOARD, InputSource.fromKey(0, 0, KeyEvent.KEYCODE_A))
        // A remote's dpad-and-keyboard source is no pad either.
        assertEquals(InputModality.KEYBOARD, InputSource.fromKey(InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD, 0, KeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test
    fun theSystemsOwnKeysAreNeverEvidenceOfAnything() {
        for (key in listOf(
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH, KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_UNKNOWN,
        )) {
            assertNull("key $key", InputSource.fromKey(pad, pad, key))
            assertNull("key $key", InputSource.fromKey(keyboard, keyboard, key))
            assertNull("key $key", InputSource.fromKey(0, 0, key))
        }
    }

    @Test
    fun onlyADeliberatePadMoveIsControllerInput() {
        assertEquals(InputModality.CONTROLLER, InputSource.fromMotion(InputDevice.SOURCE_JOYSTICK, 1f))
        assertEquals(InputModality.CONTROLLER, InputSource.fromMotion(pad, InputSource.DELIBERATE_AXIS))
        // A resting stick's drift, and a hat or stick near rest, change nothing.
        assertNull(InputSource.fromMotion(InputDevice.SOURCE_JOYSTICK, 0.18f))
        assertNull(InputSource.fromMotion(InputDevice.SOURCE_JOYSTICK, 0f))
        // A mouse or touch screen is not a pad however far it moves.
        assertNull(InputSource.fromMotion(InputDevice.SOURCE_MOUSE, 1f))
        assertNull(InputSource.fromMotion(InputDevice.SOURCE_TOUCHSCREEN, 1f))
        assertEquals(InputModality.TOUCH, InputSource.fromTouch())
    }

}
