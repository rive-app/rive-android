package app.rive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.ColorInt
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.rive.core.CheckableAutoCloseable
import app.rive.core.ChoreographerFrameTicker
import app.rive.core.CloseOnce
import app.rive.core.CommandQueue
import app.rive.core.FrameTicker
import app.rive.core.RenderingDefaults
import app.rive.core.RiveWorker
import app.rive.core.StateMachineHandle
import app.rive.core.traceAsyncSection
import app.rive.core.traceSection
import app.rive.semantics.AndroidAccessibilityStateProvider
import app.rive.semantics.RiveSemanticsModeController
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private typealias PointerFn =
    (StateMachineHandle, Fit, Float, Float, Int, Float, Float, RivePointerButton) -> Unit

/**
 * Marks APIs that use experimental hardware bitmap rendering.
 *
 * Hardware bitmap rendering is experimental and subject to change. Consumers must opt in explicitly
 * to acknowledge the unstable API before using these declarations.
 */
@RequiresOptIn(
    message = "Hardware bitmap rendering is experimental and subject to change.",
    level = RequiresOptIn.Level.ERROR
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY
)
annotation class ExperimentalHardwareBitmapRendering

/**
 * An entry point for Rive to render to a hardware accelerated [Canvas] using hardware bitmaps.
 *
 * ⚠️ This class must be [closed][close] when you no longer need it to free its resources. Call this
 * only from the main thread.
 *
 * The session manages an advance and render loop after calling [beginPlaying]. While this render
 * loop will produce bitmaps, it is the caller's responsibility to present them on a canvas
 * using [draw]. Collect [frameAvailable] to know when new frames are available after rendering.
 * Use [semantics] to make that loop drain semantic updates after each advance. Observe the
 * resulting tree through the supplied [stateMachine]'s [StateMachine.semanticTree].
 * The session does not install an accessibility node provider or merge Rive nodes into a
 * client-owned provider. The Canvas host is responsible for mapping the tree into its own
 * accessibility hierarchy and for enforcing any modal behavior outside the Rive subtree.
 *
 * Callers must pass touch events to the session with [onTouchEvent] to apply them to the state
 * machine. Coordinates of the events are expected to be in the same space as the destination canvas
 * of [draw], and will be mapped into the render region.
 *
 * To support keyboard focus, set [focus] and apply [focusability] to the host view with
 * [RiveFocusability.applyTo] whenever it changes. Forward the host's [View.onFocusChanged] calls to
 * [onFocusChanged], and its key events to [onKeyEvent] before handling them. `Tab`, `Shift+Tab`,
 * and the arrow keys then move focus between the focusable elements inside the Rive instance, and
 * move Android input focus to the surrounding UI when navigation leaves the instance. Other keys
 * reach the focused element. The session never changes view properties itself. The host is also
 * responsible for the following:
 * - If the host view already holds focus when the session is attached, report it once with
 *   `onFocusChanged(view, true)`. Without a direction, focus doesn't enter the instance.
 * - To let a tap give the host view focus, call [View.requestFocus] on `ACTION_DOWN`. It only
 *   succeeds when [focusability] allows focus in touch mode.
 * - Stop forwarding once the session is closed. Closing makes the host view lose focus, and that
 *   change must not reach the closed session.
 *
 * A host view with focus support looks like this, with drawing and region updates omitted:
 * ```kotlin
 * class RiveHostView(context: Context) : View(context) {
 *     private var session: RiveCanvasSession? = null
 *
 *     private val openSession: RiveCanvasSession?
 *         get() = session?.takeUnless { it.closed }
 *
 *     fun attach(newSession: RiveCanvasSession) {
 *         session = newSession
 *         if (isFocused) newSession.onFocusChanged(this, true)
 *     }
 *
 *     override fun onFocusChanged(gainFocus: Boolean, direction: Int, previous: Rect?) {
 *         super.onFocusChanged(gainFocus, direction, previous)
 *         openSession?.onFocusChanged(this, gainFocus, direction)
 *     }
 *
 *     override fun dispatchKeyEvent(event: KeyEvent): Boolean =
 *         openSession?.onKeyEvent(event) == true || super.dispatchKeyEvent(event)
 *
 *     override fun onTouchEvent(event: MotionEvent): Boolean {
 *         val current = openSession ?: return false
 *         if (event.actionMasked == MotionEvent.ACTION_DOWN) requestFocus()
 *         return current.onTouchEvent(event)
 *     }
 * }
 *
 * // On the main thread, while the session is attached:
 * lifecycleScope.launch { session.focusability.collect { it.applyTo(hostView) } }
 * ```
 *
 * All instance methods are expected to be called on Android's main thread. Calling instance methods
 * after [close] throws [RiveResourceClosedException] (except repeated [close], which remains
 * idempotent).
 *
 * Call [setRegion] with the destination rectangle where frames should be presented. The render
 * buffer dimensions are derived from this region's width and height.
 *
 * The main [viewModelInstance] and [globalViewModelInstances] are bound eagerly during
 * initialization. Omitted instances are created from their authored defaults and are not exposed
 * to the caller; create and supply explicit instances when their properties must be read or
 * changed from application code. The configuration is fixed for the lifetime of the session;
 * create a new session to use different bindings.
 *
 * A [stateMachine] should not be shared by multiple active sessions. Each session operates on the
 * same mutable native state machine: advancing it in either session affects both, and binding a
 * different view model instance in one session replaces the binding observed by the other. Use a
 * separately instantiated artboard and state machine for each concurrently active session when
 * their playback or data-binding state must be independent.
 *
 * This session is backed by a [HardwareRenderBuffer]. It owns that buffer's lifecycle and frame
 * loop, but not the supplied Rive resources. These must be created and closed by the caller, and
 * must outlive this session. The session verifies that the supplied resources are open and have
 * compatible ownership and ancestry, but cannot otherwise verify their native initialization.
 *
 * The caller manages the supplied [riveWorker]'s lifetime and can share it across multiple sessions.
 *
 * @param context Android context used to observe platform accessibility state when [semantics] is
 *    [RiveSemanticsMode.Automatic]. The session retains only the application context. Requiring it
 *    explicitly keeps automatic behavior synchronized without relying on process-global state.
 * @param riveWorker The Rive worker that holds the resources to render.
 * @param artboard The artboard to render. Must be from the supplied [riveWorker].
 * @param stateMachine The state machine to advance and render. Must be from the supplied
 *    [artboard] and should not be used by another active rendering session.
 * @param viewModelInstance The optional main view model instance to bind to the state machine. A
 *    null value creates a main instance from its authored default, when one is available. It must
 *    be from the supplied [riveWorker]. An instance from another file is supported only when the
 *    state machine uses relative data-binding paths authored in the Rive editor. Cross-file binding
 *    with absolute paths is unsupported.
 * @param fit The [Fit] to use when rendering. This controls how the artboard is scaled to fit the
 *    target surface. Defaults to [RenderingDefaults.defaultFit].
 * @param clearColor The color used to clear the draw region before drawing each frame. Defaults to
 *    [RenderingDefaults.CLEAR_COLOR].
 * @param semantics Controls whether Rive-authored semantics are produced. Defaults to
 *    [RiveSemanticsMode.Off]. Automatic mode follows Android's accessibility-enabled state.
 *    Enabling semantics requires opting into [ExperimentalRiveSemantics].
 * @param focus Controls whether Rive can receive Android input focus. Defaults to
 *    [RiveFocusMode.Off]. Enabling focus support requires opting into [ExperimentalRiveFocus].
 * @param globalViewModelInstances Explicit global view model instances keyed by global view model
 *    name. Omitted names create instances from their authored defaults. Implicit instances are not
 *    exposed. The map is snapshotted during construction, and every instance must be from the
 *    supplied [riveWorker]. An instance from another file is supported only when the state machine
 *    uses relative data-binding paths authored in the Rive editor. Cross-file binding with absolute
 *    paths is unsupported. Invalid global names and native binding failures are reported
 *    asynchronously through command queue logging.
 * @param initializationToken Internal token that distinguishes the shared primary constructor from
 *    its stable and experimental public overloads.
 * @throws RiveResourceClosedException If the Rive worker has been disposed or a supplied Rive
 *    resource has been closed.
 * @throws RiveIncompatibleResourceException If the supplied resources do not have compatible
 *    ownership or ancestry.
 * @throws IllegalStateException If hardware rendering is unsupported.
 */
