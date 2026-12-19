package app.rive

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import androidx.annotation.RequiresApi

/**
 * Locks the mouse for a state machine that asks for it, through Android pointer capture, and gives
 * it back as soon as the ask ends, the platform takes it, or the host lets go.
 *
 * @param capture Asks Android for the pointer capture, or gives it back. False when it can't
 *    ask, as Android would then never answer.
 * @param answer Tells the state machine whether its ask holds.
 * @param move Moves the locked pointer by a distance in surface pixels.
 * @param press Presses or lifts the locked pointer.
 */
internal class RivePointerLock(
    private val capture: (Boolean) -> Boolean,
    private val answer: (locked: Boolean) -> Unit,
    private val move: (pointerID: Int, x: Float, y: Float) -> Unit,
    private val press: (pointerID: Int, down: Boolean) -> Unit,
) {
    /** The pointer of the last mouse press, the only kind Android can capture. */
    var mousePointer: Int? = null

    /** Whether that mouse still holds a button. */
    var mouseDown = false

    private var asked: Int? = null
    private var held = false
    private var buttonDown = false

    /** The pointer whose capture is asked for or held. */
    val pointer: Int?
        get() = asked

    /** Follows the pointer the state machine wants locked, or null once it wants none. */
    fun wanted(pointerID: Int?) {
        when (pointerID) {
            asked -> return

            null -> end()

            mousePointer -> {
                asked = pointerID
                if (!capture(true)) refuse()
            }

            // A finger has no cursor to lock.
            else -> answer(false)
        }
    }

    /** Hears from Android that the window gained or lost the capture. */
    fun captureChanged(hasCapture: Boolean) {
        if (asked == null) return
        if (hasCapture) {
            held = true
            buttonDown = mouseDown
            answer(true)
        } else if (held || !capture(true)) {
            // A loss before the grant is an earlier capture ending, which made the window drop
            // this ask unsent, so it is asked again.
            refuse()
        }
    }

    /** Feeds one captured event, whose samples each carry a distance of their own. */
    @RequiresApi(Build.VERSION_CODES.O)
    fun captured(event: MotionEvent) {
        var x = event.x
        var y = event.y
        for (sample in 0 until event.historySize) {
            x += event.getHistoricalX(sample)
            y += event.getHistoricalY(sample)
        }
        captured(
            relative = event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE),
            x = x,
            y = y,
            buttonDown = event.buttonState != 0,
        )
    }

    /**
     * Feeds what one captured event says. Only a mouse reports how far it went, so anything else
     * ends the lock rather than leave a cursor nobody can steer.
     */
    fun captured(relative: Boolean, x: Float, y: Float, buttonDown: Boolean) {
        val pointerID = asked?.takeIf { held } ?: return
        if (!relative) {
            release()
            return
        }
        if (x != 0f || y != 0f) {
            move(pointerID, x, y)
        }
        if (buttonDown != this.buttonDown) {
            this.buttonDown = buttonDown
            press(pointerID, buttonDown)
        }
    }

    /** Lets go from the host's side: paused, torn down, or Escape. */
    fun release() {
        if (asked != null) refuse()
    }

    /** Turns down the state machine's ask, taken up or not. */
    fun refuse() {
        if (asked != null) end()
        answer(false)
    }

    private fun end() {
        asked = null
        held = false
        capture(false)
    }
}
