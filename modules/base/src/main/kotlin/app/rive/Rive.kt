package app.rive

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Build
import android.view.InputDevice
import android.view.TextureView
import android.view.View
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputFilter
import androidx.compose.ui.input.pointer.PointerInputModifier
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.rive.RivePointerInputMode.Consume
import app.rive.RivePointerInputMode.PassThrough
import app.rive.core.RebuggerWrapper
import app.rive.core.RenderingDefaults
import app.rive.core.RiveSurface
import app.rive.core.RiveWorker
import app.rive.core.SurfaceTextureSurface
import app.rive.core.traceSection
import app.rive.semantics.rememberRiveSemanticsEnabled
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val GENERAL_TAG = "Rive/UI"
private const val STATE_MACHINE_TAG = "Rive/UI/SM"
private const val DRAW_TAG = "Rive/UI/Draw"

/** Function type for getting a Bitmap. */
typealias GetBitmapFun = () -> Bitmap

/**
 * Controls how a Rive composable participates in Compose pointer input dispatch.
 * - [Consume]: Rive handles pointer events and consumes them, preventing parent/ancestor gesture
 *   detectors (e.g., scroll) from also acting. This includes right and middle clicks that no state
 *   machine listener responds to.
 * - [Observe]: Rive handles pointer events but does not consume them. Parent/ancestor gesture
 *   detectors may also react.
 * - [PassThrough]: Rive handles pointer events and also shares them with any sibling composables
 *   positioned underneath it without consuming. Useful if your Rive file is an overlay with
 *   transparent sections that should allow pointer events through.
 */
enum class RivePointerInputMode {
    Consume,
    Observe,
    PassThrough,
}

/**
 * Validates the Rive resources supplied to [Rive] before composition creates default resources.
 *
 * @param file The file whose content will be rendered.
 * @param artboard An optional artboard that must have been created from [file].
 * @param stateMachine An optional state machine created from [artboard]. A state machine cannot be
 *    supplied without its originating artboard.
 * @param viewModelInstance An optional main view model instance owned by [file]'s worker.
 * @param globalViewModelInstances Explicit global view model instances keyed by global view model
 *    name. Every instance must be owned by [file]'s worker.
 * @throws RiveResourceClosedException If any supplied resource has been closed.
 * @throws RiveIncompatibleResourceException If [artboard], [stateMachine], [viewModelInstance], or
 *    an entry in [globalViewModelInstances] cannot be used together, or if [stateMachine] is
 *    supplied without [artboard].
 */
@Throws(RiveResourceClosedException::class, RiveIncompatibleResourceException::class)
internal fun validateRiveResourceArguments(
    file: RiveFile,
    artboard: Artboard?,
    stateMachine: StateMachine?,
    viewModelInstance: ViewModelInstance?,
    globalViewModelInstances: Map<String, ViewModelInstance>,
) {
    file.checkOpen()
    artboard?.checkOpen()
    stateMachine?.checkOpen()
    viewModelInstance?.checkOpen()
    globalViewModelInstances.values.forEach(ViewModelInstance::checkOpen)
    artboard?.requireFromFile(file)
    if (stateMachine != null) {
        if (artboard == null) {
            throw RiveIncompatibleResourceException(
                "StateMachine ${stateMachine.stateMachineHandle} requires its originating Artboard"
            )
        }
        stateMachine.requireFromArtboard(artboard)
    }
    // Cross-file VMIs are supported through relative paths authored in the editor. Because the
    // binding mode is not available here, worker ownership is the compatibility boundary;
    // unsupported absolute cross-file bindings cannot be rejected synchronously.
    viewModelInstance?.requireOwnedBy(file.riveWorker)
    globalViewModelInstances.values.forEach { instance ->
        instance.requireOwnedBy(file.riveWorker)
    }
}

/**
 * The main composable for rendering a Rive file's artboard and state machine.
 *
 * Internally, Rive uses a [TextureView] to create and manage a [android.view.Surface] for
 * rendering.
 *
 * The composable will advance the state machine and draw the artboard on every frame while the
 * [Lifecycle] is in the [Lifecycle.State.RESUMED] state. It will also handle pointer input events
 * to influence the state machine, such as pointer down, move, and up events.
 *
 * With a mouse or touchpad, a right or middle click reaches the state machine only where one of its
 * listeners responds to that button, as in the Rive Editor. Rive reads the buttons when the first
 * one is pressed and releases them when the last one is released, so a button pressed while
 * another is held isn't reported.
 *
 * A Rive composable can enter a settled state, where it stops advancing the state machine. It
 * will be restarted when influenced by other events, such as pointer input or view model instance
 * changes.
 *
 * When [artboard] or [stateMachine] is null, its default is created asynchronously. The rendering
 * surface remains composed while either resource is loading, but drawing and pointer input are
 * suspended until both resources are ready. Before the first successful draw the surface is blank;
 * during a replacement it retains its last rendered contents. Implicit creation errors are not
 * exposed.
 *
 * To display loading or error UI, create the resources with [rememberArtboardResult] and
 * [rememberStateMachineResult], handle their [Result] states, and supply the successful [artboard]
 * and [stateMachine] here. Any resource left null retains the silent implicit-creation behavior
 * described above.
 *
 * This composable always binds the selected state machine. On the initial bind, omitted main and
 * global view model instances are created from their authored defaults instead of leaving the
 * state machine unbound. These implicit instances are not exposed to the caller; create and supply
 * explicit instances when their properties must be read or changed from application code.
 *
 * A supplied [stateMachine] should not be shared by multiple active renderers. Each renderer
 * operates on the same mutable native state machine: advancing it in either renderer affects both,
 * and binding a different view model instance in one replaces the binding observed by the other.
 * Use a separately instantiated artboard and state machine for each concurrently active renderer
 * when their playback or data-binding state must be independent.
 *
 * @param file The [RiveFile] that created the artboard and state machine.
 * @param modifier The [Modifier] to apply to the composable.
 * @param playing Whether the state machine should advance with elapsed frame time. When true
 *    (default), the state machine advances on each frame. When false, time-based advancement is
 *    paused, but external input is still evaluated at zero elapsed time and redrawn.
 * @param artboard The [Artboard] to render. If null, the default artboard will be used.
 * @param stateMachine The [StateMachine] to use. It must have been created from [artboard], which
 *    must also be supplied. If null, the default state machine for the selected artboard will be
 *    created. A supplied instance should not be used by another active renderer.
 * @param viewModelInstance The main [ViewModelInstance] to bind to the state machine. An instance
 *    from another file on the same Rive worker is supported only when the state machine uses
 *    relative data-binding paths authored in the Rive editor. Cross-file binding with absolute
 *    paths is unsupported. If null, a main instance is created from its authored default when one
 *    is available.
 * @param fit The [Fit] to use for the artboard. Defaults to [Fit.Contain].
 * @param backgroundColor The color to clear the surface with before drawing. Defaults to
 *    transparent.
 * @param pointerInputMode Controls how pointer events are handled and consumed by Rive. See
 *    [RivePointerInputMode]. Default is [RivePointerInputMode.Consume].
 * @param frameRate Controls how often Rive advances and draws while [playing] is true. Defaults to
 *    [RiveFrameRate.Unbounded], which renders on every platform frame callback. On supported
 *    Android versions, capped rates are also used as an advisory view frame-rate hint.
 * @param semantics Controls whether Rive-authored Android accessibility semantics are exposed.
 *    Defaults to [RiveSemanticsMode.Off]. When enabled, the backing [TextureView] exposes and
 *    updates a virtual accessibility hierarchy and this composable manages semantic enablement,
 *    actions, and focus synchronization as the state machine advances. Sliders support discrete
 *    increase/decrease actions but not numeric range or set-progress actions. Text fields expose
 *    accessible content and state but are not editable. A modal Rive subtree hides background
 *    nodes within this texture host, but cannot hide application-owned Compose or View siblings.
 *    [RiveSemanticsMode.Automatic] is generally preferred when displaying a file with authored
 *    semantics because it follows Android's accessibility-enabled state. Enabling semantics is
 *    experimental and requires opting into [ExperimentalRiveSemantics].
 * @param focus Controls whether Rive can receive Android input focus. Defaults to
 *    [RiveFocusMode.Off]. When focus is enabled, `Tab`, `Shift+Tab`, and the arrow keys move focus
 *    between the focusable elements inside the Rive instance, and other keys reach the focused
 *    element. Rive consumes them only when that element expects keyboard input, such as a text
 *    input or an element with key listeners. Shortcuts with Ctrl or Meta reach it too but are
 *    never consumed, so the app may also act on them.
 * @param onBitmapAvailable Optional callback that is invoked when the first bitmap frame is
 *    available. The callback provides a function to get the current [Bitmap] from the underlying
 *    [TextureView]. This can be used for snapshot testing or storing rendered output. The bitmap
 *    getter is only valid while the surface is active.
 * @throws RiveResourceClosedException If [file] or a supplied Rive resource has been closed, or if
 *    the owning Rive worker has been disposed.
 * @throws RiveIncompatibleResourceException If a supplied resource cannot be used with [file] or
 *    the selected artboard.
 */
