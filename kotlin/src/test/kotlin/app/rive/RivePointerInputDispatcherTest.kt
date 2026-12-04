package app.rive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private fun change(
    id: Long,
    pressed: Boolean,
    previousPressed: Boolean,
    position: Offset = Offset(id.toFloat(), 20f),
) = PointerInputChange(
    id = PointerId(id),
    uptimeMillis = 20,
    position = position,
    pressed = pressed,
    previousUptimeMillis = 10,
    previousPosition = Offset(id.toFloat(), 10f),
    previousPressed = previousPressed,
    isInitiallyConsumed = false,
)

class RivePointerInputDispatcherTest : FunSpec({
    test("press and release affect only the changed pointer") {
        val events = mutableListOf<Pair<PointerEventType, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Press, change(1, true, false))
        events.clear()
        dispatcher.onChange(PointerEventType.Press, change(1, true, true))
        dispatcher.onChange(PointerEventType.Press, change(2, true, false))
        events shouldBe listOf(PointerEventType.Move to 1, PointerEventType.Press to 2)
        events.clear()
        dispatcher.onChange(PointerEventType.Release, change(1, true, true))
        dispatcher.onChange(PointerEventType.Release, change(2, false, true))
        dispatcher.onChange(PointerEventType.Move, change(1, true, true))
        events shouldBe listOf(
            PointerEventType.Move to 1,
            PointerEventType.Release to 2,
            PointerEventType.Exit to 2,
            PointerEventType.Move to 1,
        )
    }

    test("cancel exits active pointers once at their last positions") {
        val events = mutableListOf<Triple<PointerEventType, Int, Offset>>()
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
            Triple(PointerEventType.Exit, 1, Offset(30f, 40f)),
            Triple(PointerEventType.Exit, 3, Offset(3f, 20f)),
            Triple(PointerEventType.Press, 1, Offset(1f, 20f)),
        )
    }

    test("hover moves and exits without pressing") {
        val events = mutableListOf<Pair<PointerEventType, Int>>()
        val dispatcher = RivePointerInputDispatcher { type, id, _ -> events += type to id }
        dispatcher.onChange(PointerEventType.Move, change(1, false, false))
        dispatcher.onChange(PointerEventType.Exit, change(1, false, false))
        dispatcher.cancel()
        events shouldBe listOf(PointerEventType.Move to 1, PointerEventType.Exit to 1)
    }
})
