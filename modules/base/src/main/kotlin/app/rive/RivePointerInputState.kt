package app.rive

import androidx.compose.ui.geometry.Offset

/**
 * Pointer state that the [Rive] composable keeps for one state machine across its pointer input
 * filters.
 *
 * It keeps the last position of each pointer that still owes Rive an exit, and the buttons of each
 * press sent to Rive that hasn't been released or cancelled.
 */
internal class RivePointerInputState {
    /** Pointers that still owe Rive an exit, by pointer ID. */
    private val pendingExits = mutableMapOf<Int, ActivePointer>()

    /** Whether any pointer still owes Rive an exit. */
    val hasPendingExits: Boolean
        get() = pendingExits.isNotEmpty()

    /**
     * Records a press, after which the pointer owes Rive an exit.
     *
     * @param id The pointer ID.
     * @param position The position of the press.
     * @param buttons The buttons of the press, replacing any the pointer held before.
     */
    fun press(id: Int, position: Offset, buttons: List<RivePointerButton>) {
        pendingExits[id] = ActivePointer(position, pressedButtons = buttons)
    }

    /**
     * Returns the buttons of the pointer's press that Rive received, or none.
     *
     * @param id The pointer ID.
     */
    fun pressedButtons(id: Int): List<RivePointerButton> =
        pendingExits[id]?.pressedButtons.orEmpty()

    /**
     * Records a move, after which the pointer owes Rive an exit.
     *
     * @param id The pointer ID.
     * @param position The position the pointer moved to.
     */
    fun move(id: Int, position: Offset) {
        pendingExits.getOrPut(id) { ActivePointer(position, pressedButtons = emptyList()) }
            .position = position
    }

    /**
     * Forgets a pointer that left Rive while not pressed.
     *
     * @param id The pointer ID.
     */
    fun exit(id: Int) {
        pendingExits.remove(id)
    }

    /**
     * Forgets a released pointer.
     *
     * @param id The pointer ID.
     * @return The buttons to send ups for. A pointer has none when its press was cancelled or was
     *    made for an earlier state machine.
     */
    fun release(id: Int): List<RivePointerButton> =
        pendingExits.remove(id)?.pressedButtons.orEmpty()

    /**
     * Forgets every pointer that owes Rive an exit, along with its press, so a later release of
     * that pointer sends no ups.
     *
     * @return Each pointer that still owed Rive an exit, by pointer ID.
     */
    fun cancel(): Map<Int, ActivePointer> {
        val exits = pendingExits.toMap()
        pendingExits.clear()
        return exits
    }

    /**
     * A pointer that owes Rive an exit, pressed or hovering.
     *
     * @property position The last known position in surface coordinates.
     * @property pressedButtons The buttons of the press we dispatched to Rive for this pointer, or
     *     none for a hovering pointer. Its release sends ups for these buttons.
     */
    class ActivePointer(var position: Offset, val pressedButtons: List<RivePointerButton>)
}