@Throws(RiveResourceClosedException::class, RiveIncompatibleResourceException::class)
@Composable
fun Rive(
    file: RiveFile,
    modifier: Modifier = Modifier,
    playing: Boolean = true,
    artboard: Artboard? = null,
    stateMachine: StateMachine? = null,
    viewModelInstance: ViewModelInstance? = null,
    fit: Fit = RenderingDefaults.defaultFit(),
    backgroundColor: Int = RenderingDefaults.CLEAR_COLOR,
    pointerInputMode: RivePointerInputMode = Consume,
    frameRate: RiveFrameRate = RiveFrameRate.Unbounded,
    semantics: RiveSemanticsMode = RiveSemanticsMode.Off,
    focus: RiveFocusMode = RiveFocusMode.Off,
    onBitmapAvailable: ((getBitmap: GetBitmapFun) -> Unit)? = null,
) = RiveImpl(
    file = file,
    modifier = modifier,
    playing = playing,
    artboard = artboard,
    stateMachine = stateMachine,
    viewModelInstance = viewModelInstance,
    fit = fit,
    backgroundColor = backgroundColor,
    pointerInputMode = pointerInputMode,
    frameRate = frameRate,
    semantics = semantics,
    focus = focus,
    onBitmapAvailable = onBitmapAvailable,
    globalViewModelInstances = emptyMap(),
)

/**
 * Renders a Rive file with explicit global view model bindings.
 *
 * This overload has the same rendering and resource behavior as [Rive], while adding experimental
 * global view model support.
 *
 * @param file The [RiveFile] that created the artboard and state machine.
 * @param modifier The [Modifier] to apply to the composable.
 * @param playing Whether the state machine should advance with elapsed frame time.
 * @param artboard The [Artboard] to render, or null to create the default artboard.
 * @param stateMachine The [StateMachine] to use, or null to create the default state machine.
 * @param viewModelInstance The main [ViewModelInstance] to bind, or null to use its authored
 *    default.
 * @param fit The [Fit] to use for the artboard.
 * @param backgroundColor The color used to clear the surface before drawing.
 * @param pointerInputMode Controls how pointer events are handled and consumed by Rive.
 * @param frameRate Controls how often Rive advances and draws while [playing] is true.
 * @param semantics Controls whether Rive-authored Android accessibility semantics are exposed.
 * @param focus Controls whether Rive can receive Android input focus.
 * @param onBitmapAvailable Optional callback invoked when the first bitmap frame is available.
 * @param globalViewModelInstances Explicit global [ViewModelInstance] bindings keyed by global
 *    view model name. Omitted globals are created from their authored defaults. Removing an entry
 *    discards that binding and creates a fresh default instance from its authored values without
 *    replacing unchanged globals; runtime state accumulated by the removed binding is not
 *    retained. Implicit default instances are not exposed, so explicitly create and supply any
 *    instance that application code needs to read or change. Map mutations must trigger
 *    recomposition to be observed; immutable maps or Compose-observable state are recommended.
 *    Every instance must belong to the same Rive worker; the same relative-path limitations
 *    described for [viewModelInstance] apply across files. Invalid global names and native binding
 *    failures are reported asynchronously through command queue logging.
 * @throws RiveResourceClosedException If [file] or a supplied Rive resource has been closed, or if
 *    the owning Rive worker has been disposed.
 * @throws RiveIncompatibleResourceException If a supplied resource cannot be used with [file] or
 *    the selected artboard.
 */
@ExperimentalRiveGlobalViewModels
@Throws(RiveResourceClosedException::class, RiveIncompatibleResourceException::class)
@Composable
fun Rive(
    file: RiveFile,
    modifier: Modifier = Modifier,
    playing: Boolean = true,
    artboard: Artboard? = null,
    stateMachine: StateMachine? = null,
    viewModelInstance: ViewModelInstance? = null,
    fit: Fit = RenderingDefaults.defaultFit(),
    backgroundColor: Int = RenderingDefaults.CLEAR_COLOR,
    pointerInputMode: RivePointerInputMode = Consume,
    frameRate: RiveFrameRate = RiveFrameRate.Unbounded,
    semantics: RiveSemanticsMode = RiveSemanticsMode.Off,
    focus: RiveFocusMode = RiveFocusMode.Off,
    onBitmapAvailable: ((getBitmap: GetBitmapFun) -> Unit)? = null,
    globalViewModelInstances: Map<String, ViewModelInstance>,
) = RiveImpl(
    file = file,
    modifier = modifier,
    playing = playing,
    artboard = artboard,
    stateMachine = stateMachine,
    viewModelInstance = viewModelInstance,
    fit = fit,
    backgroundColor = backgroundColor,
    pointerInputMode = pointerInputMode,
    frameRate = frameRate,
    semantics = semantics,
    focus = focus,
    onBitmapAvailable = onBitmapAvailable,
    globalViewModelInstances = globalViewModelInstances,
)

/**
 * Implements the stable and experimental [Rive] overloads.
 *
 * @param file The file to render.
 * @param modifier The modifier applied to the composable.
 * @param playing Whether playback is active.
 * @param artboard The supplied artboard, or null to create the default.
 * @param stateMachine The supplied state machine, or null to create the default.
 * @param viewModelInstance The explicitly supplied main view model instance.
 * @param fit The artboard fit.
 * @param backgroundColor The surface clear color.
 * @param pointerInputMode The pointer input behavior.
 * @param frameRate The requested rendering frame rate.
 * @param semantics The accessibility semantics mode.
 * @param onBitmapAvailable The optional first-frame bitmap callback.
 * @param globalViewModelInstances The explicit global view model bindings.
 */