@ExperimentalHardwareBitmapRendering
@RequiresApi(Build.VERSION_CODES.Q)
class RiveCanvasSession private constructor(
    context: Context,
    private val riveWorker: RiveWorker,
    private val artboard: Artboard,
    private val stateMachine: StateMachine,
    private val viewModelInstance: ViewModelInstance?,
    private val fit: Fit,
    @param:ColorInt private val clearColor: Int,
    semantics: RiveSemanticsMode,
    focus: RiveFocusMode,
    globalViewModelInstances: Map<String, ViewModelInstance>,
    @Suppress("UNUSED_PARAMETER") initializationToken: Unit,
) : CheckableAutoCloseable {
    /**
     * Creates a canvas session using authored defaults for every global view model.
     *
     * @param context Android context used to observe platform accessibility state.
     * @param riveWorker The Rive worker that owns the supplied resources.
     * @param artboard The artboard to render.
     * @param stateMachine The state machine to advance and render.
     * @param viewModelInstance The optional main view model instance to bind.
     * @param fit The fit used when rendering.
     * @param clearColor The color used to clear the draw region before each frame.
     * @param semantics Controls whether Rive-authored semantics are produced.
     * @param focus Controls whether Rive can receive Android input focus.
     * @throws RiveResourceClosedException If the worker or a supplied resource has been closed.
     * @throws RiveIncompatibleResourceException If the resources have incompatible ownership or
     *    ancestry.
     * @throws IllegalStateException If hardware rendering is unsupported.
     */
    @MainThread
    @Throws(
        RiveResourceClosedException::class,
        RiveIncompatibleResourceException::class,
        IllegalStateException::class,
    )
    constructor(
        context: Context,
        riveWorker: RiveWorker,
        artboard: Artboard,
        stateMachine: StateMachine,
        viewModelInstance: ViewModelInstance? = null,
        fit: Fit = RenderingDefaults.defaultFit(),
        @ColorInt clearColor: Int = RenderingDefaults.CLEAR_COLOR,
        semantics: RiveSemanticsMode = RiveSemanticsMode.Off,
        focus: RiveFocusMode = RiveFocusMode.Off,
    ) : this(
        context = context,
        riveWorker = riveWorker,
        artboard = artboard,
        stateMachine = stateMachine,
        viewModelInstance = viewModelInstance,
        fit = fit,
        clearColor = clearColor,
        semantics = semantics,
        focus = focus,
        globalViewModelInstances = emptyMap(),
        initializationToken = Unit,
    )

    /**
     * Creates a canvas session with explicit global view model bindings.
     *
     * @param context Android context used to observe platform accessibility state.
     * @param riveWorker The Rive worker that owns the supplied resources.
     * @param artboard The artboard to render.
     * @param stateMachine The state machine to advance and render.
     * @param viewModelInstance The optional main view model instance to bind.
     * @param fit The fit used when rendering.
     * @param clearColor The color used to clear the draw region before each frame.
     * @param semantics Controls whether Rive-authored semantics are produced.
     * @param focus Controls whether Rive can receive Android input focus.
     * @param globalViewModelInstances Explicit global view model instances keyed by global view
     *    model name.
     * @throws RiveResourceClosedException If the worker or a supplied resource has been closed.
     * @throws RiveIncompatibleResourceException If the resources have incompatible ownership or
     *    ancestry.
     * @throws IllegalStateException If hardware rendering is unsupported.
     */
    @ExperimentalRiveGlobalViewModels
    @MainThread
    @Throws(
        RiveResourceClosedException::class,
        RiveIncompatibleResourceException::class,
        IllegalStateException::class,
    )
    constructor(
        context: Context,
        riveWorker: RiveWorker,
        artboard: Artboard,
        stateMachine: StateMachine,
        viewModelInstance: ViewModelInstance? = null,
        fit: Fit = RenderingDefaults.defaultFit(),
        @ColorInt clearColor: Int = RenderingDefaults.CLEAR_COLOR,
        semantics: RiveSemanticsMode = RiveSemanticsMode.Off,
        focus: RiveFocusMode = RiveFocusMode.Off,
        globalViewModelInstances: Map<String, ViewModelInstance>,
    ) : this(
        context = context,
        riveWorker = riveWorker,
        artboard = artboard,
        stateMachine = stateMachine,
        viewModelInstance = viewModelInstance,
        fit = fit,
        clearColor = clearColor,
        semantics = semantics,
        focus = focus,
        globalViewModelInstances = globalViewModelInstances,
        initializationToken = Unit,
    )

    companion object {
        private const val TAG = "Rive/CanvasSession"
        private val nextTraceKey = AtomicInteger()

        /**
         * @return true if the current device supports hardware bitmaps, which are required for
         *    RiveCanvasSession.
         */
        @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.Q)
        fun isSupported(): Boolean = HardwareRenderBuffer.isSupported()
    }

    private val globalViewModelInstancesSnapshot = globalViewModelInstances.toMap()
    private val boundViewModelInstances = buildList {
        viewModelInstance?.let(::add)
        addAll(globalViewModelInstancesSnapshot.values)
    }.distinctBy(ViewModelInstance::instanceHandle)

    init {
        riveWorker.checkOpen()
        artboard.checkOpen()
        stateMachine.checkOpen()
        viewModelInstance?.checkOpen()
        globalViewModelInstancesSnapshot.values.forEach(ViewModelInstance::checkOpen)
        artboard.requireOwnedBy(riveWorker)
        stateMachine.requireFromArtboard(artboard)
        viewModelInstance?.requireOwnedBy(riveWorker)
        globalViewModelInstancesSnapshot.values.forEach { instance ->
            instance.requireOwnedBy(riveWorker)
        }
        check(isSupported()) {
            "RiveCanvasSession requires API 29+ hardware bitmap support"
        }
        RiveLog.d(TAG) {
            "Creating RiveCanvasSession with artboard '${artboard.name}'" +
                " and state machine '${stateMachine.name}'"
        }
    }

    /** Cached paint used to clear the canvas before drawing each frame. */
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = clearColor
    }

    /**
     * Memoized pointer functions to avoid allocating lambdas during pointer event handling. Moves
     * and exits have no button.
     */
    private val pointerDownFn: PointerFn = riveWorker::pointerDown
    private val pointerMoveFn: PointerFn = { stateMachineHandle, fit, width, height, id, x, y, _ ->
        riveWorker.pointerMove(stateMachineHandle, fit, width, height, id, x, y)
    }
    private val pointerUpFn: PointerFn = riveWorker::pointerUp
    private val pointerExitFn: PointerFn = { stateMachineHandle, fit, width, height, id, x, y, _ ->
        riveWorker.pointerExit(stateMachineHandle, fit, width, height, id, x, y)
    }

    /** Buttons each pressed pointer releases. */
    private val heldButtons = HeldPointerButtons()

    /**
     * Pairs the start and end of this session's settled wait in the trace, even when another
     * session is waiting under the same trace name. Successive waits reuse the key.
     */
    private val traceKey = nextTraceKey.getAndIncrement()

    /** Completed when [close] is called, used to stop [beginPlaying]. */
    private val closeSignal = CompletableDeferred<Unit>()
    private val closer = CloseOnce("RiveCanvasSession") {
        try {
            try {
                // Clears Rive focus, so no focus ring outlives the session.
                focusController.close()
            } finally {
                semanticsModeController.close()
                if (semanticsEnabled) {
                    stateMachine.clearSemanticFocusForLifecycleCleanup()
                }
            }
        } finally {
            // Session-owned rendering resources must be released even if the caller closed a
            // supplied Rive resource before closing this session.
            closeSignal.complete(Unit)
            renderBufferState.value = null
            renderBuffer.also { renderBuffer = null }?.close()
            latestBitmap = null
            renderRegion.setEmpty()
            isPlaying = false
        }
    }

    /**
     * Stops playback, clears any Rive focus and authored semantic focus, and releases session
     * resources. [focusability] becomes [RiveFocusability.None], so a host that applies it gives
     * up Android input focus. That focus change arrives after the session is closed, so the host
     * must not forward it.
     *
     * Focus cleanup is best effort if the supplied state machine or its Rive worker was closed
     * first. Repeated calls are safe and perform no additional work.
     *
     * @throws IllegalStateException If semantics or focus were enabled but the state machine is no
     *    longer registered with its worker.
     */
    @MainThread
    @Throws(IllegalStateException::class)
    override fun close() = closer.close()

    /** Whether this canvas session has been closed. */
    override val closed: Boolean
        get() = closer.closed

    /**
     * The underlying render buffer used to render frames. This is recreated when the render region
     * dimensions change. Always set to hardware mode.
     */
    private var renderBuffer: HardwareRenderBuffer? = null
    private val renderBufferState = MutableStateFlow<HardwareRenderBuffer?>(null)

    /**
     * Most recently published frame from [renderBuffer], cached for synchronous [draw] calls. This
     * is intentionally retained so draw can present the last known frame when no newer frame has
     * arrived yet.
     */
    private var latestBitmap: Bitmap? = null

    private val _frameAvailable = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Emits whenever a newly published render frame becomes visible to this session.
     *
     * Hosts should collect this to invalidate their drawing target, then call [draw].
     */
    val frameAvailable: SharedFlow<Unit> = _frameAvailable

    /** Render region in the destination canvas. Updated via [setRegion]. */
    private val renderRegion = Rect()

    /**
     * Whether the advance and render loop is currently running. Used to prevent concurrent loops
     * from multiple beginPlaying calls.
     */
    private var isPlaying = false

    /** Whether session-managed advances should be followed by a semantic diff drain. */
    private var semanticsEnabled = false

    init {
        stateMachine.bindViewModels(viewModelInstance, globalViewModelInstancesSnapshot)
    }

    private val semanticsModeController = RiveSemanticsModeController(
        initialMode = semantics,
        provider = AndroidAccessibilityStateProvider(context.applicationContext),
        onEnabledChanged = ::setSemanticsEnabled,
    )

    /**
     * Controls whether this session produces and drains Rive-authored semantics.
     *
     * [RiveSemanticsMode.Automatic] follows Android accessibility state through the [Context]
     * supplied to the constructor. Disabling stops session-managed drains and clears authored
     * semantic focus. Rive core does not currently disable semantic tracking after it has first
     * been enabled. While enabled, every session-managed advance is followed by a drain using the
     * current render-buffer dimensions. Observe applied changes through [StateMachine.semanticTree]
     * on the supplied state machine.
     *
     * Published bounds are physical pixels local to the render region. A host exposing those
     * bounds in a larger view must add the render region's left and top offset. A valid render
     * region is required before [beginPlaying] can advance or drain.
     *
     * @throws RiveResourceClosedException If this session, state machine, or Rive worker has been
     *    closed.
     * @throws IllegalStateException If disabling attempts to clear a state machine that is no
     *    longer registered with its worker.
     */
    @ExperimentalRiveSemantics
    @set:MainThread
    var semantics: RiveSemanticsMode
        get() = semanticsModeController.mode

        @Throws(RiveResourceClosedException::class, IllegalStateException::class)
        set(value) {
            closer.checkOpen()
            semanticsModeController.mode = value
        }

    /** Updates session behavior after the configured semantics mode resolves. */
    private fun setSemanticsEnabled(enabled: Boolean) {
        if (semanticsEnabled == enabled) {
            return
        }
        if (enabled) {
            stateMachine.enableSemantics()
        } else {
            stateMachine.clearSemanticFocusForLifecycleCleanup()
        }
        semanticsEnabled = enabled
    }

    private val focusController = RiveCanvasFocusController(
        initialMode = focus,
        stateMachine = stateMachine,
        hasFocusNodes = riveWorker.reportedHasFocusNodes(stateMachine.stateMachineHandle),
    )

    /**
     * Whether and when the host view can receive Android input focus. Apply both of its properties
     * to the host view whenever it changes.
     *
     * This is [RiveFocusability.None] while [focus] is [RiveFocusMode.Off] or the Rive instance has
     * no focusable content. Until the session first checks the instance, it is treated as having
     * focusable content. Otherwise [RiveFocusMode.On] gives [RiveFocusability.KeyboardAndTouch] and
     * [RiveFocusMode.Automatic] gives [RiveFocusability.Keyboard].
     */
    @ExperimentalRiveFocus
    val focusability: StateFlow<RiveFocusability> = focusController.focusability

    /**
     * Controls whether Rive can receive Android input focus.
     *
     * While not [RiveFocusMode.Off], the render loop refreshes [StateMachine.focusState] and
     * [focusability] after each advance. Setting the current mode does nothing.
     *
     * @throws RiveResourceClosedException If this session has been closed, or if focus is turned on
     *    after the state machine has been closed.
     * @throws IllegalStateException If the state machine is no longer registered with its worker.
     */
    @ExperimentalRiveFocus
    @set:MainThread
    var focus: RiveFocusMode
        get() = focusController.mode

        @Throws(RiveResourceClosedException::class, IllegalStateException::class)
        set(value) {
            closer.checkOpen()
            focusController.mode = value
        }

    /**
     * Update the target draw region for rendering. This should be called at least once to
     * initialize the session, and whenever the region changes.
     *
     * If the region's width or height changed, the underlying hardware render buffer is recreated.
     * This is an expensive operation and should only be done when necessary.
     *
     * A region with width or height of 0 is treated as a "not renderable" state: the current render
     * buffer is released and subsequent frames are skipped until a non-zero region is set.
     *
     * For [Fit.Layout], size changes also update artboard sizing immediately. To observe the new
     * sizing in rendered output, either [beginPlaying] must be actively running, or the caller
     * must advance the supplied [stateMachine] manually (e.g. [StateMachine.advance] with 0 delta)
     * before drawing.
     *
     * If only the region position changed, drawing and pointer mapping update without recreation.
     *
     * @throws RiveResourceClosedException If this session or a supplied Rive resource has been
     *    closed, or if the owning Rive worker has been disposed.
     * @throws IllegalStateException If the state machine is no longer registered with its worker.
     * @throws IllegalArgumentException If the region has negative width or height.
     * @throws RiveRenderException If a replacement hardware render surface cannot be created.
     */
    @MainThread
    @Throws(
        RiveResourceClosedException::class,
        IllegalStateException::class,
        IllegalArgumentException::class,
        RiveRenderException::class
    )
    fun setRegion(region: Rect) {
        closer.checkOpen()
        require(region.width() >= 0 && region.height() >= 0) {
            "Region must have non-negative dimensions: $region"
        }
        val width = region.width()
        val height = region.height()
        if (width == 0 || height == 0) {
            if (renderRegion == region && renderBuffer == null && latestBitmap == null) {
                return
            }
            RiveLog.v(TAG) {
                "Render region has a 0 dimension: $region; clearing render state"
            }
            renderRegion.set(region)
            renderBufferState.value = null
            renderBuffer.also { renderBuffer = null }?.close()
            latestBitmap = null
            stateMachine.unsettle()
            return
        }
        if (renderRegion == region) {
            return
        }

        val dimensionsChanged =
            renderRegion.width() != width || renderRegion.height() != height
        if (dimensionsChanged) {
            RiveLog.i(TAG) {
                "Updating render region to $region; recreating render buffer and unsettling state machine"
            }
        }
        val oldBuffer = renderBuffer
        val newBuffer = if (dimensionsChanged) {
            HardwareRenderBuffer(width, height, riveWorker)
        } else {
            oldBuffer
        }
        renderBuffer = newBuffer
        renderBufferState.value = newBuffer
        renderRegion.set(region)
        if (dimensionsChanged) {
            if (fit is Fit.Layout) {
                traceSection("Rive/Layout/ResizeArtboard") {
                    newBuffer?.let { activeBuffer ->
                        artboard.resizeArtboard(activeBuffer.surface, fit.scaleFactor)
                    }
                }
            }
            // Unsettle the state machine so that the next frame will advance and render with the
            // new sizing.
            stateMachine.unsettle()
            latestBitmap = null
        }

        if (oldBuffer != null && oldBuffer !== newBuffer) {
            oldBuffer.close()
        }
    }

    /**
     * Runs the advance and render loop while [lifecycle] is RESUMED.
     *
     * The caller is expected to launch this from their own coroutine scope. It blocks the calling
     * coroutine with a ticker loop, so it should typically be launched in a separate scope from the
     * caller's main work.
     *
     * Set any view model instance values needed for the first frame before calling this function,
     * either before launching the playback coroutine or inside it before this call. When the
     * lifecycle is already RESUMED, playback can submit its first frame before the coroutine's
     * launch call returns, so values set after launching may miss the first frame.
     *
     * If the session is closed while this is running, the loop will exit, the function will return,
     * and the session will stop advancing and rendering frames.
     *
     * The loop also stops advancing and rendering while the worker's
     * [renderContextStatus][app.rive.core.CommandQueue.renderContextStatus] is not
     * [RenderContextStatus.Ready], for example after the render context is lost.
     *
     * Ensure [setRegion] has been called with a valid region before calling this. Without a valid
     * region, the state machine will not be advanced and no frames will be rendered.
     *
     * @param lifecycle The lifecycle controlling playback.
     * @param ticker Supplies frame times after one immediate, zero-delta frame per RESUMED pass.
     *    The immediate frame does not invoke this ticker.
     * @throws RiveResourceClosedException If this session or a Rive resource used while rendering
     *    has been closed, or if the owning Rive worker has been disposed.
     * @throws IllegalStateException If this session is already playing or the state machine is no
     *    longer registered with its worker.
     * @throws RiveRenderException If hardware first-frame publication times out or image
     *    acquisition fails.
     * @throws CancellationException If the coroutine is cancelled while playing.
     */
    @MainThread
    @Throws(
        RiveResourceClosedException::class,
        IllegalStateException::class,
        RiveRenderException::class,
        CancellationException::class
    )
    suspend fun beginPlaying(lifecycle: Lifecycle, ticker: FrameTicker = ChoreographerFrameTicker) {
        closer.checkOpen()
        check(!isPlaying) {
            "beginPlaying() is already running for this RiveCanvasSession"
        }
        isPlaying = true
        stateMachine.unsettle()

        try {
            /* Host for a number of jobs:
             * - viewModelDirtyCollectors: Observe the bound view model instances' dirty flows
             * - frameAvailableCollector: Updates latest session bitmap from buffer publications
             * - renderLoop: Runs the advance and render loop while lifecycle is RESUMED
             * - closeWatcher: Cancel the render loop when the session is closed
             */
            coroutineScope {
                // Observe every explicitly bound instance so either main or global data changes
                // can wake a state machine that previously settled.
                val viewModelDirtyCollectors = boundViewModelInstances.map { instance ->
                    launch {
                        instance.dirtyFlow.collect {
                            RiveLog.v(TAG) {
                                "View model instance ${instance.instanceHandle} dirty, " +
                                    "unsettling ${stateMachine.stateMachineHandle}"
                            }
                            stateMachine.unsettle()
                        }
                    }
                }

                val frameAvailableCollector = launch {
                    renderBufferState
                        .collectLatest { activeBuffer ->
                            activeBuffer ?: return@collectLatest
                            // A frame may have arrived while playback was stopped. Subscribe
                            // before reading it so publication cannot race past the collector.
                            // An unchanged draw will not publish a replacement frame.
                            activeBuffer.frameAvailable.onSubscription { emit(Unit) }.collect {
                                traceSection("$TAG/PublishLatestBitmap") {
                                    /* Hardware publication is async, so consume the latest buffer
                                     * snapshot when signaled rather than assuming render->read
                                     * synchrony. The buffer also emits frameAvailable when image
                                     * acquisition fails. consumeLatestBitmap then throws
                                     * RiveRenderException, which ends beginPlaying. */
                                    val bitmap = traceSection("$TAG/ToBitmap") {
                                        activeBuffer.consumeLatestBitmap()
                                    }
                                    if (bitmap != null && latestBitmap !== bitmap) {
                                        latestBitmap = bitmap
                                        _frameAvailable.tryEmit(Unit)
                                    }
                                }
                            }
                        }
                }

                // Advance and render loop that runs every frame while the lifecycle is RESUMED.
                val renderLoop = launch {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        RiveLog.d(TAG) {
                            "Starting drawing with ${artboard.artboardHandle} and " +
                                "${stateMachine.stateMachineHandle}"
                        }
                        var lastFrameTimeNs = 0L
                        var loggedNoBuffer = false
                        val loopTicker = ticker.withImmediateFirstFrame()

                        while (isActive && !closer.closed) {
                            if (riveWorker.renderContextStatus.value != RenderContextStatus.Ready) {
                                // Rive cannot render without a render context, so wait here
                                // instead of attempting frames.
                                traceSection("Rive/Frame/RenderContextSuspend") {
                                    riveWorker.renderContextStatus.first { status ->
                                        status == RenderContextStatus.Ready
                                    }
                                }
                                lastFrameTimeNs = 0L
                                continue
                            }
                            val awaitingFirstFrame = renderBuffer?.isAwaitingFirstFrame == true
                            // Keep frame ticking while awaiting the first frame so
                            // checkFrameProduction() still catches timeouts.
                            if (stateMachine.settled.value && !awaitingFirstFrame) {
                                traceAsyncSection("Rive/Frame/SettledSuspend", traceKey) {
                                    // Wake during input dispatch so this frame can still be requested.
                                    stateMachine.settled.first { !it }
                                }
                                lastFrameTimeNs = 0L
                                continue
                            }
                            loopTicker.withFrame { frameTimeNs ->
                                if (closer.closed) {
                                    return@withFrame
                                }
                                // The render context can be lost while this loop waits for a
                                // frame. The check at the top of the loop then suspends it.
                                if (riveWorker.renderContextStatus.value !=
                                    RenderContextStatus.Ready
                                ) {
                                    return@withFrame
                                }

                                val deltaNs = if (lastFrameTimeNs == 0L) {
                                    0L
                                } else {
                                    frameTimeNs - lastFrameTimeNs
                                }
                                lastFrameTimeNs = frameTimeNs

                                traceSection("Rive/Frame") {
                                    val activeBuffer = renderBuffer
                                    if (activeBuffer == null) {
                                        if (!loggedNoBuffer) {
                                            RiveLog.w(TAG) {
                                                "No render buffer available; call setRegion(...) " +
                                                    "with a valid size before beginPlaying."
                                            }
                                            loggedNoBuffer = true
                                        }
                                        traceSection("Rive/Frame/NoBuffer") { Unit }
                                        return@traceSection
                                    }
                                    loggedNoBuffer = false

                                    if (!stateMachine.settled.value) {
                                        traceSection("Rive/Frame/Advance") {
                                            stateMachine.advance(deltaNs.nanoseconds)
                                        }
                                        // After advancing, so the poll sees the focus it changed.
                                        focusController.onAdvanced()
                                        if (semanticsEnabled) {
                                            traceSection("Rive/Frame/DrainSemantics") {
                                                stateMachine.drainSemanticsDiff(
                                                    fit = fit,
                                                    surfaceWidth = activeBuffer.width.toFloat(),
                                                    surfaceHeight = activeBuffer.height.toFloat(),
                                                )
                                            }
                                        }
                                        traceSection("Rive/Frame/Draw") {
                                            // Dispatch an async render to the active buffer.
                                            activeBuffer.render(
                                                artboard = artboard,
                                                stateMachine = stateMachine,
                                                fit = fit,
                                                clearColor = clearColor
                                            )
                                        }
                                    }
                                    // render() also runs this check, but this loop skips
                                    // render() while the state machine is settled.
                                    activeBuffer.checkFrameProduction()
                                }
                            }
                        }

                        RiveLog.d(TAG) {
                            "Ending drawing with ${artboard.artboardHandle} and " +
                                "${stateMachine.stateMachineHandle}"
                        }
                    }
                }

                // If close is called, cancel the render loop, triggering the below join
                val closeWatcher = launch {
                    closeSignal.await()
                    renderLoop.cancel()
                }

                /* Suspend the outer coroutineScope on the render loop. Joins when:
                 * - The lifecycle is DESTROYED
                 * - close() cancels the job
                 * - The parent scope's job is canceled
                 * - An exception is thrown in the render loop
                 */
                try {
                    renderLoop.join()
                } finally {
                    closeWatcher.cancelAndJoin()
                    frameAvailableCollector.cancelAndJoin()
                    viewModelDirtyCollectors.forEach { collector ->
                        collector.cancelAndJoin()
                    }
                }
            }
        } finally {
            isPlaying = false
        }
    }

    /**
     * Draws the latest rendered bitmap into the configured draw region of the canvas, if available.
     *
     * If no frame is available yet, only the draw-region clear color is painted.
     *
     * ⚠️ The supplied canvas must be hardware accelerated.
     *
     * @throws RiveResourceClosedException If this session has been closed.
     * @throws IllegalArgumentException If the destination canvas is not hardware-accelerated.
     */
    @MainThread
    @Throws(RiveResourceClosedException::class, IllegalArgumentException::class)
    fun draw(canvas: Canvas) {
        closer.checkOpen()
        require(canvas.isHardwareAccelerated) {
            "RiveCanvasSession requires a hardware-accelerated canvas to draw hardware bitmaps"
        }

        if (renderRegion.isEmpty) {
            return
        }

        canvas.drawRect(renderRegion, clearPaint)
        if (latestBitmap == null) {
            return
        }

        traceSection("Rive/Frame/Present/DrawBitmap") {
            latestBitmap?.let { bitmap ->
                canvas.drawBitmap(bitmap, null, renderRegion, null)
            }
        }
    }

    /**
     * Forwards touch events to the state machine pointer APIs.
     *
     * Coordinates are interpreted in the same canvas space as [draw], then mapped into the
     * configured draw region set with [setRegion] before forwarding to Rive.
     *
     * Android reports mouse clicks as touch events, and the session passes on the mouse button of
     * each press. A right or middle click reaches the state machine only where one of its listeners
     * responds to that button. Touchscreen, stylus, and eraser presses are
     * [RivePointerButton.Primary]. Rive reads the buttons when the first one is pressed and
     * releases them when the last one is released, so a button pressed while another is held isn't
     * reported. The session doesn't forward mouse hover, so a mouse that moves with no button held
     * doesn't reach pointer enter, exit, or move listeners.
     *
     * @return true when this session handled the event type.
     * @throws RiveResourceClosedException If this session has been closed or the owning Rive worker
     *    has been disposed.
     */
    @MainThread
    @Throws(RiveResourceClosedException::class)
    fun onTouchEvent(event: MotionEvent): Boolean {
        closer.checkOpen()

        if (renderRegion.isEmpty) {
            // Nothing is dispatched, but a press still replaces its pointer's held buttons, so its
            // release after the region comes back can't send the up of an earlier right or middle
            // press.
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                val index = event.actionIndex
                heldButtons.pressUndelivered(
                    event.getPointerId(index),
                    RivePointerButton.fromMotionEvent(event.getToolType(index), event.buttonState)
                )
            }
            return false
        }

        val surfaceWidth = renderRegion.width().toFloat()
        val surfaceHeight = renderRegion.height().toFloat()

        fun containsInRegion(x: Float, y: Float): Boolean =
            x >= renderRegion.left && x < renderRegion.right &&
                y >= renderRegion.top && y < renderRegion.bottom

        fun dispatchPointer(
            index: Int,
            pointerFn: PointerFn,
            button: RivePointerButton = RivePointerButton.Primary,
        ) {
            val xInRegion = event.getX(index) - renderRegion.left
            val yInRegion = event.getY(index) - renderRegion.top
            val pointerId = event.getPointerId(index)
            pointerFn(
                stateMachine.stateMachineHandle,
                fit,
                surfaceWidth,
                surfaceHeight,
                pointerId,
                xInRegion,
                yInRegion,
                button
            )
        }

        val handled = traceSection("Rive/PointerInput") {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN,
                -> {
                    val index = event.actionIndex
                    val pointerId = event.getPointerId(index)
                    val buttons = RivePointerButton.fromMotionEvent(
                        event.getToolType(index),
                        event.buttonState
                    )
                    if (!containsInRegion(event.getX(index), event.getY(index))) {
                        heldButtons.pressUndelivered(pointerId, buttons)
                        return@traceSection false
                    }
                    heldButtons.press(pointerId, buttons)
                    repeat(buttons.size) { buttonIndex ->
                        dispatchPointer(index, pointerDownFn, buttons[buttonIndex])
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    repeat(event.pointerCount) { index ->
                        val pointerFn =
                            if (containsInRegion(event.getX(index), event.getY(index))) {
                                pointerMoveFn
                            } else {
                                pointerExitFn
                            }
                        dispatchPointer(index, pointerFn)
                    }
                    true
                }

                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_POINTER_UP,
                -> {
                    val index = event.actionIndex
                    // A pointer whose press the session didn't see releases as primary.
                    val releasedButtons = heldButtons.release(event.getPointerId(index))
                    repeat(releasedButtons.size) { buttonIndex ->
                        dispatchPointer(index, pointerUpFn, releasedButtons[buttonIndex])
                    }
                    dispatchPointer(index, pointerExitFn)
                    true
                }

                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_OUTSIDE,
                -> {
                    // Both send exits and no ups. Rive keeps a delivered right or middle press
                    // through an exit, and ACTION_OUTSIDE doesn't end the gesture, so only
                    // ACTION_CANCEL forgets held buttons.
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        heldButtons.forgetAll()
                    }
                    repeat(event.pointerCount) { index ->
                        dispatchPointer(index, pointerExitFn)
                    }
                    true
                }

                else -> false
            }
        }

        if (handled) {
            stateMachine.unsettle()
        }

        return handled
    }

    /**
     * Forwards a change in the host view's Android input focus.
     *
     * Call from the host's [View.onFocusChanged]. When focus arrives by `Tab`, `Right`, or `Down`,
     * Rive focus enters the instance at its first focusable element, and by `Shift+Tab`, `Left`, or
     * `Up` at its last, unless an element inside already holds focus. Losing focus clears Rive
     * focus, which also runs any blur behavior authored in the file.
     *
     * Android is in touch mode after the user touches the screen, and leaves it when they press a
     * key. Outside touch mode, focus that arrives by an arrow key enters the instance, and so does
     * a call to [View.requestFocus], which reports `FOCUS_DOWN`. In touch mode neither enters, so a
     * tap doesn't enter.
     *
     * @param host The view that gained or lost focus. The session keeps a reference while the view
     *    holds focus, to move Android input focus to the surrounding UI when navigation leaves the
     *    instance.
     * @param gainFocus Whether the host gained focus.
     * @param direction The direction focus moved in, as passed to [View.onFocusChanged]. Omit it to
     *    report focus the host view already held when the session was attached; focus then doesn't
     *    enter the instance.
     * @throws RiveResourceClosedException If this session has been closed.
     * @throws IllegalStateException If the state machine is no longer registered with its worker.
     * @see View.isInTouchMode
     */
    @ExperimentalRiveFocus
    @MainThread
    @Throws(RiveResourceClosedException::class, IllegalStateException::class)
    fun onFocusChanged(host: View, gainFocus: Boolean, direction: Int? = null) {
        closer.checkOpen()
        focusController.onFocusChanged(host, gainFocus, direction)
    }

    /**
     * Forwards a key event to the Rive instance.
     *
     * Call from the host's [View.dispatchKeyEvent] before handling the event itself. The session
     * decides right away whether to consume the key, before Rive has answered:
     * - `Tab` and `Shift+Tab` are consumed, and so are arrow keys without modifiers while an
     *   element inside the instance holds focus. The focused element gets them first, and if it
     *   doesn't use them, focus moves. When focus moves past the edge of the instance, Android
     *   input focus moves to the next view in that direction, if there is one.
     * - Other keys reach the focused element, and are consumed only when it expects keyboard input,
     *   such as a text input or an element with key listeners.
     * - Shortcuts with Ctrl or Meta reach the focused element but are never consumed, so the app's
     *   own shortcuts keep working. Both the element and the app may act on the same shortcut.
     * - Keys pressed while focus is still moving are consumed, apart from shortcuts, and handled
     *   in order once focus settles. A new `Tab` or arrow press moves focus as usual. Other keys
     *   reach the focused element, or are dropped if no element inside the instance holds focus.
     * - A key release is consumed whenever its press was.
     *
     * While focus isn't moving and no element inside the instance holds focus, keys pass through,
     * except `Tab` and `Shift+Tab`, which enter the instance, even after Rive clears focus on its
     * own.
     *
     * @param event The key event the host received.
     * @return true when the session consumed the event, so the host must not handle it.
     * @throws RiveResourceClosedException If this session has been closed.
     */
    @ExperimentalRiveFocus
    @MainThread
    @Throws(RiveResourceClosedException::class)
    fun onKeyEvent(event: KeyEvent): Boolean {
        closer.checkOpen()
        return focusController.onKeyEvent(event)
    }
}

/**
 * Wraps a [FrameTicker] so its first frame runs immediately with frame time `0L` and later frames
 * come from the ticker, matching the first frame behavior of Compose `Rive()` (`app/rive/Rive.kt`).
 *
 * Frame time `0L` means no frame time: the render loop treats `lastFrameTimeNs == 0L` as having no
 * previous frame, so both this frame and the first ticker frame advance by zero and animation time
 * starts at the first ticker frame.
 *
 * @return A wrapper with its own first-frame state for one RESUMED pass.
 */
private fun FrameTicker.withImmediateFirstFrame(): FrameTicker {
    var drawn = false
    return FrameTicker { onFrame ->
        if (drawn) {
            withFrame(onFrame)
        } else {
            drawn = true
            onFrame(0L)
        }
    }
}
