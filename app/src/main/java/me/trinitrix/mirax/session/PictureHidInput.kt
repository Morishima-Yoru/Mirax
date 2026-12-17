package me.trinitrix.mirax.session

import android.view.KeyEvent
import me.trinitrix.mirax.wfd.UibcMouseInput

/** Translate Android physical key positions to USB HID keyboard usages. */
internal fun pictureKeyboardUsage(keyCode: Int): Int? = when (keyCode) {
    in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x04 + keyCode - KeyEvent.KEYCODE_A
    in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> 0x1E + keyCode - KeyEvent.KEYCODE_1
    KeyEvent.KEYCODE_0 -> 0x27
    KeyEvent.KEYCODE_ENTER -> 0x28
    KeyEvent.KEYCODE_ESCAPE -> 0x29
    KeyEvent.KEYCODE_DEL -> 0x2A
    KeyEvent.KEYCODE_TAB -> 0x2B
    KeyEvent.KEYCODE_SPACE -> 0x2C
    KeyEvent.KEYCODE_MINUS -> 0x2D
    KeyEvent.KEYCODE_EQUALS -> 0x2E
    KeyEvent.KEYCODE_LEFT_BRACKET -> 0x2F
    KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x30
    KeyEvent.KEYCODE_BACKSLASH -> 0x31
    KeyEvent.KEYCODE_SEMICOLON -> 0x33
    KeyEvent.KEYCODE_APOSTROPHE -> 0x34
    KeyEvent.KEYCODE_GRAVE -> 0x35
    KeyEvent.KEYCODE_COMMA -> 0x36
    KeyEvent.KEYCODE_PERIOD -> 0x37
    KeyEvent.KEYCODE_SLASH -> 0x38
    KeyEvent.KEYCODE_CAPS_LOCK -> 0x39
    KeyEvent.KEYCODE_FORWARD_DEL -> 0x4C
    KeyEvent.KEYCODE_DPAD_RIGHT -> 0x4F
    KeyEvent.KEYCODE_DPAD_LEFT -> 0x50
    KeyEvent.KEYCODE_DPAD_DOWN -> 0x51
    KeyEvent.KEYCODE_DPAD_UP -> 0x52
    KeyEvent.KEYCODE_CTRL_LEFT -> 0xE0
    KeyEvent.KEYCODE_SHIFT_LEFT -> 0xE1
    KeyEvent.KEYCODE_ALT_LEFT -> 0xE2
    KeyEvent.KEYCODE_META_LEFT -> 0xE3
    KeyEvent.KEYCODE_CTRL_RIGHT -> 0xE4
    KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xE5
    KeyEvent.KEYCODE_ALT_RIGHT -> 0xE6
    KeyEvent.KEYCODE_META_RIGHT -> 0xE7
    else -> null
}

/** Relative mouse state; only presses begun on the picture own held buttons. */
internal class PictureMouseState {
    private var position: Pair<Float, Float>? = null
    private var buttons = 0
    private var wheelRemainder = 0f
    private var panRemainder = 0f

    /** @return relative motion, held buttons and whole scroll steps for one sample. */
    fun sample(x: Float, y: Float, held: Int, pressed: Int, wheel: Float, pan: Float): UibcMouseInput {
        val previous = position
        position = x to y
        buttons = (buttons or pressed) and held
        wheelRemainder += wheel
        panRemainder += pan
        val wheelSteps = wheelRemainder.toInt()
        val panSteps = panRemainder.toInt()
        wheelRemainder -= wheelSteps
        panRemainder -= panSteps
        return UibcMouseInput(
            buttons = buttons,
            dx = previous?.let { x.toInt() - it.first.toInt() } ?: 0,
            dy = previous?.let { y.toInt() - it.second.toInt() } ?: 0,
            wheel = wheelSteps,
            pan = panSteps,
        )
    }

    /** @return whether the last sample lies under a local control. */
    fun isCovered(contains: (Float, Float) -> Boolean): Boolean = position?.let { contains(it.first, it.second) } == true

    /** Drop held state and relative reference after focus loss or endpoint replacement. */
    fun reset() {
        position = null
        buttons = 0
        wheelRemainder = 0f
        panRemainder = 0f
    }
}
