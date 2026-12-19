package app.rive.runtime.kotlin.controllers

import android.graphics.PointF
import android.graphics.RectF
import androidx.annotation.OpenForTesting
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import app.rive.RiveLog
import app.rive.core.traceSection
import app.rive.runtime.kotlin.ChangedInput
import app.rive.runtime.kotlin.Observable
import app.rive.runtime.kotlin.RiveAnimationView
import app.rive.runtime.kotlin.core.AdvanceResult
import app.rive.runtime.kotlin.core.Alignment
import app.rive.runtime.kotlin.core.Artboard
import app.rive.runtime.kotlin.core.Direction
import app.rive.runtime.kotlin.core.File
import app.rive.runtime.kotlin.core.Fit
import app.rive.runtime.kotlin.core.Helpers
import app.rive.runtime.kotlin.core.LayerState
import app.rive.runtime.kotlin.core.LinearAnimationInstance
import app.rive.runtime.kotlin.core.Loop
import app.rive.runtime.kotlin.core.PlayableInstance
import app.rive.runtime.kotlin.core.RefCount
import app.rive.runtime.kotlin.core.RiveEvent
import app.rive.runtime.kotlin.core.SMIBoolean
import app.rive.runtime.kotlin.core.SMINumber
import app.rive.runtime.kotlin.core.SMITrigger
import app.rive.runtime.kotlin.core.StateMachineInstance
import app.rive.runtime.kotlin.core.errors.TextValueRunException
import app.rive.runtime.kotlin.core.errors.ViewModelException
import app.rive.runtime.kotlin.renderers.PointerEvents
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