@Composable
private fun RiveImpl(
    file: RiveFile,
    modifier: Modifier,
    playing: Boolean,
    artboard: Artboard?,
    stateMachine: StateMachine?,
    viewModelInstance: ViewModelInstance?,
    fit: Fit,
    backgroundColor: Int,
    pointerInputMode: RivePointerInputMode,
    frameRate: RiveFrameRate,
    semantics: RiveSemanticsMode,
    focus: RiveFocusMode,
    onBitmapAvailable: ((getBitmap: GetBitmapFun) -> Unit)?,
    globalViewModelInstances: Map<String, ViewModelInstance>,
) {
    // Copy the map on every recomposition so a mutable caller-owned map cannot mutate a previously
    // stored effect key in place and conceal a configuration change from Compose.
    val globalViewModelInstancesSnapshot = globalViewModelInstances.toMap()
    validateRiveResourceArguments(
        file,
        artboard,
        stateMachine,
        viewModelInstance,
        globalViewModelInstancesSnapshot,
    )

    RiveLog.v(GENERAL_TAG) { "Rive Recomposing" }
    val lifecycleOwner = LocalLifecycleOwner.current
    val semanticsEnabled = rememberRiveSemanticsEnabled(semantics)
    val focusEnabled = rememberRiveFocusEnabled(focus)

    val riveWorker = file.riveWorker
    val readyResources = rememberReadyResources(file, artboard, stateMachine)

    // A surface can only be used by the worker that created it. Key both the surface host and the
    // resource effects so a worker change disposes the entire native presentation generation.
    key(riveWorker) {
        // In debug builds, output the reasons for recomposition.
        RebuggerWrapper(
            trackMap = mapOf(
                "file" to file,
                "playing" to playing,
                "frameRate" to frameRate,
                "artboard" to artboard,
                "artboardHandle" to readyResources?.artboard?.artboardHandle,
                "stateMachine" to stateMachine,
                "stateMachineHandle" to readyResources?.stateMachine?.stateMachineHandle,
                "viewModelInstance" to viewModelInstance,
                "globalViewModelInstances" to globalViewModelInstancesSnapshot,
                "fit" to fit,
                "backgroundColor" to backgroundColor,
                "semantics" to semantics,
                "semanticsEnabled" to semanticsEnabled,
                "lifecycleOwner" to lifecycleOwner,
            )
        )

        val surfaceState = rememberRiveSurfaceState()
        var pausedFrameGeneration by remember { mutableIntStateOf(0) }
        val currentPlaying by rememberUpdatedState(playing)
        val requestPausedFrame = {
            if (!currentPlaying) {
                pausedFrameGeneration++
            }
        }
        RiveSurfaceHost(
            riveWorker = riveWorker,
            surfaceState = surfaceState,
            resources = readyResources,
            modifier = modifier,
            fit = fit,
            pointerInputMode = pointerInputMode,
            frameRate = frameRate,
            playing = playing,
            focusEnabled = focusEnabled,
            onBitmapAvailable = onBitmapAvailable,
            requestPausedFrame = requestPausedFrame,
        )

        if (readyResources != null) {
            RiveResourceEffects(
                riveWorker = riveWorker,
                resources = readyResources,
                viewModelInstance = viewModelInstance,
                globalViewModelInstances = globalViewModelInstancesSnapshot,
                fit = fit,
                backgroundColor = backgroundColor,
                playing = playing,
                frameRate = frameRate,
                lifecycleOwner = lifecycleOwner,
                surface = surfaceState.surface,
                surfaceWidth = surfaceState.width,
                surfaceHeight = surfaceState.height,
                pausedFrameGeneration = pausedFrameGeneration,
                requestPausedFrame = requestPausedFrame,
                focusEnabled = focusEnabled,
                textureView = surfaceState.textureView,
                semanticsEnabled = semanticsEnabled,
            )
        }
    }
}

/** Resources that are confirmed ready for native operations in the current composition. */
private data class ReadyResources(val artboard: Artboard, val stateMachine: StateMachine)

/**
 * Resolves the artboard and state machine used by [Rive].
 *
 * Supplied resources are used directly. Missing resources are created asynchronously in dependency
 * order, with the default state machine waiting for its artboard. Loading and error results both
 * remain unavailable because [Rive] intentionally does not expose implicit-creation errors.
 *
 * @param file The file from which missing resources are created.
 * @param artboard The supplied artboard, or null to create the default.
 * @param stateMachine The supplied state machine, or null to create the selected artboard's
 *    default.
 * @return The confirmed resources, or null while creation is loading or after it fails.
 */
@Composable
private fun rememberReadyResources(
    file: RiveFile,
    artboard: Artboard?,
    stateMachine: StateMachine?,
): ReadyResources? {
    val artboardResult = artboard?.let { Result.Success(it) } ?: rememberArtboardResult(file)
    val resolvedArtboard = (artboardResult as? Result.Success)?.value ?: return null

    val stateMachineResult = stateMachine?.let { Result.Success(it) }
        ?: rememberStateMachineResult(resolvedArtboard)
    val resolvedStateMachine = (stateMachineResult as? Result.Success)?.value ?: return null

    return ReadyResources(resolvedArtboard, resolvedStateMachine)
}

/** Mutable worker-scoped surface state shared by rendering effects and the surface host. */
private class RiveSurfaceState {
    var surface by mutableStateOf<RiveSurface?>(null)
    var width by mutableIntStateOf(0)
    var height by mutableIntStateOf(0)
    var textureView by mutableStateOf<RiveTextureView?>(null)

    /**
     * Whether the surface holds host focus.
     *
     * Outlives any one focus session, so a session that replaces another can start from it.
     */
    var focused by mutableStateOf(false)

    /** Gives the surface host focus when it is tapped. */
    val focusRequester = FocusRequester()

    /** The direction focus is entering the surface in, consumed when the surface gains focus. */
    var entryDirection: FocusDirection? = null

    /** Whether the state machine wants a pointer locked, which makes the lock's focus target. */
    var pointerLockWanted by mutableStateOf(false)

    /** Gives the surface focus for a lock, so the captured mouse reaches this view. */
    val pointerLockFocusRequester = FocusRequester()
}

/**
 * Remembers the surface state for the current worker-keyed presentation generation.
 *
 * @return The state shared by [RiveSurfaceHost] and [RiveResourceEffects].
 */
@Composable
private fun rememberRiveSurfaceState(): RiveSurfaceState = remember { RiveSurfaceState() }

/**
 * Makes the Rive surface focusable and routes key events into the Rive instance.
 *
 * `onEnter` never fires for a focusable leaf, so an unfocusable group around the surface catches
 * the direction focus arrives in. A tap focuses the surface without entering the instance.
 *
 * @param session The session deciding whether a key event belongs to Rive, or null while the Rive
 *    instance has no state machine yet.
 * @param enabled Whether Rive can receive Android input focus.
 * @param surfaceState Shared mutable surface state. This modifier updates its
 *    [RiveSurfaceState.focused] and [RiveSurfaceState.entryDirection] properties when Android
 *    input focus changes, so replacement focus sessions can inherit the surface's current focus.
 * @return This modifier with focus handling attached, or unchanged when focus is disabled.
 */
