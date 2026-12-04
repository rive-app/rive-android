package app.rive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange

/**
 * Keeps transitions local to each contact in a multi-pointer Compose event.
 *
 * @param activePointers Last known positions for the state machine's pointers awaiting exit.
 * @param dispatch Sends a pointer event to Rive at its surface position.
 */
internal class RivePointerInputDispatcher(
    private val activePointers: MutableMap<Int, Offset> = mutableMapOf(),
    private val dispatch: (PointerEventType, Int, Offset) -> Unit,
) {
    /**
     * Dispatches transitions and movement for one pointer in a Compose event.
     *
     * @param type The type of the entire event.
     * @param change The current and previous state of this pointer.
     */
    fun onChange(type: PointerEventType, change: PointerInputChange) {
        val id = change.id.value.toInt()
        val position = change.position
        val movedWhilePressed = change.pressed && position != change.previousPosition
        when {
            type == PointerEventType.Exit -> {
                activePointers.remove(id)
                dispatch(PointerEventType.Exit, id, position)
            }

            change.pressed && !change.previousPressed -> {
                activePointers[id] = position
                dispatch(PointerEventType.Press, id, position)
            }

            !change.pressed && change.previousPressed -> {
                activePointers.remove(id)
                // Rive expects up and exit when a pointer is released along the Z
                // axis.
                dispatch(PointerEventType.Release, id, position)
                dispatch(PointerEventType.Exit, id, position)
            }

            type == PointerEventType.Move || movedWhilePressed -> {
                activePointers[id] = position
                dispatch(PointerEventType.Move, id, position)
            }
        }
    }

    /** Sends one exit per tracked pointer at its last known position. */
    fun cancel() {
        val pointers = activePointers.toMap()
        activePointers.clear()
        pointers.forEach { (id, position) -> dispatch(PointerEventType.Exit, id, position) }
    }
}