@RequiresOptIn(
    message = "This API is experimental. It may be changed in the future without notice."
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class ControllerStateManagement

/** Keeps track of the state of a given controller so that it can be saved and restored. */
@ControllerStateManagement
class ControllerState internal constructor(
    val file: File,
    val activeArtboard: Artboard,
    @Deprecated(
        "Linear animations are deprecated. Use a state machine to control playback instead."
    )
    val animations: List<LinearAnimationInstance>,
    @Deprecated(
        "Linear animations are deprecated. Use a state machine to control playback instead."
    )
    val playingAnimations: HashSet<LinearAnimationInstance>,
    @Deprecated(
        message = "Multiple state machines are deprecated. Use only the first state machine.",
        level = DeprecationLevel.WARNING
    )
    val stateMachines: List<StateMachineInstance>,
    @Deprecated(
        message = "Multiple state machines are deprecated. Use only the first state machine.",
        level = DeprecationLevel.WARNING
    )
    val playingStateMachines: HashSet<StateMachineInstance>,
    val isActive: Boolean,
) {
    fun dispose() {
        file.release()
        activeArtboard.release()
    }
}

typealias OnStartCallback = () -> Unit

/**
 * Controls the file, artboard, animations, and state machines displayed by a legacy Rive view.
 *
 * @deprecated Use the APIs in the `app.rive` package. The legacy API will be removed in a future
 *    release.
 */
@Deprecated(
    message = "The legacy API is deprecated. Use the APIs in the app.rive package.",
    level = DeprecationLevel.WARNING
)
@OpenForTesting
class RiveFileController internal constructor(
    @Deprecated(
        "Linear animations are deprecated. Use a state machine to control playback instead."
    )
    var loop: Loop = Loop.AUTO,
    var autoplay: Boolean = true,
    file: File? = null,
    activeArtboard: Artboard? = null,
    var onStart: OnStartCallback? = null,

    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    @get:VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal val changedInputs: ConcurrentLinkedQueue<ChangedInput> = ConcurrentLinkedQueue(),
) : Observable<RiveFileController.Listener>,
    RefCount {

    // The "primary" constructor as the actual primary is internal to expose the queue for testing.
    constructor(
        loop: Loop = Loop.AUTO,
        autoplay: Boolean = true,
        file: File? = null,
        activeArtboard: Artboard? = null,
        onStart: OnStartCallback? = null,
    ) : this(loop, autoplay, file, activeArtboard, onStart, ConcurrentLinkedQueue())

    companion object {
        const val TAG = "RiveL/RiveFileController"
    }

    init {
        RiveLog.d(TAG) { "Initializing." }
    }

    /**
     * The number of objects referencing this controller.
     *
     * When [refs] > 0 the object will be kept alive with its references. When [refs] reaches 0 it
     * will [release] the file, if any.
     */
    override var refs = AtomicInteger(1)

    /**
     * Whether this controller is active or not. If this is false, it will prevent advancing or
     * drawing.
     */
    var isActive = false

    /**
     * Whether this [activeArtboard] requires resizing or not. If this is true, the artboard will be
     * resized in the next draw call.
     */
    internal var requireArtboardResize = AtomicBoolean(false)

    var fit: Fit = Fit.CONTAIN
        set(value) {
            field = value
            requireArtboardResize.set(true)
            synchronized(startStopLock) {
                onStart?.invoke()
            }
        }
    var alignment: Alignment = Alignment.CENTER
        set(value) {
            field = value
            synchronized(startStopLock) {
                onStart?.invoke()
            }
        }

    /**
     * The scale factor to use for Fit.LAYOUT. If null, it will use a density determined by Rive
     * (automatic). See [RiveFileController.layoutScaleFactorAutomatic] for more details.
     */
    var layoutScaleFactor: Float? = null
        set(value) {
            field = value
            requireArtboardResize.set(true)
            synchronized(startStopLock) {
                onStart?.invoke()
            }
        }

    /**
     * The automatic scale factor set by Rive. This value will only be used if [layoutScaleFactor]
     * is not set (null).
     */
    var layoutScaleFactorAutomatic: Float = 1.0f
        internal set(value) {
            if (field == value) {
                return
            }
            field = value
            requireArtboardResize.set(true)
            synchronized(startStopLock) {
                onStart?.invoke()
            }
        }

    /**
     * The active scale factor to use for Fit.LAYOUT. If the user has set a scale factor, it will
     * use that. Otherwise, it will use the automatic scale factor set by Rive.
     */
    internal val layoutScaleFactorActive: Float
        get() = layoutScaleFactor ?: layoutScaleFactorAutomatic

    var file: File? = file
        set(value) {
            if (value == field) {
                RiveLog.w(TAG) { "Assigning the same file; ignoring." }
                return
            }

            synchronized(field?.fileLock ?: this) {
                // If we have an old file remove all the old values.
                field?.let {
                    RiveLog.d(TAG) { "File set; releasing old file: $it" }
                    reset()
                    // A File shared between views would otherwise keep these alive until the File
                    // itself is released, which may be never.
                    instancedArtboards.forEach(it::releaseArtboard)
                    instancedArtboards.clear()
                    restoredArtboards.forEach(Artboard::release)
                    restoredArtboards.clear()
                    it.release()
                }
                field = value
                // We only need to acquire the reference to the [file] since all the other components
                // will be fetched from this file (and will, in fact, become a dependency of [file])
                RiveLog.d(TAG) { "File set; acquiring new file (if it exists): $value" }
                field?.acquire()
            }
        }

    var activeArtboard: Artboard? = activeArtboard
        set(value) {
            if (value == field) {
                return
            }
            synchronized(file?.fileLock ?: this) {
                RiveLog.d(TAG) { "Artboard set; releasing old artboard (if it exists): $field" }
                field?.release()
                field = value
                RiveLog.d(TAG) { "Artboard set; acquiring new artboard (if it exists): $field" }
                field?.acquire()
                userSetVolume?.let { activeArtboard?.volume = it }
                if (value != null) {
                    // A replacement artboard may require different layout dimensions even when
                    // the surface and layout scale factor have not changed.
                    requireArtboardResize.set(true)
                }
            }
        }

    /**
     * Artboards this controller instanced from [file], as opposed to ones it was given. They are
     * handed back to the File when this controller lets go of it. Only mutated under the File's
     * lock.
     */
    private val instancedArtboards = mutableListOf<Artboard>()

    /**
     * Artboards restored from a saved state, one entry per reference taken over from that state.
     * The controller it was saved from may hand the artboard back to the File at any time, so this
     * reference keeps it alive until this controller lets go of the File. Only mutated under the
     * File's lock.
     */
    private val restoredArtboards = mutableListOf<Artboard>()

    // Warning: `toList()` access is not thread-safe, use animations instead
    private var animationList =
        Collections.synchronizedList(mutableListOf<LinearAnimationInstance>())

    /**
     * The linear animation instances loaded by this controller.
     *
     * @deprecated Linear animations are deprecated. Use a state machine to control playback
     *    instead.
     */
    @Deprecated(
        "Linear animations are deprecated. Use a state machine to control playback instead."
    )
    val animations: List<LinearAnimationInstance>
        get() {
            return synchronized(animationList) {
                animationList.toList()
            }
        }

    // Warning: `toList()` access is not thread-safe, use stateMachines instead
    private var stateMachineList =
        Collections.synchronizedList(mutableListOf<StateMachineInstance>())

    /**
     * The state machine instances loaded by this controller.
     *
     * @deprecated Multiple state machines are deprecated. Use only the first state machine.
     */
    @Deprecated(
        message = "Multiple state machines are deprecated. Use only the first state machine.",
        level = DeprecationLevel.WARNING
    )
    val stateMachines: List<StateMachineInstance>
        get() {
            return synchronized(stateMachineList) {
                stateMachineList.toList()
            }
        }

    // Warning: toHashSet access is not thread-safe, use playingAnimations instead
    private var playingAnimationSet =
        Collections.synchronizedSet(HashSet<LinearAnimationInstance>())

    /**
     * The linear animation instances currently playing on this controller.
     *
     * @deprecated Linear animations are deprecated. Use a state machine to control playback
     *    instead.
     */
    @Deprecated(
        "Linear animations are deprecated. Use a state machine to control playback instead."
    )
    val playingAnimations: HashSet<LinearAnimationInstance>
        get() {
            return synchronized(playingAnimationSet) {
                playingAnimationSet.toHashSet()
            }
        }

    // Warning: toHashSet access is not thread-safe, use playingStateMachines instead
    private var playingStateMachineSet =
        Collections.synchronizedSet(HashSet<StateMachineInstance>())

    /**
     * The state machine instances currently playing on this controller.
     *
     * @deprecated Multiple state machines are deprecated. Use only the first state machine.
     */
    @Deprecated(
        message = "Multiple state machines are deprecated. Use only the first state machine.",
        level = DeprecationLevel.WARNING
    )
    val playingStateMachines: HashSet<StateMachineInstance>
        get() {
            // toHashSet is not thread safe...
            return synchronized(playingStateMachineSet) {
                playingStateMachineSet.toHashSet()
            }
        }

    /**
     * The loaded linear animation instances that are currently paused.
     *
     * @deprecated Linear animations are deprecated. Use a state machine to control playback
     *    instead.
     */
    @Deprecated(
        "Linear animations are deprecated. Use a state machine to control playback instead."
    )
    val pausedAnimations: Set<LinearAnimationInstance>
        get() {
            return animations subtract playingAnimations
        }
    val pausedStateMachines: Set<StateMachineInstance>
        get() {
            return stateMachines subtract playingStateMachines
        }

    /** Lock to prevent race conditions on starting and stopping the rendering thread. */
    internal val startStopLock = ReentrantLock()

    val isAdvancing: Boolean
        get() =
            playingAnimationSet.isNotEmpty() || playingStateMachineSet.isNotEmpty() ||
                changedInputs.isNotEmpty()

    val artboardBounds: RectF
        get() = activeArtboard?.bounds ?: RectF()

    var targetBounds: RectF = RectF()

    /**
     * Get a copy of the state of this controller and acquire a reference to the file to prevent it
     * being released from memory.
     *
     * Returns a [ControllerState] object with everything the controller was using. If the
     * controller is pointing to stale data, it will return null.
     */
    @ControllerStateManagement
    fun saveControllerState(): ControllerState? {
        val mFile = this.file ?: return null
        val mArtboard = this.activeArtboard ?: return null
        synchronized(mFile.fileLock) {
            // This resource had already been released.
            if (!mFile.hasCppObject) {
                return null
            }
            // Acquire the file & artboard to prevent dispose().
            mFile.acquire()
            mArtboard.acquire()

            return ControllerState(
                mFile,
                mArtboard,
                // Duplicate contents to grab a reference to the instances.
                animations = animationList.toList(),
                playingAnimations = playingAnimations.toHashSet(),
                stateMachines = stateMachineList.toList(),
                playingStateMachines = playingStateMachines.toHashSet(),
                isActive
            )
        }
    }

    /**
     * Restore a copy of the state to this Controller.
     *
     * It also [release()]s any resources currently associated with this Controller in favor of the
     * ones stored on the [state].
     */
    @ControllerStateManagement
    fun restoreControllerState(state: ControllerState) {
        synchronized(file?.fileLock ?: this) {
            // Remove all old values.
            reset()
            // Restore all the previous values.
            file = state.file
            activeArtboard = state.activeArtboard
            // Take over the state's artboard reference instead of releasing it, unless this
            // controller already keeps the artboard alive until it lets go of the File.
            synchronized(state.file.fileLock) {
                val artboard = state.activeArtboard
                if (artboard in instancedArtboards || artboard in restoredArtboards) {
                    artboard.release()
                } else {
                    restoredArtboards.add(artboard)
                }
            }
            state.animations.forEach { animationList.add(it) }
            state.stateMachines.forEach { stateMachineList.add(it) }
            state.playingAnimations.forEach { play(it, it.loop, it.direction) }
            state.playingStateMachines.forEach { play(it) }
            isActive = state.isActive
            // Release the File reference the state had acquired to even things out.
            state.file.release()
        }
    }

    /**
     * Note: This is happening in the render thread: this function is synchronized with a
     * ReentrantLock stored on the [File] because this is a critical section with the UI thread.
     * When advancing or performing operations around an animations data structure, be conscious of
     * thread safety.
     */
    @WorkerThread
    fun advance(elapsed: Float) {
        // We need a file to advance.
        val activeFile = file ?: return
        synchronized(activeFile.fileLock) {
            // The file may have been replaced while this thread was waiting for its lock.
            if (file !== activeFile) {
                // This elapsed time belongs to the old file's frame. Applying it to the replacement
                // file would advance the new scene incorrectly. The replacement's setup and start
                // path schedules its own rendering work.
                return
            }

            activeArtboard?.let { ab ->
                // Process all the inputs right away.
                traceSection("Rive/Frame/Advance/ProcessInputs") {
                    processAllInputs()
                }

                // animations could change, lets cut a list.
                // order of animations is important.....
                var shouldArtboardAdvance = false
                traceSection("Rive/Frame/Advance/Animations") {
                    animations.forEach { animationInstance ->
                        if (playingAnimations.contains(animationInstance)) {
                            val advanceResult = animationInstance.advanceAndGetResult(elapsed)
                            animationInstance.apply()

                            when (advanceResult) {
                                AdvanceResult.ONESHOT -> {
                                    stop(animationInstance)
                                }

                                AdvanceResult.LOOP, AdvanceResult.PINGPONG -> {
                                    notifyLoop(animationInstance)
                                }

                                AdvanceResult.ADVANCED -> {
                                    // The controller needs to explicitly call `artboard.advance()`
                                    // only if there are no State Machines playing. That is because
                                    // `StateMachineInstance`s call `advanceAndApply()` that will
                                    // internally advance the artboard.
                                    shouldArtboardAdvance = playingStateMachines.isEmpty()
                                }

                                AdvanceResult.NONE -> Unit // NOP
                            }
                        }
                    }

                    if (shouldArtboardAdvance) {
                        ab.advance(elapsed)
                    }
                }

                val stateMachinesToPause = mutableListOf<StateMachineInstance>()
                traceSection("Rive/Frame/Advance/StateMachines") {
                    stateMachines.forEach { stateMachineInstance ->
                        if (playingStateMachines.contains(stateMachineInstance)) {
                            val stillPlaying =
                                resolveStateMachineAdvance(stateMachineInstance, elapsed)

                            if (!stillPlaying) {
                                stateMachinesToPause.add(stateMachineInstance)
                            }
                        }
                    }

                    // Only remove the state machines if the elapsed time was
                    // greater than 0. 0 elapsed time causes no changes so it's
                    // no-op advance.
                    if (elapsed > 0.0) {
                        stateMachinesToPause.forEach { pause(stateMachine = it) }
                    }
                }

                // Poll the assigned view model instances for changes.
                traceSection("Rive/Frame/Advance/PollViewModelChanges") {
                    playingStateMachines.mapNotNull { it.viewModelInstance }
                        .forEach { it.pollChanges() }
                }

                notifyAdvance(elapsed)
            }
        }
    }

    /**
     * Assigns the [file] to this Controller and instances the artboard provided via [artboardName].
     * If none is provided, it instantiates the first (i.e. default) artboard. If this controller is
     * set to [autoplay] it will also start playing.
     */
    fun setRiveFile(file: File, artboardName: String? = null) {
        if (file == this.file) {
            return
        }
        this.file = file
        // Select the artboard or the first one.
        selectArtboard(artboardName)
    }

    /**
     * Instances the artboard with the specified [name]. If none is provided, it instantiates the
     * first (i.e. default) artboard. If this controller is set to [autoplay] it will also start
     * playing.
     */
    fun selectArtboard(name: String? = null) {
        file?.let {
            val artboard = if (name != null) {
                RiveLog.d(TAG) { "Selecting artboard: $name" }
                it.artboard(name)
            } else {
                RiveLog.d(TAG) { "Selecting null artboard - choosing first." }
                it.firstArtboard
            }
            synchronized(it.fileLock) { instancedArtboards.add(artboard) }
            setArtboard(artboard)
        } ?: run {
            RiveLog.w(TAG) { "selectArtboard: cannot select an Artboard without a valid File." }
        }
    }

    fun autoplay() {
        if (autoplay) {
            RiveLog.d(TAG) {
                "autoplay() with autoplay enabled. Playing all state machines and animations."
            }
            play(settleInitialState = true)
        } else {
            RiveLog.d(TAG) { "autoplay() with autoplay disabled. Advancing the artboard by 0." }
            // advance() locks on the file lock internally
            activeArtboard?.advance(0f)
            synchronized(startStopLock) { onStart?.invoke() }
        }
    }

    private fun setArtboard(ab: Artboard) {
        if (ab == activeArtboard) return
        stopAnimations()
        activeArtboard = ab
        autoplay()
    }

    /**
     * Use the parameters in [rendererAttributes] to initialize [activeArtboard] and any
     * animation/state machine specified by [rendererAttributes] animationName or stateMachine name.
     */
    internal fun setupScene(rendererAttributes: RiveAnimationView.RendererAttributes) {
        RiveLog.d(TAG) { "setupScene" }
        val mFile = file
        if (mFile == null) {
            RiveLog.w(TAG) { "Cannot setupScene without a file." }
            return
        }
        // If anything has been previously set up, remove it.
        reset()
        autoplay = rendererAttributes.autoplay
        alignment = rendererAttributes.alignment
        fit = rendererAttributes.fit
        loop = rendererAttributes.loop

        val abName = rendererAttributes.artboardName

        activeArtboard = (if (abName != null) mFile.artboard(abName) else mFile.firstArtboard)
            .also { synchronized(mFile.fileLock) { instancedArtboards.add(it) } }

        if (rendererAttributes.autoBind && activeArtboard != null) {
            RiveLog.d(TAG) { "Auto-binding to the artboard and all state machines." }
            val activeArtboard = activeArtboard!!
            val defaultInstance = try {
                mFile.defaultViewModelForArtboard(activeArtboard).createDefaultInstance()
            } catch (e: ViewModelException) {
                RiveLog.e(TAG, e) {
                    "Could not auto-bind artboard ${activeArtboard.name}: ${e.message}"
                }
                null
            }
            if (defaultInstance != null) {
                activeArtboard.viewModelInstance = defaultInstance

                // Since state machines aren't created until play(),
                // we need to check if they need to be created now.
                val stateMachineName = rendererAttributes.stateMachineName
                    ?: activeArtboard.stateMachineNames.firstOrNull()
                stateMachineName?.let { getOrCreateStateMachines(it) }
                stateMachines.forEach { it.viewModelInstance = defaultInstance }
            }
        }

        if (autoplay) {
            val animName = rendererAttributes.animationName
            val smName = rendererAttributes.stateMachineName

            if (animName != null) {
                RiveLog.d(TAG) { "Autoplay enabled. Playing animation: $animName." }
                play(animName)
            } else if (smName != null) {
                RiveLog.d(TAG) { "Autoplay enabled. Playing state machine: $smName." }
                play(smName, settleInitialState = true, isStateMachine = true)
            } else {
                RiveLog.d(TAG) { "Autoplay enabled. Playing all state machines and animations." }
                play(settleInitialState = true)
            }
        } else {
            RiveLog.d(TAG) { "Autoplay disabled. Advancing the artboard by 0." }
            activeArtboard?.advance(0f)
            // Schedule a single frame.
            synchronized(startStopLock) { onStart?.invoke() }
        }
    }

    fun play(
        animationNames: List<String>,
        loop: Loop = Loop.AUTO,
        direction: Direction = Direction.AUTO,
        areStateMachines: Boolean = false,
        settleInitialState: Boolean = true,
    ) {
        animationNames.forEach {
            playAnimation(
                animationName = it,
                loop = loop,
                direction = direction,
                isStateMachine = areStateMachines,
                settleInitialState = settleInitialState
            )
        }
    }

    fun play(
        animationName: String,
        loop: Loop = Loop.AUTO,
        direction: Direction = Direction.AUTO,
        isStateMachine: Boolean = false,
        settleInitialState: Boolean = true,
    ) {
        playAnimation(
            animationName = animationName,
            loop = loop,
            direction = direction,
            isStateMachine = isStateMachine,
            settleInitialState = settleInitialState
        )
    }

    /**
     * Restarts paused animations if there are any. Otherwise, it starts playing the first animation
     * (timeline or state machine) in the Artboard.
     */
    fun play(
        loop: Loop = Loop.AUTO,
        direction: Direction = Direction.AUTO,
        settleInitialState: Boolean = true,
    ) {
        activeArtboard?.let { activeArtboard ->
            if (pausedAnimations.isNotEmpty() || pausedStateMachines.isNotEmpty()) {
                animations.forEach {
                    play(animationInstance = it, direction = direction, loop = loop)
                }
                stateMachines.forEach {
                    play(
                        stateMachineInstance = it,
                        settleStateMachineState = settleInitialState
                    )
                }
            } else {
                val animationNames = activeArtboard.animationNames
                if (animationNames.isNotEmpty()) {
                    playAnimation(
                        animationName = animationNames.first(),
                        loop = loop,
                        direction = direction
                    )
                }
                val stateMachineNames = activeArtboard.stateMachineNames
                if (stateMachineNames.isNotEmpty()) {
                    return playAnimation(
                        animationName = stateMachineNames.first(),
                        loop = loop,
                        direction = direction,
                        isStateMachine = true,
                        settleInitialState = settleInitialState
                    )
                }
            }
        }
    }

    fun pause() {
        // pause will modify playing animations, so we cut a list of it first.
        playingAnimations.forEach { pause(it) }
        playingStateMachines.forEach { pause(it) }
    }

    fun pause(animationNames: List<String>, areStateMachines: Boolean = false) {
        if (areStateMachines) {
            stateMachines(animationNames).forEach { pause(it) }
        } else {
            animations(animationNames).forEach { pause(it) }
        }
    }

    fun pause(animationName: String, isStateMachine: Boolean = false) {
        if (isStateMachine) {
            stateMachines(animationName).forEach { pause(stateMachine = it) }
        } else {
            animations(animationName).forEach { pause(animation = it) }
        }
    }

    /** Named [stopAnimations] to avoid conflicting with [stop]. */
    fun stopAnimations() {
        // Check whether we need to go through the synchronized `animations` getter
        if (animationList.isNotEmpty()) {
            animations.forEach { stop(it) }
        }

        // Check whether we need to go through the synchronized `stateMachines` getter
        if (stateMachineList.isNotEmpty()) {
            stateMachines.forEach { stop(it) }
        }
    }

    fun stopAnimations(animationNames: List<String>, areStateMachines: Boolean = false) {
        if (areStateMachines) {
            stateMachines(animationNames).forEach { stop(it) }
        } else {
            animations(animationNames).forEach { stop(it) }
        }
    }

    fun stopAnimations(animationName: String, isStateMachine: Boolean = false) {
        if (isStateMachine) {
            stateMachines(animationName).forEach { stop(it) }
        } else {
            animations(animationName).forEach { stop(it) }
        }
    }

    /**
     * Queues an input with [inputName] so that it can be processed on the next advance. It also
     * tries to start the thread if it's not started, which will internally cause advance to happen
     * at least once.
     */
    private fun queueInput(
        stateMachineName: String,
        inputName: String,
        value: Any? = null,
        path: String? = null,
    ) {
        queueInputs(
            ChangedInput(
                stateMachineName = stateMachineName,
                name = inputName,
                value = value,
                nestedArtboardPath = path
            )
        )
    }

    /**
     * Queues state machine input changes for the next advance.
     *
     * @param inputs The state machine input changes to queue.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    internal fun queueInputs(vararg inputs: ChangedInput) {
        // `synchronize(startStopLock)` so the UI thread will not attempt starting while the worker
        // thread is still deciding to stop.
        // If this happened during an advance, we could potentially miss an input if `isAdvancing`
        // has already been checked and the worker thread stopped.
        synchronized(startStopLock) {
            changedInputs.addAll(inputs)
            // Restart the thread if needed.
            onStart?.invoke()
        }
    }

    @WorkerThread
    private fun processAllInputs() {
        // Gather all state machines that need playing and do that only once.
        val playableSet = mutableSetOf<StateMachineInstance>()
        // No need to lock this: this is being called from `advance()` which holds the file lock.
        while (changedInputs.isNotEmpty()) {
            // There is a small chance that the queue will be emptied by another thread before removing.
            // Null checking the removed item protects against that scenario.
            val input = changedInputs.poll() ?: break
            if (input.nestedArtboardPath == null) {
                val stateMachines = getOrCreateStateMachines(input.stateMachineName)
                stateMachines.forEach { stateMachineInstance ->
                    playableSet.add(stateMachineInstance)
                    when (val smiInput = stateMachineInstance.input(input.name)) {
                        is SMITrigger -> smiInput.fire()
                        is SMIBoolean -> smiInput.value = input.value as Boolean
                        is SMINumber -> smiInput.value = input.value as Float
                    }
                }
            } else {
                when (
                    val smiInput =
                        activeArtboard?.input(input.name, input.nestedArtboardPath)
                ) {
                    is SMITrigger -> {
                        smiInput.fire()
                    }

                    is SMIBoolean -> {
                        smiInput.value = input.value as Boolean
                    }

                    is SMINumber -> {
                        smiInput.value = input.value as Float
                    }
                }
            }
        }
        playableSet.forEach { play(it, settleStateMachineState = false) }
    }

    /**
     * Queues a trigger input to fire.
     *
     * @param stateMachineName The state machine name.
     * @param inputName The trigger input name.
     * @param path An optional nested-artboard path.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    fun fireState(stateMachineName: String, inputName: String, path: String? = null) {
        queueInput(stateMachineName = stateMachineName, inputName = inputName, path = path)
    }

    /**
     * Queues a boolean input value.
     *
     * @param stateMachineName The state machine name.
     * @param inputName The boolean input name.
     * @param value The new input value.
     * @param path An optional nested-artboard path.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    fun setBooleanState(
        stateMachineName: String,
        inputName: String,
        value: Boolean,
        path: String? = null,
    ) {
        queueInput(
            stateMachineName = stateMachineName,
            inputName = inputName,
            value = value,
            path = path
        )
    }

    /**
     * Queues a number input value.
     *
     * @param stateMachineName The state machine name.
     * @param inputName The number input name.
     * @param value The new input value.
     * @param path An optional nested-artboard path.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    fun setNumberState(
        stateMachineName: String,
        inputName: String,
        value: Float,
        path: String? = null,
    ) {
        queueInput(
            stateMachineName = stateMachineName,
            inputName = inputName,
            value = value,
            path = path
        )
    }

    /**
     * Queues a trigger input on a nested artboard to fire.
     *
     * @param inputName The trigger input name.
     * @param path The nested-artboard path.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    fun fireStateAtPath(inputName: String, path: String) {
        queueInput(stateMachineName = "", inputName = inputName, path = path)
    }

    /**
     * Queues a boolean input value on a nested artboard.
     *
     * @param inputName The boolean input name.
     * @param value The new input value.
     * @param path The nested-artboard path.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    fun setBooleanStateAtPath(inputName: String, value: Boolean, path: String) {
        queueInput(stateMachineName = "", inputName = inputName, value = value, path = path)
    }

    /**
     * Queues a number input value on a nested artboard.
     *
     * @param inputName The number input name.
     * @param value The new input value.
     * @param path The nested-artboard path.
     * @deprecated State machine inputs are deprecated. Use data binding properties instead.
     */
    @Deprecated("State machine inputs are deprecated. Use data binding properties instead.")
    fun setNumberStateAtPath(inputName: String, value: Float, path: String) {
        queueInput(stateMachineName = "", inputName = inputName, value = value, path = path)
    }

    /**
     * Get the current value for a text run named [textRunName] on the active artboard if it exists.
     *
     * @deprecated Text runs are deprecated. Use data binding instead.
     */
    @Deprecated("Text runs are deprecated. Use data binding instead.")
    fun getTextRunValue(textRunName: String): String? = activeArtboard?.getTextRunValue(textRunName)

    /**
     * Get the text value for a text run named [textRunName] on the nested artboard represented at
     * [path].
     *
     * @deprecated Text runs are deprecated. Use data binding instead.
     */
    @Deprecated("Text runs are deprecated. Use data binding instead.")
    fun getTextRunValue(textRunName: String, path: String): String? =
        activeArtboard?.getTextRunValue(textRunName, path)

    /**
     * Set the text value for a text run named [textRunName] to [textValue] on the active artboard.
     *
     * @throws TextValueRunException if the text run does not exist.
     * @deprecated Text runs are deprecated. Use data binding instead.
     */
    @Deprecated("Text runs are deprecated. Use data binding instead.")
    fun setTextRunValue(textRunName: String, textValue: String) {
        activeArtboard?.setTextRunValue(textRunName, textValue)
        stateMachines.forEach {
            play(it, settleStateMachineState = false)
        }
    }

    /**
     * Set the text value for a text run named [textRunName] to [textValue] on the nested artboard
     * represented at [path].
     *
     * @throws TextValueRunException if the text run does not exist.
     * @deprecated Text runs are deprecated. Use data binding instead.
     */
    @Deprecated("Text runs are deprecated. Use data binding instead.")
    fun setTextRunValue(textRunName: String, textValue: String, path: String) {
        activeArtboard?.setTextRunValue(textRunName, textValue, path)
        stateMachines.forEach {
            play(it, settleStateMachineState = false)
        }
    }

    private var userSetVolume: Float? = null // Default value

    /** Get the active [Artboard]'s volume. */
    fun getVolume(): Float? = activeArtboard?.volume

    /** Set the active [Artboard]'s volume to [value]. */
    fun setVolume(value: Float) {
        userSetVolume = value
        activeArtboard?.volume = value
    }

    private fun animations(animationName: String): List<LinearAnimationInstance> =
        animations(listOf(animationName))

    private fun stateMachines(animationName: String): List<StateMachineInstance> =
        stateMachines(listOf(animationName))

    private fun animations(animationNames: Collection<String>): List<LinearAnimationInstance> =
        animations.filter {
            animationNames.contains(it.name)
        }

    private fun stateMachines(animationNames: Collection<String>): List<StateMachineInstance> =
        stateMachines.filter {
            animationNames.contains(it.name)
        }

    private fun getOrCreateStateMachines(animationName: String): List<StateMachineInstance> {
        val stateMachineInstances = stateMachines(animationName)
        if (stateMachineInstances.isEmpty()) {
            activeArtboard?.let { activeArtboard ->
                val stateMachineInstance = activeArtboard.stateMachine(animationName)
                stateMachineList.add(stateMachineInstance)
                return listOf(stateMachineInstance)
            }
        }
        return stateMachineInstances
    }

    private fun playAnimation(
        animationName: String,
        loop: Loop = Loop.AUTO,
        direction: Direction = Direction.AUTO,
        isStateMachine: Boolean = false,
        settleInitialState: Boolean = true,
    ) {
        if (isStateMachine) {
            val stateMachineInstances = getOrCreateStateMachines(animationName)
            stateMachineInstances.forEach { play(it, settleInitialState) }
        } else {
            val animationInstances = animations(animationName)
            animationInstances.forEach { play(it, loop, direction) }
            if (animationInstances.isEmpty()) {
                activeArtboard?.let { activeArtboard ->
                    val animationInstance = activeArtboard.animation(animationName)
                    play(animationInstance, loop, direction)
                }
            }
        }
    }

    /**
     * Advances one state machine and reports its events and state changes to registered listeners.
     *
     * The active file's lock covers the complete operation so event snapshots, advancement, and
     * state-change snapshots cannot interleave with another thread's native mutations.
     * Callers may already hold the same monitor to group this with related artboard mutations;
     * JVM monitors are re-entrant.
     *
     * @param stateMachineInstance The retained state machine to evaluate.
     * @param elapsed The elapsed time in seconds.
     * @return `true` if the state machine needs further advancement, or `false` if the controller
     *    no longer has the same active file to advance.
     */
    internal fun resolveStateMachineAdvance(
        stateMachineInstance: StateMachineInstance,
        elapsed: Float,
    ): Boolean {
        val activeFile = file ?: return false
        return synchronized(activeFile.fileLock) {
            // The file may have been replaced while this thread was waiting for its lock.
            if (file !== activeFile) {
                // Do not advance a state machine from the replaced file after its native objects
                // may have been released. Callers that interpret `false` as settled already hold
                // this file lock, so they cannot reach this branch.
                return@synchronized false
            }

            if (eventListeners.isNotEmpty()) {
                stateMachineInstance.eventsReported.forEach {
                    notifyEvent(it)
                }
            }
            val stillPlaying = stateMachineInstance.advance(elapsed)
            if (listeners.isNotEmpty()) {
                stateMachineInstance.statesChanged.forEach {
                    notifyStateChanged(stateMachineInstance, it)
                }
            }
            stillPlaying
        }
    }

    internal fun play(
        stateMachineInstance: StateMachineInstance,
        settleStateMachineState: Boolean = true,
    ) {
        if (!stateMachineList.contains(stateMachineInstance)) {
            stateMachineList.add(stateMachineInstance)
        }

        // Special case:
        // When we start to "play" a state machine, we want it to settle on its initial state
        // otherwise it maybe "stuck" on the Enter state causing issues for fireState triggers.
        // https://2dimensions.slack.com/archives/CLLCU09T6/p1638984141105200
        if (settleStateMachineState) {
            resolveStateMachineAdvance(stateMachineInstance, 0f)
        }

        synchronized(startStopLock) {
            playingStateMachineSet.add(stateMachineInstance)
            onStart?.invoke()
        }
        notifyPlay(stateMachineInstance)
    }

    internal fun play(
        animationInstance: LinearAnimationInstance,
        loop: Loop,
        direction: Direction,
    ) {
        // If a loop mode was specified, use it, otherwise fall back to a predefined default loop,
        // otherwise just use what the animation is configured to be.
        // not really sure if sticking loop into the xml thing makes much sense...
        val appliedLoop = if (loop == Loop.AUTO) this.loop else loop
        if (appliedLoop != Loop.AUTO) {
            animationInstance.loop = appliedLoop
        }
        if (!animationList.contains(animationInstance)) {
            if (direction == Direction.BACKWARDS) {
                animationInstance.time(animationInstance.endTime)
            }
            animationList.add(animationInstance)
        }
        if (direction != Direction.AUTO) {
            animationInstance.direction = direction
        }
        synchronized(startStopLock) {
            playingAnimationSet.add(animationInstance)
            onStart?.invoke()
        }
        notifyPlay(animationInstance)
    }

    private fun pause(animation: LinearAnimationInstance) {
        val removed = playingAnimationSet.remove(animation)
        if (removed) {
            notifyPause(animation)
        }
    }

    private fun pause(stateMachine: StateMachineInstance) {
        val removed = playingStateMachineSet.remove(stateMachine)
        if (removed) {
            notifyPause(stateMachine)
        }
    }

    private fun stop(animation: LinearAnimationInstance) {
        playingAnimationSet.remove(animation)
        val removed = animationList.remove(animation)
        if (removed) {
            notifyStop(animation)
        }
    }

    private fun stop(stateMachine: StateMachineInstance) {
        playingStateMachineSet.remove(stateMachine)
        val removed = stateMachineList.remove(stateMachine)
        if (removed) {
            notifyStop(stateMachine)
        }
    }

    /**
     * Dispatches a pointer event to the active state machines.
     *
     * The file lock must cover pointer processing, any resulting zero-time advance, state-change
     * notification, and view model polling. Otherwise, the render worker can advance between the
     * changed-state count and indexed state reads, invalidating the snapshot being notified.
     *
     * @param eventType The type of pointer event to dispatch.
     * @param pointerID The pointer identifier supplied by Android.
     * @param x The pointer's horizontal position in view coordinates.
     * @param y The pointer's vertical position in view coordinates.
     */
    fun pointerEvent(eventType: PointerEvents, pointerID: Int, x: Float, y: Float) {
        val activeFile = file ?: return
        synchronized(activeFile.fileLock) {
            // The file may have been replaced while this thread was waiting for its lock.
            if (file !== activeFile) {
                return@synchronized
            }
            traceSection("Rive/PointerInput") {
                val artboardEventLocation = artboardSpace(x, y)
                stateMachines.forEach { stateMachine ->

                    val shouldAdvance = when (eventType) {
                        PointerEvents.POINTER_DOWN -> {
                            stateMachine.pointerDown(
                                pointerID,
                                artboardEventLocation.x,
                                artboardEventLocation.y
                            )
                        }

                        PointerEvents.POINTER_UP -> {
                            stateMachine.pointerUp(
                                pointerID,
                                artboardEventLocation.x,
                                artboardEventLocation.y
                            )
                        }

                        PointerEvents.POINTER_MOVE -> {
                            stateMachine.pointerMove(
                                pointerID,
                                artboardEventLocation.x,
                                artboardEventLocation.y
                            )
                            false
                        }

                        PointerEvents.POINTER_EXIT -> {
                            stateMachine.pointerExit(
                                pointerID,
                                artboardEventLocation.x,
                                artboardEventLocation.y
                            )
                            false
                        }
                    }
                    play(stateMachine, settleStateMachineState = false)
                    if (shouldAdvance) {
                        resolveStateMachineAdvance(stateMachine, 0f)
                        stateMachine.viewModelInstance?.pollChanges()
                    }
                }
            }
        }
    }

    // TODO: once we start composing artboards we may need x,y offsets here...
    private fun artboardSpace(x: Float, y: Float): PointF = Helpers.convertToArtboardSpace(
        touchBounds = targetBounds,
        touchLocation = PointF(x, y),
        fit = fit,
        alignment = alignment,
        artboardBounds = activeArtboard?.bounds ?: RectF(),
        scaleFactor = layoutScaleFactorActive
    )

    /** Runs [action] on each state machine that wants a pointer locked, then keeps it playing. */
    private fun withPointerLockWanted(action: (StateMachineInstance) -> Unit) {
        val activeFile = file ?: return
        synchronized(activeFile.fileLock) {
            if (file !== activeFile) {
                return@synchronized
            }
            stateMachines.filter { it.pointerLockWanted != null }.forEach { stateMachine ->
                action(stateMachine)
                play(stateMachine, settleStateMachineState = false)
            }
        }
    }

    /** Says whether the view can lock the pointer that is about to press. */
    internal fun canLockPointer(value: Boolean) {
        val activeFile = file ?: return
        synchronized(activeFile.fileLock) {
            stateMachines.forEach { it.canLockPointer(value) }
        }
    }

    /** The pointer a state machine wants locked, or null. */
    internal fun pointerLockWanted(): Int? {
        val activeFile = file ?: return null
        return synchronized(activeFile.fileLock) {
            stateMachines.firstNotNullOfOrNull { it.pointerLockWanted }
        }
    }

    /** Answers the wanted lock, or says the view lost it. */
    internal fun pointerLockChanged(locked: Boolean) =
        withPointerLockWanted { it.pointerLockChanged(locked) }

    /** Moves the locked pointer by a distance in view pixels. */
    internal fun pointerMoveRelative(pointerID: Int, x: Float, y: Float) {
        withPointerLockWanted {
            val origin = artboardSpace(0f, 0f)
            val moved = artboardSpace(x, y)
            it.pointerMoveRelative(pointerID, moved.x - origin.x, moved.y - origin.y)
        }
    }

    // == Listeners ==
    private var _listeners: MutableSet<Listener> =
        Collections.synchronizedSet(HashSet<Listener>())

    /**
     * A snapshot of the registered controller listeners.
     *
     * @deprecated Controller listeners are deprecated. Use data binding instead.
     */
    @Deprecated("Controller listeners are deprecated. Use data binding instead.")
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    val listeners: HashSet<Listener>
        get() {
            return synchronized(_listeners) { _listeners.toHashSet() }
        }

    private var _eventListeners: MutableSet<RiveEventListener> =
        Collections.synchronizedSet(HashSet<RiveEventListener>())

    /**
     * A snapshot of the registered event listeners.
     *
     * @deprecated Rive events are deprecated. Use data binding instead.
     */
    @Deprecated("Rive events are deprecated. Use data binding instead.")
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    val eventListeners: HashSet<RiveEventListener>
        get() {
            return synchronized(_eventListeners) { _eventListeners.toHashSet() }
        }

    /**
     * Registers a legacy controller [listener].
     *
     * @param listener The listener to register.
     * @deprecated Controller listeners are deprecated. Use data binding instead.
     */
    @Deprecated("Controller listeners are deprecated. Use data binding instead.")
    override fun registerListener(listener: Listener) {
        synchronized(startStopLock) {
            _listeners.add(listener)
        }
    }

    /**
     * Unregisters a legacy controller [listener].
     *
     * @param listener The listener to unregister.
     * @deprecated Controller listeners are deprecated. Use data binding instead.
     */
    @Deprecated("Controller listeners are deprecated. Use data binding instead.")
    override fun unregisterListener(listener: Listener) {
        synchronized(startStopLock) {
            _listeners.remove(listener)
        }
    }

    /**
     * Adds a [RiveEventListener] to get notified on [RiveEvent]s.
     *
     * Remove with: [removeEventListener].
     *
     * @deprecated Rive events are deprecated. Use data binding instead.
     */
    @Deprecated("Rive events are deprecated. Use data binding instead.")
    fun addEventListener(listener: RiveEventListener) {
        synchronized(startStopLock) {
            _eventListeners.add(listener)
        }
    }

    /**
     * Removes the [listener].
     *
     * @deprecated Rive events are deprecated. Use data binding instead.
     */
    @Deprecated("Rive events are deprecated. Use data binding instead.")
    fun removeEventListener(listener: RiveEventListener) {
        synchronized(startStopLock) {
            _eventListeners.remove(listener)
        }
    }

    private fun notifyPlay(playableInstance: PlayableInstance) {
        listeners.toList().forEach { it.notifyPlay(playableInstance) }
    }

    private fun notifyPause(playableInstance: PlayableInstance) {
        listeners.toList().forEach { it.notifyPause(playableInstance) }
    }

    private fun notifyStop(playableInstance: PlayableInstance) {
        listeners.toList().forEach { it.notifyStop(playableInstance) }
    }

    private fun notifyLoop(playableInstance: PlayableInstance) {
        listeners.toList().forEach { it.notifyLoop(playableInstance) }
    }

    @WorkerThread
    private fun notifyAdvance(elapsed: Float) {
        listeners.toList().forEach { it.notifyAdvance(elapsed) }
    }

    private fun notifyStateChanged(stateMachine: StateMachineInstance, state: LayerState) {
        listeners.toList()
            .forEach { it.notifyStateChanged(stateMachine.name, state.toString()) }
    }

    private fun notifyEvent(event: RiveEvent) {
        eventListeners.toList().forEach { it.notifyEvent(event) }
    }

    /**
     * We want to clear out all references to objects with potentially stale native counterparts.
     */
    internal fun reset() {
        RiveLog.d(TAG) { "Resetting." }
        playingAnimationSet.clear()
        animationList.clear()
        playingStateMachineSet.clear()
        stateMachineList.clear()
        changedInputs.clear()
        activeArtboard = null
    }

    /**
     * Release a reference associated with this Controller. If [refs] == 0, then give up all
     * resources and [release] the file.
     *
     * @throws IllegalStateException If [refs] is 0
     */
    @Throws(IllegalStateException::class)
    override fun release(): Int {
        val old = refs.get()
        RiveLog.d(TAG) { "Releasing. Old: $old; New: ${old - 1}" }
        val count = super.release()
        require(count >= 0)

        if (count == 0) {
            require(!isActive)
            // Will `release()` the file if one was set
            RiveLog.d(TAG) { "Final count is 0. Setting file to null." }
            file = null
        }
        return count
    }

    /**
     * Receives legacy playback and state change callbacks from this controller.
     *
     * @deprecated Controller listeners are deprecated. Use data binding instead.
     */
    @Deprecated("Controller listeners are deprecated. Use data binding instead.")
    interface Listener {
        fun notifyPlay(animation: PlayableInstance)
        fun notifyPause(animation: PlayableInstance)
        fun notifyStop(animation: PlayableInstance)

        /**
         * Reports that a linear animation looped.
         *
         * @deprecated Linear animations are deprecated. Use a state machine to control playback
         *    instead.
         */
        @Deprecated(
            "Linear animations are deprecated. Use a state machine to control playback instead."
        )
        fun notifyLoop(animation: PlayableInstance)
        fun notifyStateChanged(stateMachineName: String, stateName: String)
        fun notifyAdvance(elapsed: Float) {}
    }

    /**
     * Receives events reported by a state machine.
     *
     * @deprecated Rive events are deprecated. Use data binding instead.
     */
    @Deprecated("Rive events are deprecated. Use data binding instead.")
    interface RiveEventListener {
        fun notifyEvent(event: RiveEvent)
    }
}