private fun Modifier.riveFocus(
    session: RiveFocusSession?,
    enabled: Boolean,
    surfaceState: RiveSurfaceState,
): Modifier {
    val activeSession = session?.takeIf { enabled } ?: return this
    return this
        .focusProperties {
            canFocus = false
            onEnter = { surfaceState.entryDirection = requestedFocusDirection }
        }
        .focusTarget()
        .onFocusChanged { state ->
            val entryDirection = surfaceState.entryDirection
            surfaceState.entryDirection = null
            surfaceState.focused = state.isFocused
            activeSession.onSurfaceFocusChanged(
                focused = state.isFocused,
                entryDirection = when (entryDirection) {
                    FocusDirection.Next -> RiveFocusDirection.Next

                    FocusDirection.Previous -> RiveFocusDirection.Previous

                    // A spatial move needs a focused node to start from, so an arrival by arrow key
                    // enters with Next or Previous: Right and Down land on the first node, Left and
                    // Up on the last. A tap arrives as FocusDirection.Enter, so it doesn't enter.
                    FocusDirection.Right, FocusDirection.Down -> RiveFocusDirection.Next

                    FocusDirection.Left, FocusDirection.Up -> RiveFocusDirection.Previous

                    else -> null
                },
            )
        }
        .onPreviewKeyEvent { event ->
            val press = RiveKeyPress.from(event.nativeKeyEvent)
            press != null && activeSession.onKeyEvent(press)
        }
        // Observes without consuming, so Rive still receives the press.
        .pointerInput(surfaceState.focusRequester) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press) {
                        surfaceState.focusRequester.requestFocus()
                    }
                }
            }
        }
        .focusRequester(surfaceState.focusRequester)
        .focusTarget()
}

/**
 * Adds Rive pointer dispatch for one confirmed state machine generation.
 *
 * @receiver The modifier to augment, returned unchanged when [stateMachine] is null.
 * @param riveWorker The worker that dispatches pointer commands.
 * @param stateMachine The state machine to influence, or null while resources are unavailable.
 * @param fit The fit used to map surface coordinates into the artboard.
 * @param surfaceWidth The current surface width in pixels.
 * @param surfaceHeight The current surface height in pixels.
 * @param pointerInputMode The pointer dispatch and consumption behavior.
 * @param pointerLock Told which pointer is a mouse, the only kind it can lock, or null.
 * @param requestPausedFrame Requests a zero-delta frame after external input while paused.
 * @return This modifier with Rive pointer input appended when [stateMachine] is available.
 */
@Composable
private fun Modifier.rivePointerInput(
    riveWorker: RiveWorker,
    stateMachine: StateMachine?,
    fit: Fit,
    surfaceWidth: Int,
    surfaceHeight: Int,
    pointerInputMode: RivePointerInputMode,
    pointerLock: RivePointerLock?,
    requestPausedFrame: () -> Unit,
): Modifier {
    val activeStateMachine = stateMachine ?: return this
    // Compose can replace the filter during a gesture, and its successor continues from the same
    // pointer state. A new state machine starts with no presses, so releasing a press made before
    // it sends no ups.
    val pointers = remember(activeStateMachine) { RivePointerInputState() }
    val stateMachineHandle = activeStateMachine.stateMachineHandle
    return then(
        object : PointerInputModifier {
            override val pointerInputFilter: PointerInputFilter =
                object : PointerInputFilter() {
                    private val dispatcher =
                        RivePointerInputDispatcher(pointers) { type, id, position, button ->
                            val width = surfaceWidth.toFloat()
                            val height = surfaceHeight.toFloat()
                            when (type) {
                                RivePointerCommand.Press -> riveWorker.pointerDown(
                                    stateMachineHandle,
                                    fit,
                                    width,
                                    height,
                                    id,
                                    position.x,
                                    position.y,
                                    button,
                                )

                                RivePointerCommand.Release -> riveWorker.pointerUp(
                                    stateMachineHandle,
                                    fit,
                                    width,
                                    height,
                                    id,
                                    position.x,
                                    position.y,
                                    button,
                                )

                                else -> {
                                    val pointerFunction = when (type) {
                                        RivePointerCommand.Cancel -> riveWorker::pointerCancel
                                        RivePointerCommand.Exit -> riveWorker::pointerExit
                                        else -> riveWorker::pointerMove
                                    }
                                    pointerFunction(
                                        stateMachineHandle,
                                        fit,
                                        width,
                                        height,
                                        id,
                                        position.x,
                                        position.y,
                                    )
                                }
                            }
                        }

                    override fun onPointerEvent(
                        pointerEvent: PointerEvent,
                        pass: PointerEventPass,
                        bounds: IntSize,
                    ) {
                        traceSection("Rive/PointerInput") {
                            // Only handle the main pass so we don't double-dispatch.
                            if (pass != PointerEventPass.Main) return@traceSection

                            activeStateMachine.unsettle()

                            when (pointerEvent.type) {
                                PointerEventType.Move,
                                PointerEventType.Release,
                                PointerEventType.Press,
                                PointerEventType.Exit,
                                -> Unit

                                else -> return@traceSection
                            }

                            // Compose reports a stylus's barrel buttons as the event's buttons,
                            // which every pointer in the event shares. Touchscreen presses are
                            // always Primary, so a finger beside the stylus ignores them.
                            val buttons = if (
                                pointerEvent.motionEvent
                                    ?.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) == true
                            ) {
                                PointerButtons(0)
                            } else {
                                pointerEvent.buttons
                            }
                            pointerEvent.changes.forEach { change ->
                                dispatcher.onChange(pointerEvent.type, change, buttons)
                                // After the dispatch, so a lock lifts the buttons Rive received.
                                if (pointerLock != null && change.type == PointerType.Mouse) {
                                    val id = change.id.value.toInt()
                                    if (change.pressed && !change.previousPressed) {
                                        pointerLock.mousePointer = id
                                        pointerLock.mouseButtons = pointers.pressedButtons(id)
                                    }
                                    pointerLock.mouseDown = change.pressed
                                }
                                if (pointerInputMode == Consume) {
                                    change.consume()
                                }
                            }
                            requestPausedFrame()
                        }
                    }

                    override fun onCancel() {
                        // Android cancels the mouse's gesture as it captures the pointer, and a
                        // cancel or an exit would end the drag that goes on locked. The lock
                        // lifts its buttons instead.
                        pointerLock?.pointer?.let(pointers::release)
                        if (!pointers.hasPendingExits) return
                        try {
                            riveWorker.checkOpen()
                            activeStateMachine.unsettle()
                            dispatcher.cancel()
                        } catch (_: RiveResourceClosedException) {
                            // Teardown can close the gesture's owner before Compose cancels input,
                            // so the pending exits are dropped without being sent.
                            pointers.cancel()
                            return
                        }
                        requestPausedFrame()
                    }

                    override val shareWithSiblings: Boolean =
                        pointerInputMode == PassThrough
                }
        }
    )
}

/**
 * Hosts a state machine's pointer lock on Android pointer capture.
 *
 * Android hands a captured mouse to the focused view alone, so the surface takes focus for a lock;
 * [rivePointerLockFocus] is where it lands.
 *
 * @return The lock, or null while there is no state machine to ask for one.
 */
