package app.rive.runtime.kotlin.core

import app.rive.runtime.kotlin.core.errors.RiveEventException
import app.rive.runtime.kotlin.core.errors.StateMachineInputException
import app.rive.runtime.kotlin.core.errors.ViewModelException
import java.util.concurrent.locks.ReentrantLock

/**
 * The [StateMachineInstance] is a helper to wrap common operations to play a state machine.
 *
 * This object has a counterpart in C++, which implements a lot of functionality. The
 * [unsafeCppPointer] keeps track of this relationship.
 *
 * Use this to keep track of a state machine's current state and progress, and to help [apply]
 * changes that the state machine makes to components in an [Artboard].
 *
 * @param unsafeCppPointer Pointer to the C++ counterpart.
 * @param fileLock Lock shared by the [File] and native graph this state machine belongs to.
 */
class StateMachineInstance(unsafeCppPointer: Long, private val fileLock: ReentrantLock) :
    NativeObject(unsafeCppPointer),
    PlayableInstance {
    private external fun cppAdvance(pointer: Long, elapsedTime: Float): Boolean
    private external fun cppInputCount(cppPointer: Long): Int
    private external fun cppSMIInputByIndex(cppPointer: Long, index: Int): Long
    private external fun cppStateChangedCount(cppPointer: Long): Int
    private external fun cppStateChangedByIndex(cppPointer: Long, index: Int): Long
    private external fun cppReportedEventCount(cppPointer: Long): Int
    private external fun cppReportedEventAt(cppPointer: Long, index: Int): RiveEventReport
    private external fun cppName(cppPointer: Long): String
    private external fun cppLayerCount(cppPointer: Long): Int
    private external fun cppPointerDown(
        cppPointer: Long,
        pointerID: Int,
        x: Float,
        y: Float,
    ): Boolean

    private external fun cppPointerUp(cppPointer: Long, pointerID: Int, x: Float, y: Float): Boolean

    private external fun cppPointerMove(cppPointer: Long, pointerID: Int, x: Float, y: Float)
    private external fun cppPointerExit(cppPointer: Long, pointerID: Int, x: Float, y: Float)
    private external fun cppCanLockPointer(cppPointer: Long, value: Boolean)
    private external fun cppPointerLockWanted(cppPointer: Long): Int
    private external fun cppPointerLockChanged(cppPointer: Long, locked: Boolean)
    private external fun cppPointerMoveRelative(
        cppPointer: Long,
        pointerID: Int,
        x: Float,
        y: Float,
    )
    private external fun cppSetViewModelInstance(cppPointer: Long, viewModel: Long)

    external override fun cppDelete(pointer: Long)

    /** @return The name of state machine. */
    override val name: String
        get() = cppName(cppPointer)

    /** @return The number of layers configured for the state machine. */
    val layerCount: Int
        get() = cppLayerCount(cppPointer)

    /**
     * The [ViewModelInstance] assigned to this state machine. Once assigned, modifications to the
     * properties of the instance will be reflected in the bindings of this state machine.
     *
     * Assigning will apply to both the [StateMachineInstance] and the parent [Artboard]. Assigning
     * null will do nothing.
     */
    var viewModelInstance: ViewModelInstance? = null
        set(value) {
            value?.updateFileLock(fileLock)
            synchronized(fileLock) {
                // Binding mutates the native graph and must not overlap with advance().
                value?.let { cppSetViewModelInstance(cppPointer, it.cppPointer) }
                field = value
            }
        }

    /**
     * @throws ViewModelException If the instance contained by [transfer] has already been assigned
     *    or disposed.
     */
    @Throws(ViewModelException::class)
    fun receiveViewModelInstance(transfer: ViewModelInstance.Transfer): ViewModelInstance =
        transfer.end().also {
            dependencies.add(it)
            viewModelInstance = it
        }

    /**
     * Advance the state machine.
     *
     * @param elapsed The time in seconds to advance by.
     * @return `true` if the state machine will continue to animate after this advance.
     */
    fun advance(elapsed: Float): Boolean =
        synchronized(fileLock) { cppAdvance(cppPointer, elapsed) }

    fun pointerDown(pointerID: Int, x: Float, y: Float) = synchronized(fileLock) {
        cppPointerDown(cppPointer, pointerID, x, y)
    }

    fun pointerUp(pointerID: Int, x: Float, y: Float) = synchronized(fileLock) {
        cppPointerUp(cppPointer, pointerID, x, y)
    }

    fun pointerMove(pointerID: Int, x: Float, y: Float) = synchronized(fileLock) {
        cppPointerMove(cppPointer, pointerID, x, y)
    }

    fun pointerExit(pointerID: Int, x: Float, y: Float) = synchronized(fileLock) {
        cppPointerExit(cppPointer, pointerID, x, y)
    }

    /** Says whether the host can lock the pointer. Until it can, every ask is refused. */
    internal fun canLockPointer(value: Boolean) = synchronized(fileLock) {
        cppCanLockPointer(cppPointer, value)
    }

    /** The pointer this state machine wants locked, or null. */
    internal val pointerLockWanted: Int?
        get() = synchronized(fileLock) { cppPointerLockWanted(cppPointer).takeIf { it >= 0 } }

    /** Answers the wanted lock, or says the host lost it. */
    internal fun pointerLockChanged(locked: Boolean) = synchronized(fileLock) {
        cppPointerLockChanged(cppPointer, locked)
    }

    /** Moves the locked pointer by a distance in artboard units. */
    internal fun pointerMoveRelative(pointerID: Int, x: Float, y: Float) =
        synchronized(fileLock) { cppPointerMoveRelative(cppPointer, pointerID, x, y) }

    /**
     * @return The number of inputs configured for the state machine.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    val inputCount: Int
        get() = synchronized(fileLock) { cppInputCount(cppPointer) }

    /** @return The number of states changed in the last advance. */
    private val stateChangedCount: Int
        get() = cppStateChangedCount(cppPointer)

    /** @return The number of events fired in the last advance. */
    private val reportedEventCount: Int
        get() = cppReportedEventCount(cppPointer)

    private fun convertInput(input: SMIInput): SMIInput = when {
        input.isBoolean -> SMIBoolean(input.cppPointer, fileLock)

        input.isTrigger -> SMITrigger(input.cppPointer, fileLock)

        input.isNumber -> SMINumber(input.cppPointer, fileLock)

        else -> throw StateMachineInputException(
            "Unknown State Machine Input Instance for ${input.name}."
        )
    }

    /**
     * Get the input instance at a given [index] in the state machine.
     *
     * This starts at 0.
     *
     * @throws StateMachineInputException If no [SMIInput] is found at the given [index].
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    @Throws(StateMachineInputException::class)
    fun input(index: Int): SMIInput = synchronized(fileLock) {
        val stateMachineInputPointer = cppSMIInputByIndex(cppPointer, index)
        if (stateMachineInputPointer == NULL_POINTER) {
            throw StateMachineInputException("No StateMachineInput found at index $index.")
        }
        val input = SMIInput(stateMachineInputPointer, fileLock)
        convertInput(input)
    }

    /**
     * Get the input with a given [name] in the state machine.
     *
     * @throws StateMachineInputException If no [SMIInput] is found with the given [name].
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    @Throws(StateMachineInputException::class)
    fun input(name: String): SMIInput = synchronized(fileLock) {
        for (i in 0 until inputCount) {
            val output = input(i)
            if (output.name == name) {
                return output
            }
        }
        throw StateMachineInputException("No StateMachineInput found with name $name.")
    }

    /**
     * @return All inputs in the state machine.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    val inputs: List<SMIInput>
        get() = synchronized(fileLock) { (0 until inputCount).map { input(it) } }

    /**
     * @return The names of all inputs in the state machine.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    val inputNames: List<String>
        get() = synchronized(fileLock) { (0 until inputCount).map { input(it).name } }

    private fun convertLayerState(state: LayerState): LayerState = when {
        state.isAnimationState -> AnimationState(state.cppPointer)
        state.isAnyState -> AnyState(state.cppPointer)
        state.isEntryState -> EntryState(state.cppPointer)
        state.isExitState -> ExitState(state.cppPointer)
        state.isBlendState -> BlendState(state.cppPointer)
        else -> throw StateMachineInputException("Unknown Layer State for $state.")
    }

    /**
     * Get a specific state changed in the last advance.
     *
     * @param index The index of the state.
     * @return The changed layer state at [index].
     * @throws StateMachineInputException If no [LayerState] is found at the given [index].
     */
    @Throws(StateMachineInputException::class)
    fun stateChanged(index: Int): LayerState = synchronized(fileLock) {
        val stateChanged = cppStateChangedByIndex(cppPointer, index)
        if (stateChanged == 0L) {
            throw StateMachineInputException("No LayerState found at index $index.")
        }
        val layerState = LayerState(stateChanged)
        convertLayerState(layerState)
    }

    /**
     * Get a specific event fired in the last advance.
     *
     * @param index The index of the event.
     * @return The reported event at [index].
     * @throws RiveEventException If no event is found at the given [index].
     * @deprecated Rive events are deprecated. Use data binding instead.
     */
    @Deprecated("Rive events are deprecated. Use data binding instead.")
    @Throws(RiveEventException::class)
    fun eventAt(index: Int): RiveEvent = synchronized(fileLock) {
        val eventReport = cppReportedEventAt(cppPointer, index)
        if (eventReport.unsafeCppPointer == NULL_POINTER) {
            throw RiveEventException("No Rive Event found at index $index.")
        }

        eventReport.event
    }

    /**
     * Snapshots all layer states changed in the last advance.
     *
     * The count and indexed reads must share the file lock so a concurrent worker advance cannot
     * reset the native changed-state flags between those operations.
     *
     * @return All layer states changed in the last advance.
     */
    val statesChanged: List<LayerState>
        get() = synchronized(fileLock) {
            (0 until stateChangedCount).map { stateChanged(it) }
        }

    /**
     * Snapshots all events fired in the last advance.
     *
     * The count and indexed reads must share the file lock so a concurrent worker advance cannot
     * reset the native event reports between those operations.
     *
     * @return All events fired in the last advance.
     * @deprecated Rive events are deprecated. Use data binding instead.
     */
    @Deprecated("Rive events are deprecated. Use data binding instead.")
    val eventsReported: List<RiveEvent>
        get() = synchronized(fileLock) {
            (0 until reportedEventCount).map { eventAt(it) }
        }
}
