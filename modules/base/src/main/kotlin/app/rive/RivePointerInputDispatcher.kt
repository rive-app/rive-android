package app.rive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType

/** Commands forwarded to Rive, including cancellation which has no Compose event type. */
internal enum class RivePointerCommand { Press, Move, Release, Cancel, Exit }

/**
 * Keeps transitions local to each contact in a multi-pointer Compose event.
 *
 * A press sends a down for each of its mouse buttons, and its release sends an up for each of them.
 * The dispatcher reads the buttons when the first one is pressed and releases them when the last
 * one is released, so a button pressed while another is held isn't reported. A release sends ups
 * only for a press that [pointers] recorded and that wasn't cancelled, and a pointer that leaves
 * while pressed keeps its press.
 *
 * @param pointers The pointer state to continue from, shared with the dispatchers of replaced
 *    filters.
 * @param dispatch Sends a pointer event to Rive at its surface position, with its mouse button.
 *    Moves, cancels, and exits always get [RivePointerButton.Primary].
 */
internal class RivePointerInputDispatcher(
    private val pointers: RivePointerInputState = RivePointerInputState(),
    private val dispatch: (RivePointerCommand, Int, Offset, RivePointerButton) -> Unit,
) {
    /**
     * Dispatches transitions and movement for one pointer in a Compose event.
     *
     * @param type The type of the entire event.
     * @param change The current and previous state of this pointer.
     * @param buttons The buttons held during the entire event. Only a press reads them.
     */
    fun onChange(type: PointerEventType, change: PointerInputChange, buttons: PointerButtons) {
        val id = change.id.value.toInt()
        val position = change.position
        val movedWhilePressed = change.pressed && position != change.previousPosition
        when {
            type == PointerEventType.Exit && !change.pressed -> {
                pointers.exit(id)
                dispatch(RivePointerCommand.Exit, id, position, RivePointerButton.Primary)
            }

            change.pressed && !change.previousPressed -> {
                val pressedButtons = RivePointerButton.fromCompose(change.type, buttons)
                pointers.press(id, position, pressedButtons)
                pressedButtons.forEach { button ->
                    dispatch(RivePointerCommand.Press, id, position, button)
                }
            }

            !change.pressed && change.previousPressed -> {
                val releasedButtons = pointers.release(id)
                releasedButtons.forEach { button ->
                    dispatch(RivePointerCommand.Release, id, position, button)
                }
                if (change.type == PointerType.Mouse) {
                    // A mouse goes on hovering, and an exit would end its lock.
                    pointers.move(id, position)
                } else {
                    // Rive expects up and exit when a pointer is released along the Z
                    // axis.
                    dispatch(RivePointerCommand.Exit, id, position, RivePointerButton.Primary)
                }
            }

            // A pointer that leaves while pressed moves out instead, because an exit would end its
            // press in Rive before its release or a cancel could.
            type == PointerEventType.Move || type == PointerEventType.Exit || movedWhilePressed -> {
                pointers.move(id, position)
                dispatch(RivePointerCommand.Move, id, position, RivePointerButton.Primary)
            }
        }
    }

    /**
     * Cancels presses and exits pointers that may still hover in Rive, at their last known
     * positions. Their later releases send no ups.
     */
    fun cancel() {
        pointers.cancel().forEach { (id, pointer) ->
            if (pointer.pressedButtons.isNotEmpty()) {
                dispatch(RivePointerCommand.Cancel, id, pointer.position, RivePointerButton.Primary)
            }
            // Rive's cancel exits only a pointer whose press it received, and Rive receives a
            // right or middle press only over a listener for that button.
            if (RivePointerButton.Primary !in pointer.pressedButtons) {
                dispatch(RivePointerCommand.Exit, id, pointer.position, RivePointerButton.Primary)
            }
        }
    }
}