@RequiresApi(Build.VERSION_CODES.O)
@Composable
private fun rememberRivePointerLock(
    riveWorker: RiveWorker,
    stateMachine: StateMachine?,
    fit: Fit,
    surfaceState: RiveSurfaceState,
    playing: Boolean,
    requestPausedFrame: () -> Unit,
): RivePointerLock? {
    stateMachine ?: return null
    val host = LocalView.current
    val currentFit by rememberUpdatedState(fit)
    val currentRequestPausedFrame by rememberUpdatedState(requestPausedFrame)
    val handle = stateMachine.stateMachineHandle
    val lock = remember(riveWorker, stateMachine, host) {
        // A release can reach a state machine that teardown already closed.
        fun send(command: () -> Unit) {
            try {
                stateMachine.unsettle()
                command()
            } catch (_: RiveResourceClosedException) {
                return
            }
            currentRequestPausedFrame()
        }

        lateinit var lock: RivePointerLock
        lock = RivePointerLock(
            capture = { on ->
                RiveLog.d(GENERAL_TAG) { "Pointer capture ${if (on) "requested" else "released"}" }
                if (!on) {
                    host.releasePointerCapture()
                    host.setOnCapturedPointerListener(null)
                    true
                } else if (!host.hasWindowFocus()) {
                    // Android gives no capture, and no answer, to a window without focus.
                    false
                } else {
                    // Focus on the Rive content already sends its keys past the Escape handler.
                    if (!surfaceState.focused) {
                        surfaceState.pointerLockFocusRequester.requestFocus()
                    }
                    // The host has one listener, so it is ours only while we hold the capture.
                    host.setOnCapturedPointerListener { _, event ->
                        lock.captured(event)
                        true
                    }
                    host.requestPointerCapture()
                    true
                }
            },
            answer = { locked -> send { riveWorker.pointerLockChanged(handle, locked) } },
            move = { id, x, y ->
                send {
                    riveWorker.pointerMoveRelative(
                        handle,
                        currentFit,
                        surfaceState.width.toFloat(),
                        surfaceState.height.toFloat(),
                        id,
                        x,
                        y,
                    )
                }
            },
            press = { id, down, buttons ->
                val width = surfaceState.width.toFloat()
                val height = surfaceState.height.toFloat()
                send {
                    // A locked pointer stays where the lock froze it. Rive reads this position only
                    // to check for a right or middle button listener there.
                    for (button in buttons) {
                        if (down) {
                            riveWorker.pointerDown(
                                handle,
                                currentFit,
                                width,
                                height,
                                id,
                                0f,
                                0f,
                                button,
                            )
                        } else {
                            riveWorker.pointerUp(
                                handle,
                                currentFit,
                                width,
                                height,
                                id,
                                0f,
                                0f,
                                button,
                            )
                        }
                    }
                }
            },
        )
        lock
    }

    // Only the texture view hears the capture come and go, so without one there is no lock.
    val textureView = surfaceState.textureView
    DisposableEffect(lock, textureView) {
        fun canLock(value: Boolean) {
            try {
                stateMachine.checkOpen()
                riveWorker.canLockPointer(handle, value)
            } catch (_: RiveResourceClosedException) {
            }
        }
        canLock(textureView != null)
        textureView?.onPointerCaptureChanged = lock::captureChanged
        // A view that left its window can no longer give the capture back.
        val detach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) = lock.release()
        }
        host.addOnAttachStateChangeListener(detach)
        onDispose {
            host.removeOnAttachStateChangeListener(detach)
            lock.release()
            textureView?.onPointerCaptureChanged = null
            // A state machine that outlives this host must stop asking for a lock.
            canLock(false)
        }
    }

    val wanted by stateMachine.pointerLockWanted.collectAsState()
    LaunchedEffect(lock, wanted, playing) {
        surfaceState.pointerLockWanted = wanted != null
        if (playing || wanted == null) lock.wanted(wanted) else lock.refuse()
    }
    return lock
}

/** Lets Escape give a locked pointer back, whichever part of the surface holds focus. */
private fun Modifier.rivePointerLockEscape(lock: RivePointerLock?): Modifier {
    lock ?: return this
    return onPreviewKeyEvent { event ->
        if (lock.pointer == null || event.key != Key.Escape) return@onPreviewKeyEvent false
        if (event.type == KeyEventType.KeyDown) {
            lock.release()
        }
        true
    }
}

/** A focus target that exists only while a lock is wanted, so it adds no stop for the keyboard. */
private fun Modifier.rivePointerLockFocus(
    lock: RivePointerLock?,
    surfaceState: RiveSurfaceState,
): Modifier {
    lock ?: return this
    return this
        .focusProperties { canFocus = surfaceState.pointerLockWanted }
        .focusRequester(surfaceState.pointerLockFocusRequester)
        .focusTarget()
}

/**
 * Hosts the worker-owned rendering surface and its Compose pointer-input bridge.
 *
 * The host remains composed while [resources] are loading so a same-worker replacement retains
 * the existing surface and its last rendered frame. Pointer input is installed only while one
 * confirmed resource generation is available.
 *
 * @param riveWorker The worker that creates and owns the rendering surface.
 * @param surfaceState The surface state shared with resource-dependent effects.
 * @param resources The confirmed generation used for pointer input and settlement, or null.
 * @param modifier The modifier applied to the single-child surface layout.
 * @param fit The fit used to map pointer coordinates into the artboard.
 * @param pointerInputMode The pointer dispatch and consumption behavior.
 * @param frameRate The requested rendering rate used for the Android view hint.
 * @param playing Whether the state machine should advance continuously.
 * @param focusEnabled Whether the Rive surface can receive Android input focus. A Rive instance
 *    without focusable content stays out regardless.
 * @param onBitmapAvailable The optional callback for the first bitmap on each surface.
 * @param requestPausedFrame Requests a zero-delta frame after pointer input while paused.
 */
