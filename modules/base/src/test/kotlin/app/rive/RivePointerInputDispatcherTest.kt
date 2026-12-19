package app.rive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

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

class RivePointerInputDispatcherTest : FunSpec({
    test("press and release affect only the changed pointer") {
        val events = mutableListOf<Pair<RivePointerCommand, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Press, change(1, true, false))
        events.clear()
        dispatcher.onChange(PointerEventType.Press, change(1, true, true))
        dispatcher.onChange(PointerEventType.Press, change(2, true, false))
        events shouldBe listOf(RivePointerCommand.Move to 1, RivePointerCommand.Press to 2)
        events.clear()
        dispatcher.onChange(PointerEventType.Release, change(1, true, true))
        dispatcher.onChange(PointerEventType.Release, change(2, false, true))
        dispatcher.onChange(PointerEventType.Move, change(1, true, true))
        events shouldBe listOf(
            RivePointerCommand.Move to 1,
            RivePointerCommand.Release to 2,
            RivePointerCommand.Exit to 2,
            RivePointerCommand.Move to 1,
        )
    }

    test("a released mouse goes on hovering") {
        val events = mutableListOf<Pair<RivePointerCommand, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _ -> events += type to id }
        dispatcher.onChange(
            PointerEventType.Press,
            change(1, true, false, type = PointerType.Mouse)
        )
        dispatcher.onChange(
            PointerEventType.Release,
            change(1, false, true, type = PointerType.Mouse)
        )
        dispatcher.cancel()
        events shouldBe listOf(
            RivePointerCommand.Press to 1,
            RivePointerCommand.Release to 1,
            RivePointerCommand.Exit to 1,
        )
    }

    test(
        "cancel ends each remaining press once at its last position"
    ) {
        val events = mutableListOf<Triple<RivePointerCommand, Int, Offset>>()
        val dispatcher = RivePointerInputDispatcher { type, id, p -> events += Triple(type, id, p) }
        dispatcher.onChange(PointerEventType.Press, change(1, true, false))
        dispatcher.onChange(PointerEventType.Press, change(2, true, false))
        dispatcher.onChange(PointerEventType.Press, change(3, true, false))
        dispatcher.onChange(PointerEventType.Release, change(2, false, true))
        dispatcher.onChange(PointerEventType.Move, change(1, true, true, Offset(30f, 40f)))
        events.clear()
        dispatcher.cancel()
        dispatcher.cancel()
        dispatcher.onChange(PointerEventType.Press, change(1, true, false))
        events shouldBe listOf(
            Triple(RivePointerCommand.Cancel, 1, Offset(30f, 40f)),
            Triple(RivePointerCommand.Cancel, 3, Offset(3f, 20f)),
            Triple(RivePointerCommand.Press, 1, Offset(1f, 20f)),
        )
    }

    test("cancel uses the press position after a hover becomes a press") {
        val events = mutableListOf<Pair<RivePointerCommand, Offset>>()
        val dispatcher = RivePointerInputDispatcher { type, _, p -> events += type to p }
        val hover = Offset(10f, 20f)
        val press = Offset(30f, 40f)
        dispatcher.onChange(PointerEventType.Move, change(1, false, false, hover))
        dispatcher.onChange(PointerEventType.Press, change(1, true, false, press))
        dispatcher.cancel()
        events shouldBe listOf(
            RivePointerCommand.Move to hover,
            RivePointerCommand.Press to press,
            RivePointerCommand.Cancel to press,
        )
    }

    test("cancel exits a hovering pointer without cancelling a press") {
        val events = mutableListOf<RivePointerCommand>()
        val dispatcher = RivePointerInputDispatcher { type, _, _ -> events += type }
        dispatcher.onChange(PointerEventType.Move, change(1, false, false))
        dispatcher.cancel()
        events shouldBe listOf(RivePointerCommand.Move, RivePointerCommand.Exit)
    }

    test("hover moves and exits without pressing") {
        val events = mutableListOf<Pair<RivePointerCommand, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Move, change(1, false, false))
        dispatcher.onChange(PointerEventType.Exit, change(1, false, false))
        dispatcher.cancel()
        events shouldBe listOf(RivePointerCommand.Move to 1, RivePointerCommand.Exit to 1)
    }
})
