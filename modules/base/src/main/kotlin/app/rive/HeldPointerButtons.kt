package app.rive

/**
 * The buttons each pressed pointer releases, by pointer ID. A pointer's release sends an up for
 * each of its buttons.
 *
 * A press of only [RivePointerButton.Primary] stores nothing, so touch presses leave no entries. A
 * pointer with no entry releases [RivePointerButton.Primary].
 */
internal class HeldPointerButtons {
    /** Buttons by pointer ID, for each press other than a press of only the primary button. */
    private val buttonsByPointer = mutableMapOf<Int, List<RivePointerButton>>()

    /**
     * Records the buttons of a press, replacing any the pointer held before.
     *
     * @param pointerId The pointer ID.
     * @param buttons The buttons the pointer's release sends ups for. An empty list sends none.
     */
    fun press(pointerId: Int, buttons: List<RivePointerButton>) {
        if (buttons == RivePointerButton.PRIMARY_ONLY) {
            buttonsByPointer.remove(pointerId)
        } else {
            buttonsByPointer[pointerId] = buttons
        }
    }

    /**
     * Records a press that wasn't sent to Rive, replacing any buttons the pointer held before. Its
     * release sends a primary up only if the press had the primary button, and never a right or
     * middle up, since Rive didn't receive those presses.
     *
     * @param pointerId The pointer ID.
     * @param buttons The buttons of the press.
     */
    fun pressUndelivered(pointerId: Int, buttons: List<RivePointerButton>) {
        val releasedButtons = if (RivePointerButton.Primary in buttons) {
            RivePointerButton.PRIMARY_ONLY
        } else {
            emptyList()
        }
        press(pointerId, releasedButtons)
    }

    /**
     * Forgets a released pointer.
     *
     * @param pointerId The pointer ID.
     * @return The buttons to send ups for, or [RivePointerButton.PRIMARY_ONLY] for a pointer with
     *    no entry, such as one pressed before [forgetAll] or never seen.
     */
    fun release(pointerId: Int): List<RivePointerButton> =
        buttonsByPointer.remove(pointerId) ?: RivePointerButton.PRIMARY_ONLY

    /** Forgets the buttons of every pointer. */
    fun forgetAll() {
        buttonsByPointer.clear()
    }
}