@Composable
private fun RiveSurfaceHost(
    riveWorker: RiveWorker,
    surfaceState: RiveSurfaceState,
    resources: ReadyResources?,
    modifier: Modifier,
    fit: Fit,
    pointerInputMode: RivePointerInputMode,
    frameRate: RiveFrameRate,
    playing: Boolean,
    focusEnabled: Boolean,
    onBitmapAvailable: ((getBitmap: GetBitmapFun) -> Unit)?,
    requestPausedFrame: () -> Unit,
) {
    val surfaceWidth = surfaceState.width
    val surfaceHeight = surfaceState.height
    val isSettled = resources?.stateMachine?.settled?.collectAsState()?.value ?: true

    val currentOnBitmapAvailable by rememberUpdatedState(onBitmapAvailable)
    var bitmapCallbackSent by remember { mutableStateOf(false) }
    val textureView = surfaceState.textureView

    // Clear the host reference when this AndroidView generation leaves composition.
    DisposableEffect(textureView) {
        onDispose {
            if (surfaceState.textureView === textureView) {
                surfaceState.textureView = null
            }
        }
    }

    val currentRequestPausedFrame by rememberUpdatedState(requestPausedFrame)
    // Immediate, so a traversal result is applied where it lands instead of a frame later.
    val focusScope = rememberCoroutineScope { Dispatchers.Main.immediate }
    val focusManager = LocalFocusManager.current
    val stateMachine = resources?.stateMachine
    val focusSession = remember(stateMachine, focusScope, focusManager) {
        if (stateMachine == null) return@remember null
        RiveFocusSession(
            scope = focusScope,
            move = stateMachine::moveFocus,
            sendKey = stateMachine::keyInput,
            // The key that left the instance was consumed, so move focus as the key would have.
            handOff = { direction ->
                focusManager.moveFocus(
                    when (direction) {
                        RiveFocusDirection.Next -> FocusDirection.Next
                        RiveFocusDirection.Previous -> FocusDirection.Previous
                        RiveFocusDirection.Left -> FocusDirection.Left
                        RiveFocusDirection.Right -> FocusDirection.Right
                        RiveFocusDirection.Up -> FocusDirection.Up
                        RiveFocusDirection.Down -> FocusDirection.Down
                    }
                )
            },
            // Focus loss can coincide with teardown, when the state machine may already be closed.
            clearFocus = stateMachine::clearFocusForLifecycleCleanup,
            requestFrame = { currentRequestPausedFrame() },
        )
    }

    // Unanswered counts as focusable, so a replacement state machine keeps the surface focused
    // until its first poll. Polling follows focusEnabled alone, or content added later would never
    // be seen.
    val reportedHasFocusNodes = remember(stateMachine) {
        stateMachine?.let { riveWorker.reportedHasFocusNodes(it.stateMachineHandle) }
    }?.collectAsState()?.value
    val focusAttached = focusEnabled && reportedHasFocusNodes != false

    // The scope outlives a replaced session, and turning focus off removes the handler, so end the
    // old session here.
    DisposableEffect(focusSession, focusAttached) {
        if (focusAttached) {
            // onFocusChanged doesn't report again when its callback changes, so seed the session.
            focusSession?.onSurfaceFocusChanged(surfaceState.focused)
        } else {
            // Nothing reports focus once the modifier is gone.
            surfaceState.focused = false
        }
        onDispose { focusSession?.dispose() }
    }

    // Only the poll can report focus the Rive instance moved on its own.
    val polledFocus = stateMachine?.focusState?.collectAsState()?.value
    LaunchedEffect(focusSession, focusAttached, polledFocus) {
        if (focusAttached && polledFocus != null) {
            focusSession?.onRiveFocusChanged(polledFocus)
        }
    }

    val pointerLock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        rememberRivePointerLock(
            riveWorker = riveWorker,
            stateMachine = stateMachine,
            fit = fit,
            surfaceState = surfaceState,
            playing = playing,
            requestPausedFrame = requestPausedFrame,
        )
    } else {
        null
    }

    val surfaceModifier = modifier
        .rivePointerLockEscape(pointerLock)
        .riveFocus(session = focusSession, enabled = focusAttached, surfaceState = surfaceState)
        .rivePointerInput(
            riveWorker = riveWorker,
            stateMachine = resources?.stateMachine,
            fit = fit,
            surfaceWidth = surfaceWidth,
            surfaceHeight = surfaceHeight,
            pointerInputMode = pointerInputMode,
            pointerLock = pointerLock,
            requestPausedFrame = requestPausedFrame,
        )
        .rivePointerLockFocus(pointerLock, surfaceState)

    // Layout provides a standard Compose pointer-input parent for the pass-through AndroidView.
    Layout(
        content = {
            AndroidView(
                factory = { context ->
                    RiveTextureView(context).apply {
                        isOpaque = false

                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                newSurfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                RiveLog.d(GENERAL_TAG) {
                                    "Surface texture available ($width x $height)"
                                }
                                surfaceState.width = width
                                surfaceState.height = height
                                // Android can announce a texture before it has usable dimensions.
                                // Leave ownership with Android until onSurfaceTextureSizeChanged
                                // reports a valid size.
                                if (width > 0 && height > 0) {
                                    surfaceState.surface = riveWorker.createRiveSurface(
                                        SurfaceTextureSurface(newSurfaceTexture, width, height)
                                    )
                                }
                                bitmapCallbackSent = false
                            }

                            override fun onSurfaceTextureDestroyed(
                                destroyedSurfaceTexture: SurfaceTexture,
                            ): Boolean {
                                val surfaceToClose = surfaceState.surface
                                val releaseByAndroid = surfaceToClose == null
                                RiveLog.d(GENERAL_TAG) {
                                    val owner = if (releaseByAndroid) "Android" else "Rive"
                                    "Surface texture destroyed (release by $owner)"
                                }
                                surfaceState.surface = null
                                bitmapCallbackSent = false
                                // Disposal is queued on the Rive worker.
                                surfaceToClose?.close()
                                // Android releases textures that never acquired a RiveSurface.
                                // Otherwise Rive releases the texture after queued work completes.
                                return releaseByAndroid
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surfaceTexture: SurfaceTexture,
                                width: Int,
                                height: Int,
                            ) {
                                RiveLog.d(GENERAL_TAG) {
                                    "Surface texture size changed ($width x $height)"
                                }
                                surfaceState.width = width
                                surfaceState.height = height
                                if (width > 0 && height > 0) {
                                    val surface = surfaceState.surface
                                    if (surface == null) {
                                        // Creation was deferred because onSurfaceTextureAvailable
                                        // reported invalid dimensions. This size is now usable.
                                        surfaceState.surface = riveWorker.createRiveSurface(
                                            SurfaceTextureSurface(surfaceTexture, width, height)
                                        )
                                    } else {
                                        surface.resize(width, height)
                                    }
                                }
                                bitmapCallbackSent = false
                            }

                            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                                // Dispatch once per surface and only after a real frame is ready.
                                if (!bitmapCallbackSent && currentOnBitmapAvailable != null) {
                                    val currentBitmap = bitmap
                                    if (currentBitmap != null) {
                                        bitmapCallbackSent = true
                                        post {
                                            currentOnBitmapAvailable?.invoke {
                                                // The getter is valid only while this surface is
                                                // active.
                                                bitmap ?: error(
                                                    "Bitmap no longer available; " +
                                                        "surface may have been destroyed"
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }.also { surfaceState.textureView = it }
                },
                update = { textureView ->
                    textureView.applyRequestedFrameRateHint(
                        frameRate = frameRate,
                        active = playing && !isSettled,
                    )
                },
            )
        },
        modifier = surfaceModifier,
    ) { measurables, constraints ->
        val placeable = measurables.single().measure(constraints)
        layout(placeable.width, placeable.height) {
            placeable.place(0, 0)
        }
    }
}

/**
 * Runs the effects that operate on a confirmed artboard and state machine generation.
 *
 * Removing this composable while replacement resources load cancels every resource-dependent
 * effect without removing the worker-scoped rendering surface.
 *
 * @param riveWorker The worker that owns [resources] and [surface].
 * @param resources The artboard and state machine generation to operate on.
 * @param viewModelInstance The optional main view model instance to bind.
 * @param globalViewModelInstances Explicit global instances keyed by global view model name.
 * @param fit The fit used for sizing, pointer mapping, and drawing.
 * @param backgroundColor The color used to clear each frame.
 * @param playing Whether the state machine should advance continuously.
 * @param frameRate The requested drawing rate.
 * @param lifecycleOwner The lifecycle that controls the drawing loop.
 * @param surface The current worker-owned rendering surface, or null while it is unavailable.
 * @param surfaceWidth The current surface width in pixels.
 * @param surfaceHeight The current surface height in pixels.
 * @param pausedFrameGeneration Incremented to rerun the one-shot draw path while paused.
 * @param requestPausedFrame Requests a zero-delta frame after external input while paused.
 * @param textureView The current Android host for virtual accessibility nodes, or null.
 * @param semanticsEnabled Whether Rive-authored accessibility semantics should be exposed.
 * @param focusEnabled Whether focus should be polled after each advance.
 */
@Composable
private fun RiveResourceEffects(
    riveWorker: RiveWorker,
    resources: ReadyResources,
    viewModelInstance: ViewModelInstance?,
    globalViewModelInstances: Map<String, ViewModelInstance>,
    fit: Fit,
    backgroundColor: Int,
    playing: Boolean,
    frameRate: RiveFrameRate,
    lifecycleOwner: LifecycleOwner,
    surface: RiveSurface?,
    surfaceWidth: Int,
    surfaceHeight: Int,
    pausedFrameGeneration: Int,
    requestPausedFrame: () -> Unit,
    textureView: RiveTextureView?,
    semanticsEnabled: Boolean,
    focusEnabled: Boolean,
) {
    val artboard = resources.artboard
    val stateMachine = resources.stateMachine

    BindViewModelInstancesEffect(
        riveWorker = riveWorker,
        stateMachine = stateMachine,
        viewModelInstance = viewModelInstance,
        globalViewModelInstances = globalViewModelInstances,
        requestPausedFrame = requestPausedFrame,
    )
    RiveSemanticsEffects(
        stateMachine = stateMachine,
        textureView = textureView,
        semanticsEnabled = semanticsEnabled,
        requestPausedFrame = requestPausedFrame,
    )
    UnsettleOnPresentationChangeEffect(
        riveWorker = riveWorker,
        stateMachine = stateMachine,
        fit = fit,
        backgroundColor = backgroundColor,
    )
    UnsettleOnPlaybackStartEffect(
        riveWorker = riveWorker,
        stateMachine = stateMachine,
        playing = playing,
    )
    UpdateArtboardLayoutEffect(
        riveWorker = riveWorker,
        artboard = artboard,
        stateMachine = stateMachine,
        fit = fit,
        surface = surface,
        surfaceWidth = surfaceWidth,
        surfaceHeight = surfaceHeight,
    )
    DrawRiveFramesEffect(
        riveWorker = riveWorker,
        lifecycleOwner = lifecycleOwner,
        surface = surface,
        artboard = artboard,
        stateMachine = stateMachine,
        viewModelInstance = viewModelInstance,
        globalViewModelInstances = globalViewModelInstances,
        fit = fit,
        backgroundColor = backgroundColor,
        playing = playing,
        frameRate = frameRate,
        pausedFrameGeneration = pausedFrameGeneration,
        surfaceWidth = surfaceWidth,
        surfaceHeight = surfaceHeight,
        semanticsEnabled = semanticsEnabled,
        focusEnabled = focusEnabled,
    )
}

/**
 * Manages semantic enablement and one virtual Android hierarchy for a state machine generation.
 *
 * @param stateMachine The state machine whose semantic tree is exposed.
 * @param textureView The active Android host, or null while unavailable.
 * @param semanticsEnabled Whether semantic publication is enabled.
 * @param requestPausedFrame Requests a zero-delta frame after semantic input while paused.
 */
@Composable
private fun RiveSemanticsEffects(
    stateMachine: StateMachine,
    textureView: RiveTextureView?,
    semanticsEnabled: Boolean,
    requestPausedFrame: () -> Unit,
) {
    val semanticTree = remember(stateMachine) { stateMachine.semanticTree }

    DisposableEffect(stateMachine, semanticsEnabled) {
        if (semanticsEnabled) {
            stateMachine.enableSemantics()
        }
        onDispose {
            if (semanticsEnabled) {
                stateMachine.clearSemanticFocusForLifecycleCleanup()
            }
        }
    }

    DisposableEffect(textureView, stateMachine, semanticTree, semanticsEnabled) {
        val host = textureView
        if (host == null || !semanticsEnabled) {
            host?.clearSemantics()
            return@DisposableEffect onDispose {}
        }

        host.installSemantics(
            tree = semanticTree,
            onSemanticAction = { nodeId, action ->
                stateMachine.fireSemanticAction(nodeId, action)
                requestPausedFrame()
            },
            onAccessibilityFocusChanged = {},
            onSemanticFocusRequested = { nodeId ->
                stateMachine.requestSemanticFocus(nodeId)
                requestPausedFrame()
            },
            onSemanticFocusCleared = {
                stateMachine.clearSemanticFocusForLifecycleCleanup()
                requestPausedFrame()
            },
        )
        onDispose { host.clearSemantics() }
    }

    LaunchedEffect(textureView, semanticTree, semanticsEnabled) {
        val host = textureView ?: return@LaunchedEffect
        if (!semanticsEnabled) {
            return@LaunchedEffect
        }
        semanticTree.versionFlow.collect { host.synchronizeSemantics() }
    }
}

/**
 * Binds main and global view model instances to one state machine generation and observes them.
 *
 * @param riveWorker The worker that owns [stateMachine] and every supplied instance.
 * @param stateMachine The state machine to bind and unsettle.
 * @param viewModelInstance The main view model instance to bind, or null to use its default.
 * @param globalViewModelInstances Explicit global instances keyed by global view model name.
 * @param requestPausedFrame Requests a zero-delta frame after a binding mutation while paused.
 */
@Composable
private fun BindViewModelInstancesEffect(
    riveWorker: RiveWorker,
    stateMachine: StateMachine,
    viewModelInstance: ViewModelInstance?,
    globalViewModelInstances: Map<String, ViewModelInstance>,
    requestPausedFrame: () -> Unit,
) {
    val stateMachineHandle = stateMachine.stateMachineHandle
    LaunchedEffect(riveWorker, stateMachine, viewModelInstance, globalViewModelInstances) {
        stateMachine.bindViewModels(viewModelInstance, globalViewModelInstances)

        val instances = buildList {
            viewModelInstance?.let(::add)
            addAll(globalViewModelInstances.values)
        }.distinctBy(ViewModelInstance::instanceHandle)
        instances.forEach { instance ->
            launch {
                instance.dirtyFlow.collect {
                    RiveLog.v(VM_INSTANCE_TAG) {
                        "View model instance ${instance.instanceHandle} dirty, " +
                            "unsettling $stateMachineHandle"
                    }
                    stateMachine.unsettle()
                    requestPausedFrame()
                }
            }
        }
    }
}

/**
 * Unsettles one state machine generation when presentation parameters change.
 *
 * @param riveWorker The worker that owns [stateMachine].
 * @param stateMachine The state machine that requires a fresh draw.
 * @param fit The current fit mode.
 * @param backgroundColor The current frame-clear color.
 */
@Composable
private fun UnsettleOnPresentationChangeEffect(
    riveWorker: RiveWorker,
    stateMachine: StateMachine,
    fit: Fit,
    backgroundColor: Int,
) {
    val stateMachineHandle = stateMachine.stateMachineHandle
    LaunchedEffect(riveWorker, stateMachine, fit, backgroundColor) {
        RiveLog.d(STATE_MACHINE_TAG) {
            "State machine $stateMachineHandle unsettled due to parameter change"
        }
        stateMachine.unsettle()
    }
}

/**
 * Unsettles one state machine generation when playback begins or resumes.
 *
 * @param riveWorker The worker that owns [stateMachine].
 * @param stateMachine The state machine to unsettle.
 * @param playing Whether continuous playback is enabled.
 */
@Composable
private fun UnsettleOnPlaybackStartEffect(
    riveWorker: RiveWorker,
    stateMachine: StateMachine,
    playing: Boolean,
) = LaunchedEffect(riveWorker, stateMachine, playing) {
    if (playing) {
        stateMachine.unsettle()
    }
}

/**
 * Updates one artboard generation for the current surface layout and schedules a fresh draw.
 *
 * @param riveWorker The worker that owns [artboard], [stateMachine], and [surface].
 * @param artboard The artboard whose dimensions should be updated.
 * @param stateMachine The state machine that applies the resulting layout.
 * @param fit The fit mode that determines whether the artboard is resized or reset.
 * @param surface The current rendering surface, or null while unavailable.
 * @param surfaceWidth The current surface width in pixels.
 * @param surfaceHeight The current surface height in pixels.
 */
@VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
@Composable
internal fun UpdateArtboardLayoutEffect(
    riveWorker: RiveWorker,
    artboard: Artboard,
    stateMachine: StateMachine,
    fit: Fit,
    surface: RiveSurface?,
    surfaceWidth: Int,
    surfaceHeight: Int,
) = LaunchedEffect(
    riveWorker,
    artboard,
    stateMachine,
    fit,
    surface,
    surfaceWidth,
    surfaceHeight,
) {
    val activeSurface = surface ?: return@LaunchedEffect
    // Surface destruction can close the captured surface before Compose cancels this effect.
    if (activeSurface.closed) {
        RiveLog.d(GENERAL_TAG) { "Surface is closed, skipping layout update" }
        return@LaunchedEffect
    }
    when (fit) {
        is Fit.Layout -> {
            traceSection("Rive/Layout/ResizeArtboard") {
                RiveLog.d(GENERAL_TAG) {
                    "Resizing artboard to $surfaceWidth x $surfaceHeight"
                }
                artboard.resizeArtboard(activeSurface, fit.scaleFactor)
            }
        }

        else -> {
            traceSection("Rive/Layout/ResetArtboardSize") {
                RiveLog.d(GENERAL_TAG) { "Resetting artboard size" }
                artboard.resetArtboardSize()
            }
        }
    }
    // The queued resize only affects layout when the state machine advances again.
    stateMachine.unsettle()
}

/**
 * Draws one confirmed resource generation while its lifecycle is resumed and the worker's render
 * context is ready.
 *
 * @param riveWorker The worker that owns [artboard], [stateMachine], and [surface].
 * @param lifecycleOwner The lifecycle that controls continuous drawing.
 * @param surface The current rendering surface, or null while unavailable.
 * @param artboard The artboard to draw.
 * @param stateMachine The state machine to advance and draw.
 * @param viewModelInstance The bound main view model instance, included in effect identity.
 * @param globalViewModelInstances The bound global view model instances, included in effect
 *    identity.
 * @param fit The fit used when drawing.
 * @param backgroundColor The color used to clear each frame.
 * @param playing Whether to draw once or advance continuously.
 * @param frameRate The requested drawing rate.
 * @param pausedFrameGeneration Incremented to rerun the one-shot draw path while paused.
 * @param surfaceWidth The current surface width in pixels.
 * @param surfaceHeight The current surface height in pixels.
 * @param semanticsEnabled Whether semantic diffs should be drained after each advance.
 * @param focusEnabled Whether focus should be polled after each advance.
 */
@Composable
private fun DrawRiveFramesEffect(
    riveWorker: RiveWorker,
    lifecycleOwner: LifecycleOwner,
    surface: RiveSurface?,
    artboard: Artboard,
    stateMachine: StateMachine,
    viewModelInstance: ViewModelInstance?,
    globalViewModelInstances: Map<String, ViewModelInstance>,
    fit: Fit,
    backgroundColor: Int,
    playing: Boolean,
    frameRate: RiveFrameRate,
    pausedFrameGeneration: Int,
    surfaceWidth: Int,
    surfaceHeight: Int,
    semanticsEnabled: Boolean,
    focusEnabled: Boolean,
) {
    val artboardHandle = artboard.artboardHandle
    val stateMachineHandle = stateMachine.stateMachineHandle
    val renderContextStatus by riveWorker.renderContextStatus.collectAsState()
    LaunchedEffect(
        riveWorker,
        renderContextStatus,
        lifecycleOwner,
        surface,
        artboard,
        stateMachine,
        viewModelInstance,
        globalViewModelInstances,
        fit,
        backgroundColor,
        playing,
        frameRate,
        pausedFrameGeneration,
        surfaceWidth,
        surfaceHeight,
        semanticsEnabled,
        focusEnabled,
    ) {
        if (renderContextStatus != RenderContextStatus.Ready) {
            RiveLog.d(DRAW_TAG) { "Render context is $renderContextStatus, skipping drawing" }
            return@LaunchedEffect
        }
        val activeSurface = surface ?: run {
            RiveLog.d(DRAW_TAG) { "Surface is null, skipping drawing" }
            return@LaunchedEffect
        }
        if (activeSurface.closed) {
            RiveLog.d(DRAW_TAG) { "Surface is closed, skipping drawing" }
            return@LaunchedEffect
        }
        if (!playing) {
            RiveLog.d(DRAW_TAG) {
                "Playing is false. Advancing by 0, drawing once, and skipping advancement loop."
            }

            traceSection("Rive/Frame") {
                traceSection("Rive/Frame/Advance") {
                    // Advance once to exit the Entry state and apply initial values, including any
                    // pending artboard resize from the fit mode.
                    stateMachine.advance(0.nanoseconds)
                }
                if (focusEnabled) {
                    riveWorker.pollFocus(stateMachineHandle)
                }
                if (semanticsEnabled && surfaceWidth > 0 && surfaceHeight > 0) {
                    stateMachine.drainSemanticsDiff(
                        fit,
                        surfaceWidth.toFloat(),
                        surfaceHeight.toFloat(),
                    )
                }
                traceSection("Rive/Frame/Draw") {
                    riveWorker.draw(
                        artboardHandle,
                        stateMachineHandle,
                        activeSurface,
                        fit,
                        backgroundColor,
                    )
                }
            }

            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            RiveLog.d(DRAW_TAG) {
                "Starting drawing with $artboardHandle and $stateMachineHandle"
            }
            val framePacer = RiveFramePacer(frameRate)
            var lastFrameTimeNs = 0L
            var drawn = false
            while (isActive) {
                if (stateMachine.settled.value) {
                    traceSection("Rive/Frame/SettledSuspend") {
                        stateMachine.settled.first { !it }
                    }
                    lastFrameTimeNs = 0L
                    framePacer.reset()
                    continue
                }

                val frameDelay = framePacer.delayBeforeNextFrame(System.nanoTime())
                if (frameDelay > ZERO) {
                    delay(frameDelay)
                }
                if (stateMachine.settled.value) {
                    continue
                }

                // The first frame draws as soon as everything it needs is ready, a vsync earlier.
                // It has no frame time, so the frame clock alone sets animation time and pacing.
                val frameTimeNs = if (drawn) withFrameNanos { frameTimeNs -> frameTimeNs } else 0L
                drawn = true

                // Settled events can arrive while withFrameNanos is suspended.
                if (stateMachine.settled.value) {
                    continue
                }
                // The render context can be lost while withFrameNanos is suspended, before the
                // status change restarts this effect.
                if (riveWorker.renderContextStatus.value != RenderContextStatus.Ready) {
                    return@repeatOnLifecycle
                }
                // FPS cap gate: skip platform frames that arrive before the next Rive frame is due.
                if (frameTimeNs != 0L && !framePacer.tryScheduleFrame(frameTimeNs)) {
                    continue
                }
                // The surface can close while this coroutine is suspended for a frame. The
                // captured instance remains the effect key until cancellation is observed.
                if (activeSurface.closed) {
                    RiveLog.d(DRAW_TAG) { "Surface was released, stopping draw loop" }
                    return@repeatOnLifecycle
                }

                val deltaTime = if (lastFrameTimeNs == 0L) {
                    ZERO
                } else {
                    (frameTimeNs - lastFrameTimeNs).nanoseconds
                }
                lastFrameTimeNs = frameTimeNs

                traceSection("Rive/Frame") {
                    traceSection("Rive/Frame/Advance") {
                        riveWorker.advanceStateMachine(stateMachineHandle, deltaTime)
                    }
                    if (focusEnabled) {
                        riveWorker.pollFocus(stateMachineHandle)
                    }
                    if (semanticsEnabled && surfaceWidth > 0 && surfaceHeight > 0) {
                        riveWorker.drainSemanticsDiff(
                            stateMachineHandle,
                            fit,
                            surfaceWidth.toFloat(),
                            surfaceHeight.toFloat(),
                        )
                    }
                    traceSection("Rive/Frame/Draw") {
                        riveWorker.draw(
                            artboardHandle,
                            stateMachineHandle,
                            activeSurface,
                            fit,
                            backgroundColor,
                        )
                    }
                }
            }
            RiveLog.d(DRAW_TAG) {
                "Ending drawing with $artboardHandle and $stateMachineHandle"
            }
        }
    }
}
