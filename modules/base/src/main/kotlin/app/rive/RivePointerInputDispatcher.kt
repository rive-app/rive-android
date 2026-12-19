package app.rive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType

/** Commands forwarded to Rive, including cancellation which has no Compose event type. */
internal enum class RivePointerCommand { Press, Move, Release, Cancel, Exit }

/**
 * Keeps transitions local to each contact in a multi-pointer Compose event.
 *
 * @param activePointers Press and hover state retained across recompositions.
 * @param dispatch Sends a pointer event to Rive at its surface position.
 */
internal class RivePointerInputDispatcher(
    private val activePointers: MutableMap<Int, ActivePointer> = mutableMapOf(),
    private val dispatch: (RivePointerCommand, Int, Offset) -> Unit,
) {
    /**
     * A pointer tracked for cancellation, including both pressed and hovering pointers.
     *
     * @property position The last known position in surface coordinates.
     * @property dispatchedPress Whether we dispatched a press to Rive for this pointer. Only
     *     these pointers require cancellation rather than just an exit.
     */
    class ActivePointer(var position: Offset, val dispatchedPress: Boolean)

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
                dispatch(RivePointerCommand.Exit, id, position)
            }

            change.pressed && !change.previousPressed -> {
                activePointers[id] = ActivePointer(position, dispatchedPress = true)
                dispatch(RivePointerCommand.Press, id, position)
            }

            !change.pressed && change.previousPressed -> {
                dispatch(RivePointerCommand.Release, id, position)
                if (change.type == PointerType.Mouse) {
                    // A mouse goes on hovering, and an exit would end its lock.
                    activePointers[id] = ActivePointer(position, dispatchedPress = false)
                } else {
                    activePointers.remove(id)
                    // Rive expects up and exit when a pointer is released along the Z
                    // axis.
                    dispatch(RivePointerCommand.Exit, id, position)
                }
            }

            type == PointerEventType.Move || movedWhilePressed -> {
                activePointers.getOrPut(id) {
                    ActivePointer(position, dispatchedPress = false)
                }.position = position
                dispatch(RivePointerCommand.Move, id, position)
            }
        }
    }

    /** Cancels presses and exits hover-only pointers at their last known positions. */
    fun cancel() {
        val pointers = activePointers.toMap()
        activePointers.clear()
        pointers.forEach { (id, pointer) ->
            val command = if (pointer.dispatchedPress) {
                RivePointerCommand.Cancel
            } else {
                RivePointerCommand.Exit
            }
            dispatch(command, id, pointer.position)
        }
    }
}
