package app.rive

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange

/** Keeps transitions local to each contact in a multi-pointer Compose event. */
internal class RivePointerInputDispatcher(
    private val dispatch: (PointerEventType, Int, Offset) -> Unit,
) {
    private val activePointers = mutableMapOf<Int, Offset>()

    fun onChange(type: PointerEventType, change: PointerInputChange) {
        val id = change.id.value.toInt()
        val position = change.position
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

            change.pressed || type == PointerEventType.Move -> {
                activePointers[id] = position
                dispatch(PointerEventType.Move, id, position)
            }
        }
    }

    fun cancel() {
        val pointers = activePointers.toMap()
        activePointers.clear()
        pointers.forEach { (id, position) -> dispatch(PointerEventType.Exit, id, position) }
    }
}
