package app.rive

import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private val NO_BUTTONS = PointerButtons(0)
private val PRIMARY_BUTTON = PointerButtons(MotionEvent.BUTTON_PRIMARY)
private val SECONDARY_BUTTON = PointerButtons(MotionEvent.BUTTON_SECONDARY)
private val PRIMARY_AND_SECONDARY_BUTTONS =
    PointerButtons(MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY)

private fun change(
    id: Long,
    pressed: Boolean,
    previousPressed: Boolean,
    position: Offset = Offset(id.toFloat(), 20f),
    type: PointerType = PointerType.Touch,
) = PointerInputChange(
    id = PointerId(id),
    uptimeMillis = 20,
    position = position,
    pressed = pressed,
    previousUptimeMillis = 10,
    previousPosition = Offset(id.toFloat(), 10f),
    previousPressed = previousPressed,
    isInitiallyConsumed = false,
    type = type,
)

/** Returns a change of mouse pointer 1. */
private fun mouse(pressed: Boolean, previousPressed: Boolean) =
    change(1, pressed, previousPressed, type = PointerType.Mouse)

class RivePointerInputDispatcherTest : FunSpec({
    test("press and release affect only the changed pointer") {
        val events = mutableListOf<Pair<RivePointerCommand, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Press, change(1, true, false), NO_BUTTONS)
        events.clear()
        dispatcher.onChange(PointerEventType.Press, change(1, true, true), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Press, change(2, true, false), NO_BUTTONS)
        events shouldBe listOf(RivePointerCommand.Move to 1, RivePointerCommand.Press to 2)
        events.clear()
        dispatcher.onChange(PointerEventType.Release, change(1, true, true), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Release, change(2, false, true), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Move, change(1, true, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Move to 1,
            RivePointerCommand.Release to 2,
            RivePointerCommand.Exit to 2,
            RivePointerCommand.Move to 1,
        )
    }

    test("a released mouse goes on hovering") {
        val events = mutableListOf<Pair<RivePointerCommand, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), PRIMARY_BUTTON)
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        dispatcher.cancel()
        events shouldBe listOf(
            RivePointerCommand.Press to 1,
            RivePointerCommand.Release to 1,
            RivePointerCommand.Exit to 1,
        )
    }

    test("cancel ends each remaining press once at its last position") {
        val events = mutableListOf<Triple<RivePointerCommand, Int, Offset>>()
        val dispatcher =
            RivePointerInputDispatcher { type, id, p, _ -> events += Triple(type, id, p) }
        dispatcher.onChange(PointerEventType.Press, change(1, true, false), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Press, change(2, true, false), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Press, change(3, true, false), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Release, change(2, false, true), NO_BUTTONS)
        dispatcher.onChange(
            PointerEventType.Move,
            change(1, true, true, Offset(30f, 40f)),
            NO_BUTTONS,
        )
        events.clear()
        dispatcher.cancel()
        dispatcher.cancel()
        dispatcher.onChange(PointerEventType.Press, change(1, true, false), NO_BUTTONS)
        events shouldBe listOf(
            Triple(RivePointerCommand.Cancel, 1, Offset(30f, 40f)),
            Triple(RivePointerCommand.Cancel, 3, Offset(3f, 20f)),
            Triple(RivePointerCommand.Press, 1, Offset(1f, 20f)),
        )
    }

    test("cancel uses the press position after a hover becomes a press") {
        val events = mutableListOf<Pair<RivePointerCommand, Offset>>()
        val dispatcher = RivePointerInputDispatcher { type, _, p, _ -> events += type to p }
        val hover = Offset(10f, 20f)
        val press = Offset(30f, 40f)
        dispatcher.onChange(PointerEventType.Move, change(1, false, false, hover), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Press, change(1, true, false, press), NO_BUTTONS)
        dispatcher.cancel()
        events shouldBe listOf(
            RivePointerCommand.Move to hover,
            RivePointerCommand.Press to press,
            RivePointerCommand.Cancel to press,
        )
    }

    test("cancel exits a hovering pointer without cancelling a press") {
        val events = mutableListOf<RivePointerCommand>()
        val dispatcher = RivePointerInputDispatcher { type, _, _, _ -> events += type }
        dispatcher.onChange(PointerEventType.Move, change(1, false, false), NO_BUTTONS)
        dispatcher.cancel()
        events shouldBe listOf(RivePointerCommand.Move, RivePointerCommand.Exit)
    }

    test("cancel also exits a press without the primary button") {
        val events = mutableListOf<RivePointerCommand>()
        val dispatcher = RivePointerInputDispatcher { type, _, _, _ -> events += type }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), SECONDARY_BUTTON)
        events.clear()
        dispatcher.cancel()
        events shouldBe listOf(RivePointerCommand.Cancel, RivePointerCommand.Exit)
    }

    test("hover moves and exits without pressing") {
        val events = mutableListOf<Pair<RivePointerCommand, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Move, change(1, false, false), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Exit, change(1, false, false), NO_BUTTONS)
        dispatcher.cancel()
        events shouldBe listOf(RivePointerCommand.Move to 1, RivePointerCommand.Exit to 1)
    }

    test("a right click sends secondary down and up") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), SECONDARY_BUTTON)
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Secondary,
            RivePointerCommand.Release to RivePointerButton.Secondary,
        )
    }

    test("a pointer that leaves while pressed moves out and keeps its press for its release") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), SECONDARY_BUTTON)
        dispatcher.onChange(PointerEventType.Exit, mouse(true, true), SECONDARY_BUTTON)
        dispatcher.onChange(PointerEventType.Move, mouse(true, true), SECONDARY_BUTTON)
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Secondary,
            RivePointerCommand.Move to RivePointerButton.Primary,
            RivePointerCommand.Move to RivePointerButton.Primary,
            RivePointerCommand.Release to RivePointerButton.Secondary,
        )
    }

    test("a cancel ends a press that left and came back, and its release sends no up") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), SECONDARY_BUTTON)
        dispatcher.onChange(PointerEventType.Exit, mouse(true, true), SECONDARY_BUTTON)
        dispatcher.onChange(PointerEventType.Move, mouse(true, true), SECONDARY_BUTTON)
        dispatcher.cancel()
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Secondary,
            RivePointerCommand.Move to RivePointerButton.Primary,
            RivePointerCommand.Move to RivePointerButton.Primary,
            RivePointerCommand.Cancel to RivePointerButton.Primary,
            RivePointerCommand.Exit to RivePointerButton.Primary,
        )
    }

    test("a press with two buttons sends a down and an up for each, in order") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(
            PointerEventType.Press,
            mouse(true, false),
            PRIMARY_AND_SECONDARY_BUTTONS,
        )
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Primary,
            RivePointerCommand.Press to RivePointerButton.Secondary,
            RivePointerCommand.Release to RivePointerButton.Primary,
            RivePointerCommand.Release to RivePointerButton.Secondary,
        )
    }

    test("a replaced dispatcher over the same pointer state sends no second press") {
        val pointers = RivePointerInputState()
        val replaced = RivePointerInputDispatcher(pointers) { _, _, _, _ -> }
        replaced.onChange(PointerEventType.Press, mouse(true, false), SECONDARY_BUTTON)
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val successor = RivePointerInputDispatcher(pointers) { type, _, _, button ->
            events += type to button
        }
        successor.onChange(PointerEventType.Move, mouse(true, true), SECONDARY_BUTTON)
        successor.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Move to RivePointerButton.Primary,
            RivePointerCommand.Release to RivePointerButton.Secondary,
        )
    }

    test("a button pressed during a press isn't reported") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), PRIMARY_BUTTON)
        dispatcher.onChange(
            PointerEventType.Move,
            mouse(true, true),
            PRIMARY_AND_SECONDARY_BUTTONS,
        )
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Primary,
            RivePointerCommand.Move to RivePointerButton.Primary,
            RivePointerCommand.Release to RivePointerButton.Primary,
        )
    }

    test("a cancelled press sends no up when it's released, and the next press does") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), PRIMARY_BUTTON)
        dispatcher.cancel()
        events.clear()
        // Compose cancels input on a density change without ending the gesture, so the release
        // still arrives.
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe emptyList()
        events.clear()
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), PRIMARY_BUTTON)
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Primary,
            RivePointerCommand.Release to RivePointerButton.Primary,
        )
    }

    test("a touch press and its release are primary") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        dispatcher.onChange(PointerEventType.Press, change(1, true, false), NO_BUTTONS)
        dispatcher.onChange(PointerEventType.Release, change(1, false, true), NO_BUTTONS)
        events shouldBe listOf(
            RivePointerCommand.Press to RivePointerButton.Primary,
            RivePointerCommand.Release to RivePointerButton.Primary,
            RivePointerCommand.Exit to RivePointerButton.Primary,
        )
    }

    test("pending exits follow the pointers that still owe Rive an exit") {
        val pointers = RivePointerInputState()
        val dispatcher = RivePointerInputDispatcher(pointers) { _, _, _, _ -> }
        val pending = mutableListOf(pointers.hasPendingExits)
        dispatcher.onChange(PointerEventType.Press, mouse(true, false), SECONDARY_BUTTON)
        pending += pointers.hasPendingExits
        dispatcher.onChange(PointerEventType.Exit, mouse(true, true), SECONDARY_BUTTON)
        pending += pointers.hasPendingExits
        dispatcher.onChange(PointerEventType.Move, mouse(true, true), SECONDARY_BUTTON)
        pending += pointers.hasPendingExits
        dispatcher.onChange(PointerEventType.Release, mouse(false, true), NO_BUTTONS)
        pending += pointers.hasPendingExits
        dispatcher.onChange(PointerEventType.Move, mouse(false, false), NO_BUTTONS)
        pending += pointers.hasPendingExits
        dispatcher.cancel()
        pending += pointers.hasPendingExits
        pending shouldBe listOf(false, true, true, true, true, true, false)
    }

    test("a stylus press with the secondary bit is primary") {
        val events = mutableListOf<Pair<RivePointerCommand, RivePointerButton>>()
        val dispatcher =
            RivePointerInputDispatcher { type, _, _, button -> events += type to button }
        val stylus = change(1, true, false, type = PointerType.Stylus)
        dispatcher.onChange(PointerEventType.Press, stylus, SECONDARY_BUTTON)
        events shouldBe listOf(RivePointerCommand.Press to RivePointerButton.Primary)
    }
})
