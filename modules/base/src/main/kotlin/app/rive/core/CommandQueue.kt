package app.rive.core

import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import androidx.annotation.ColorInt
import androidx.annotation.Keep
import androidx.annotation.MainThread
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.rive.Artboard
import app.rive.ArtboardSize
import app.rive.ExperimentalDeferredRendering
import app.rive.ExperimentalRiveGlobalViewModels
import app.rive.Fit
import app.rive.RenderBackend
import app.rive.RenderContextStatus
import app.rive.Rive
import app.rive.RiveArtboardException
import app.rive.RiveAudioException
import app.rive.RiveBlobException
import app.rive.RiveCanvasSession
import app.rive.RiveDrawToBufferException
import app.rive.RiveFile
import app.rive.RiveFileAsset
import app.rive.RiveFileException
import app.rive.RiveFocusDirection
import app.rive.RiveFocusMoveResult
import app.rive.RiveFocusState
import app.rive.RiveFontException
import app.rive.RiveImageException
import app.rive.RiveImplementationApi
import app.rive.RiveIncompatibleResourceException
import app.rive.RiveInitializationException
import app.rive.RiveKeyPress
import app.rive.RiveLog
import app.rive.RivePointerButton
import app.rive.RiveRenderException
import app.rive.RiveResourceClosedException
import app.rive.RiveShutdownException
import app.rive.RiveStateMachineException
import app.rive.RiveViewModelInstanceException
import app.rive.ViewModelInstance
import app.rive.ViewModelInstanceSource
import app.rive.ViewModelSource
import app.rive.checkOpen
import app.rive.effectiveRenderBackend
import app.rive.rememberRiveFile
import app.rive.rememberRiveWorker
import app.rive.requireCompatibleWith
import app.rive.riveFocusStateOf
import app.rive.runtime.kotlin.core.File.Enum
import app.rive.runtime.kotlin.core.RiveRuntimeExtensions
import app.rive.runtime.kotlin.core.ViewModel
import app.rive.runtime.kotlin.core.errors.RiveRuntimeExtensionException
import app.rive.semantics.SemanticActionType
import app.rive.semantics.SemanticTreeModel
import app.rive.semantics.SemanticsDiff
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * [CommandQueue] is named to match the underlying core C++ class, which reflects its algorithm: a
 * queue of commands that are dispatched to a command server which receives them and operates on
 * Rive files.
 *
 * But for the purposes of a public API, it makes more sense to think of this less in terms of its
 * algorithm and more in terms of its purpose, which is to dispatch work and manage memory for a
 * worker thread. This type alias preserves the internal name to continue matching the C++ class it
 * represents while also exposing a more semantic name for users.
 */
typealias RiveWorker = CommandQueue

/**
 * Additional alias for the interior type `RiveWorker.PropertyUpdate` due to not being accessible
 * from [RiveWorker].
 */
typealias RivePropertyUpdate<T> = CommandQueue.PropertyUpdate<T>

const val COMMAND_QUEUE_TAG = "Rive/CQ"

/**
 * A [CommandQueue] is the worker that runs Rive in a thread. It holds all the
 * state, including assets ([images][ImageHandle], [audio][AudioHandle], and
 * [fonts][FontHandle]), [Rive files][RiveFile], [artboards][Artboard], state machines, and
 * [view model instances][ViewModelInstance].
 *
 * Instances of the command queue are reference counted. At initialization, the command queue has a
 * ref count of 1. Call [acquire] to increment the ref count, and [release] to decrement it. When
 * the ref count reaches 0, the command queue is disposed, and its resources are released. Using a
 * disposed command queue will throw a [RiveResourceClosedException]. Any pending operations will be
 * notified with a [CancellationException].
 *
 * Rive resources such as manually-created files, assets, and surfaces may acquire references to the
 * command queue. Releasing the command queue's own reference is not enough to fully dispose the
 * command queue while those resources remain open; close each resource when you no longer need it.
 *
 * The command queue normally is passed into [rememberRiveFile] or, alternatively, created by
 * default if one is not supplied. This is then transitively supplied to other Rive elements, such
 * as artboards, when the Rive file is passed in.
 *
 * It is important to understand the threading model. Each command queue begins a system thread. The
 * "command" part of the name indicates that "commands" are serialized to the CommandServer, all in
 * the Rive C++ runtime. This design minimizes shared state. As a consequence, all operations are
 * asynchronous.
 *
 * If the operation creates a resource, it will be received as a handle, a monotonically increasing
 * opaque identifier that can be translated to a pointer on the command server. Resource-creation
 * suspend functions return only after the command server confirms the handle. Deprecated
 * fire-and-forget creation functions return a provisional handle immediately; that handle can be
 * submitted to subsequent commands because command ordering ensures it is resolved first.
 *
 * If instead the operation is a query, such as getting the names of artboards or view models, it
 * is represented as a suspend function. In most cases, the result can be cached, as Rive files are
 * largely immutable.
 *
 * You may choose to have multiple command queues to run multiple Rive files in parallel. However,
 * be aware that these instances cannot share memory. This means that each file and asset must be
 * loaded into each command queue separately.
 *
 * @param renderContext Render context owned by this command queue after native startup succeeds.
 * @param bridge Native bridge used to create and communicate with the command queue. This is
 *    injectable so unit tests can mock JNI calls without loading native code.
 * @param tracingEnabled Whether native draw/advance tracing should start enabled.
 * @param deferredEnabled Whether draws record into a deferred session and replay synchronously,
 *    enabling GPU canvas (ore) content. Fixed for the queue's lifetime.
 * @param nativePointer Allocated native command queue created by
 *    `createNativeCommandQueueResources`. Supplying it lets backend fallback finish native startup
 *    before ownership is transferred to this instance.
 * @param settlingStore Settled-state store override used by unit tests without native code.
 * @param precompileShaders Whether to queue shader warmup after native startup.
 * @param messageHandlerFactory Creates the main-thread delivery Handler, injectable for tests.
 */
class CommandQueue internal constructor(
    private val renderContext: RenderContext,
    private val bridge: CommandQueueBridge = CommandQueueJNIBridge(),
    tracingEnabled: Boolean = false,
    deferredEnabled: Boolean = false,
    nativePointer: Long = createNativeCommandQueue(renderContext, bridge),
    settlingStore: StateMachineSettlingStore? = null,
    precompileShaders: Boolean = false,
    private val messageHandlerFactory: (Handler.Callback) -> Handler = {
        Handler(Looper.getMainLooper(), it)
    },
) : RefCounted {
    /**
     * Creates a command queue using the requested render backend.
     *
     * @param renderBackend Preferred render backend. If Vulkan is requested below the minimum
     *    supported Android API level, or Vulkan native initialization fails, OpenGL may be used
     *    instead. Known compatibility issues can override this preference or restrict fallback.
     * @param tracingEnabled Whether native command server tracing should start enabled.
     * @throws RiveInitializationException If the command queue cannot be created.
     */
    @Throws(RiveInitializationException::class)
    constructor(
        renderBackend: RenderBackend = RenderBackend.OpenGL,
        tracingEnabled: Boolean = false,
    ) : this(
        resources = createNativeCommandQueueResources(
            renderBackend = renderBackend,
            bridge = CommandQueueJNIBridge(),
        ),
        tracingEnabled = tracingEnabled,
        deferredEnabled = false
    )

    /**
     * Creates a worker with optional background shader warmup.
     *
     * Warmup starts on the worker without waiting for compilation to finish. Creating the worker
     * ahead of its first draw gives compilation more time to complete. OpenGL requires driver
     * support for parallel shader compilation. Vulkan warms common target configurations and
     * supplements them as surfaces are created. Vulkan temporarily skips warmup on PowerVR GPUs.
     * This does not guarantee a stall-free first frame or precompile GPU Canvas shaders.
     *
     * @param precompileShaders Whether to start shader warmup. False preserves lazy compilation.
     * @param renderBackend Preferred backend, falling back to OpenGL if Vulkan cannot start.
     * @param tracingEnabled Whether native command server tracing should start enabled.
     * @throws RiveInitializationException If the worker cannot be created.
     */
    @Throws(RiveInitializationException::class)
    constructor(
        precompileShaders: Boolean,
        renderBackend: RenderBackend = RenderBackend.OpenGL,
        tracingEnabled: Boolean = false,
    ) : this(
        resources = createNativeCommandQueueResources(
            renderBackend = renderBackend,
            bridge = CommandQueueJNIBridge(),
        ),
        tracingEnabled = tracingEnabled,
        precompileShaders = precompileShaders,
    )

    /**
     * Creates a worker with optional GPU Canvas rendering and lazy shader compilation.
     *
     * @param renderBackend Preferred backend, falling back to OpenGL if Vulkan cannot start.
     * @param tracingEnabled Whether native command server tracing should start enabled.
     * @param enableGPUCanvas Whether this worker can render GPU Canvas content.
     * @throws RiveInitializationException If the worker cannot be created.
     */
    @ExperimentalDeferredRendering
    @Throws(RiveInitializationException::class)
    constructor(
        renderBackend: RenderBackend = RenderBackend.OpenGL,
        tracingEnabled: Boolean = false,
        enableGPUCanvas: Boolean,
    ) : this(renderBackend, tracingEnabled, enableGPUCanvas, precompileShaders = false)

    /**
     * Creates a command queue using the requested render backend, which can render GPU Canvas
     * content when [enableGPUCanvas] is true.
     *
     * GPU Canvas content draws through a deferred renderer, which does not improve rendering
     * performance yet. This constructor will be removed once every command queue can render GPU
     * Canvas content. Using this constructor requires opting into [ExperimentalDeferredRendering].
     *
     * @param renderBackend Preferred render backend. If Vulkan is requested below the minimum
     *    supported Android API level, or Vulkan native initialization fails, OpenGL is used
     *    instead.
     * @param tracingEnabled Whether native command server tracing should start enabled.
     * @param enableGPUCanvas Whether this command queue can render GPU Canvas content.
     * @param precompileShaders Whether to queue background warmup of common Rive draw shaders.
     *    Requires parallel compilation support on OpenGL and does not warm GPU Canvas shaders.
     *    Vulkan temporarily skips warmup on PowerVR GPUs.
     * @throws RiveInitializationException If the command queue cannot be created.
     */
    @ExperimentalDeferredRendering
    @Throws(RiveInitializationException::class)
    constructor(
        renderBackend: RenderBackend = RenderBackend.OpenGL,
        tracingEnabled: Boolean = false,
        enableGPUCanvas: Boolean,
        precompileShaders: Boolean,
    ) : this(
        resources = createNativeCommandQueueResources(
            renderBackend = renderBackend,
            bridge = CommandQueueJNIBridge(),
        ),
        tracingEnabled = tracingEnabled,
        deferredEnabled = enableGPUCanvas,
        precompileShaders = precompileShaders,
    )

    /**
     * Creates a command queue with injectable backend construction for unit tests.
     *
     * @param renderBackend Preferred backend for the command queue.
     * @param tracingEnabled Whether native command server tracing should start enabled.
     * @param bridge Native bridge mock used to start the command server without loading JNI.
     * @param sdkInt Android API level to use for backend selection.
     * @param requiresVulkan Whether a known driver defect prohibits OpenGL.
     * @param renderContextFactory Factory that creates the requested concrete render context.
     * @param precompileShaders Whether to queue shader warmup after successful backend startup.
     * @throws RiveInitializationException If no backend can start.
     */
    @VisibleForTesting
    internal constructor(
        renderBackend: RenderBackend,
        tracingEnabled: Boolean = false,
        bridge: CommandQueueBridge,
        sdkInt: Int = Build.VERSION.SDK_INT,
        requiresVulkan: Boolean = hasKnownOpenGLDriverIssue(),
        renderContextFactory: (RenderBackend) -> RenderContext,
        precompileShaders: Boolean = false,
    ) : this(
        resources = createNativeCommandQueueResources(
            renderBackend = renderBackend,
            bridge = bridge,
            sdkInt = sdkInt,
            requiresVulkan = requiresVulkan,
            renderContextFactory = renderContextFactory,
        ),
        tracingEnabled = tracingEnabled,
        deferredEnabled = false,
        precompileShaders = precompileShaders,
    )

    /**
     * Completes construction from resources that already passed native startup.
     *
     * Kotlin delegated constructors cannot wrap a `this(...)` call in fallback logic. The public
     * backend constructors therefore create the render context and native command queue first,
     * then delegate through this constructor so ownership transfers only after a backend succeeds.
     *
     * @param resources Render context, bridge, and native pointer produced by backend startup.
     * @param tracingEnabled Whether native draw/advance tracing should start enabled.
     * @param deferredEnabled Whether GPU Canvas rendering should be enabled.
     * @param precompileShaders Whether to queue shader warmup after startup.
     */
    // Used by the public renderBackend constructors' delegated this(...) calls.
    // Flagged as "unused" by the linter for an unknown reason.
    @Suppress("unused")
    private constructor(
        resources: NativeCommandQueueResources,
        tracingEnabled: Boolean,
        deferredEnabled: Boolean = false,
        precompileShaders: Boolean = false,
    ) : this(
        renderContext = resources.renderContext,
        bridge = resources.bridge,
        tracingEnabled = tracingEnabled,
        deferredEnabled = deferredEnabled,
        nativePointer = resources.nativePointer,
        precompileShaders = precompileShaders,
    )

    /**
     * Resources created before final [CommandQueue] construction.
     *
     * The bundle keeps the chosen render context paired with the bridge and native pointer created
     * from it so fallback can retry another backend before ownership reaches the main constructor.
     * By default, constructing this bundle allocates [nativePointer] immediately.
     *
     * @property renderContext Render context selected for the command queue.
     * @property bridge Native bridge used to create [nativePointer].
     * @property nativePointer Native command queue pointer created from [renderContext].
     */
    private data class NativeCommandQueueResources(
        val renderContext: RenderContext,
        val bridge: CommandQueueBridge,
        val nativePointer: Long = createNativeCommandQueue(renderContext, bridge),
    )

    companion object {
        /**
         * Maximum number of Rive components that can safely use this command queue instance
         * concurrently.
         */
        const val MAX_CONCURRENT_SUBSCRIBERS = 32

        /**
         * Timeout to log a warning if native shutdown has not completed, in seconds. This does not
         * affect the actual shutdown process.
         */
        private const val SHUTDOWN_WATCHDOG_TIMEOUT_SECONDS = 10L

        /** Monotonically increasing ID for naming shutdown threads and their watchdogs. */
        private val nextShutdownThreadID = AtomicLong()

        /**
         * Creates command queue resources for a requested render backend.
         *
         * This method owns public backend fallback policy: Vulkan is attempted only on supported
         * Android API levels, and OpenGL is retried if Vulkan native startup fails. Known compatibility
         * issues can override backend preferences and prohibit fallback.
         *
         * @param renderBackend Preferred backend for the command queue.
         * @param requiresVulkan Whether a known driver defect prohibits OpenGL.
         * @return Resources for the backend that successfully started.
         * @throws RiveInitializationException If no backend can start.
         */
        private fun createNativeCommandQueueResources(
            renderBackend: RenderBackend,
            bridge: CommandQueueBridge,
            sdkInt: Int = Build.VERSION.SDK_INT,
            requiresVulkan: Boolean = hasKnownOpenGLDriverIssue(),
            renderContextFactory: (RenderBackend) -> RenderContext = ::createRenderContext,
        ): NativeCommandQueueResources {
            if (requiresVulkan) {
                RiveLog.w(COMMAND_QUEUE_TAG) {
                    "Known driver compatibility issue requires Vulkan. OpenGL is disabled."
                }
                // Keep this outside the retry path: falling back would enter the crashing driver.
                return NativeCommandQueueResources(
                    renderContextFactory(RenderBackend.Vulkan),
                    bridge
                )
            }
            if (effectiveRenderBackend(renderBackend, sdkInt) == RenderBackend.OpenGL) {
                return NativeCommandQueueResources(
                    renderContextFactory(RenderBackend.OpenGL),
                    bridge
                )
            }

            val vulkanFailure = runCatching {
                NativeCommandQueueResources(
                    renderContextFactory(RenderBackend.Vulkan),
                    bridge
                )
            }.fold(
                onSuccess = { return it },
                onFailure = { it }
            )

            RiveLog.e(COMMAND_QUEUE_TAG) {
                "Failed to initialize Vulkan render backend, falling back to OpenGL: " +
                    vulkanFailure.message
            }

            return runCatching {
                NativeCommandQueueResources(
                    renderContextFactory(RenderBackend.OpenGL),
                    bridge
                )
            }.fold(
                onSuccess = { it },
                onFailure = { openGLFailure ->
                    openGLFailure.addSuppressed(vulkanFailure)
                    throw openGLFailure
                }
            )
        }

        private fun createRenderContext(renderBackend: RenderBackend): RenderContext =
            when (renderBackend) {
                RenderBackend.Vulkan -> RenderContextVulkan()
                RenderBackend.OpenGL -> RenderContextGL()
            }

        /**
         * Creates the native command queue and transfers [renderContext] ownership on success.
         *
         * If native startup fails, the Kotlin [CommandQueue] instance is never fully constructed,
         * so normal [release] cleanup cannot run. In that case this method closes [renderContext]
         * before rethrowing the startup failure.
         *
         * @param renderContext Render context passed to the native command server.
         * @param bridge Native bridge used to create the command queue.
         * @return The native command queue pointer.
         * @throws RiveInitializationException The original startup failure. If render context
         *    cleanup also fails, the cleanup failure is added as a suppressed exception.
         */
        private fun createNativeCommandQueue(
            renderContext: RenderContext,
            bridge: CommandQueueBridge,
        ): Long {
            try {
                return bridge.cppConstructor(renderContext.nativeObjectPointer)
            } catch (startupFailure: RiveInitializationException) {
                try {
                    renderContext.close()
                } catch (closeFailure: RiveShutdownException) {
                    startupFailure.addSuppressed(closeFailure)
                }
                throw startupFailure
            }
        }

        /**
         * Creates the exception that the deprecated `getDefaultViewModelInfo` functions throw for
         * an artboard without a default view model, with the message they threw before.
         */
        internal fun noDefaultViewModelException(): RiveArtboardException = RiveArtboardException(
            "Artboard error: Could not find default view model for artboard when getting " +
                "default view model info"
        )
    }

    /**
     * Used to signal the shutdown watchdog thread that it can stop watching. Also used by tests to
     * verify shutdown completed as expected.
     */
    private val shutdownComplete = CountDownLatch(1)
    private val cppPointer = RCPointer(
        nativePointer,
        COMMAND_QUEUE_TAG,
        ::dispose
    )
    private var listeners = bridge.cppCreateListeners(cppPointer.pointer, this)

    init {
        setTracingEnabled(tracingEnabled)
        setDeferredEnabled(deferredEnabled)
        if (precompileShaders) {
            bridge.cppPrecompileShaders(cppPointer.pointer)
        }
    }

    /**
     * Cleanup to be performed when the ref count reaches 0.
     *
     * Any pending continuations are canceled to avoid callers hanging indefinitely.
     *
     * Native teardown is asynchronous from the caller's perspective. [CommandQueueBridge.cppDelete]
     * disconnects and joins the command server thread, so it runs on a named daemon shutdown
     * thread instead of the releasing thread, ensuring it does not block the caller.
     *
     * Listener and render context cleanup run on that same shutdown thread after the native join
     * completes because the command server can still use those resources while it is draining.
     *
     * A short-lived watchdog thread observes the shutdown latch and logs if native teardown takes
     * unusually long, without adding another synchronous wait to release.
     */
    private fun dispose(cppPointer: Long) {
        synchronized(messageDeliveryLock) {
            if (messageHandlerDelegate.isInitialized()) {
                messageHandler.removeCallbacksAndMessages(
                    null
                )
            }
            messagePending = false
        }
        cancelPendingContinuations()
        stateMachineSettlingStore.clear()
        focusStateStore.clear()
        pointerLockWishes.values.forEach { it.value = null }
        pointerLockWishes.clear()
        // Final release may occur from any thread. Serialize semantic-tree cleanup with
        // main-thread diff application and access without blocking asynchronous worker shutdown.
        val mainDispatcher = Dispatchers.Main.immediate
        if (mainDispatcher.isDispatchNeeded(EmptyCoroutineContext)) {
            mainDispatcher.dispatch(EmptyCoroutineContext) { semanticTrees.clear() }
        } else {
            semanticTrees.clear()
        }

        val shutdownThreadID = nextShutdownThreadID.getAndIncrement()
        val shutdownThreadName = "RiveWorkerShutdown-$shutdownThreadID"
        val shutdownThread = Thread({
            val startTimeNs = System.nanoTime()
            try {
                RiveLog.d(COMMAND_QUEUE_TAG) {
                    "Starting command queue native shutdown on $shutdownThreadName"
                }
                bridge.cppDelete(cppPointer)
            } catch (t: Throwable) {
                RiveLog.e(COMMAND_QUEUE_TAG, t) {
                    "Command queue native shutdown failed. " +
                        "Listener and render context cleanup skipped."
                }
                shutdownComplete.countDown()
                return@Thread
            }

            // The command server has joined and its files are gone; release their grants.
            fileGrantSets.values.forEach(RiveRuntimeExtensions::destroyGrantSet)
            fileGrantSets.clear()

            try {
                listeners.close()
                renderContext.close()
            } catch (e: RiveShutdownException) {
                // This is a plain thread, so an uncaught exception would crash the app. A lost
                // render context can make EGL teardown fail, so log the failure instead.
                RiveLog.e(COMMAND_QUEUE_TAG, e) {
                    "Render context cleanup failed during command queue shutdown"
                }
            } finally {
                shutdownComplete.countDown()
            }
            val durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTimeNs)
            RiveLog.d(COMMAND_QUEUE_TAG) {
                "Command queue native shutdown completed in ${durationMs}ms"
            }
        }, shutdownThreadName)

        Thread({
            if (!shutdownComplete.await(SHUTDOWN_WATCHDOG_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                RiveLog.w(COMMAND_QUEUE_TAG) {
                    "Command queue native shutdown is taking unusually long and has not " +
                        "completed after ${SHUTDOWN_WATCHDOG_TIMEOUT_SECONDS}s"
                }
            }
        }, "$shutdownThreadName-Watchdog").also {
            it.isDaemon = true
            it.start()
        }

        shutdownThread.isDaemon = true
        shutdownThread.start()
    }

    /**
     * Ensures this command queue still has at least one owning reference.
     *
     * The reference count reaches zero synchronously on final release, before asynchronous native
     * shutdown completes. That zero count is therefore the authoritative point at which public
     * command queue operations must stop, rather than the later native-shutdown state.
     *
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun checkOpen() {
        if (cppPointer.refCount <= 0) {
            throw RiveResourceClosedException("RiveWorker is disposed")
        }
    }

    /**
     * Returns the native command queue pointer after verifying that the command queue has not been
     * disposed.
     *
     * @return The open native command queue pointer.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    private fun requireNativePointer(): Long {
        checkOpen()
        return cppPointer.pointer
    }

    // Implement the RefCounted interface by delegating to cppPointer.
    @Throws(RiveResourceClosedException::class)
    override fun acquire(source: String) {
        checkOpen()
        cppPointer.acquire(source)
    }

    /**
     * Releases one owning reference.
     *
     * @param source A string identifying the owner releasing its reference.
     * @param reason An optional explanation for the release.
     * @throws RiveResourceClosedException If this command queue has already been disposed.
     * @throws IllegalStateException If called from the command server thread.
     */
    @Throws(RiveResourceClosedException::class, IllegalStateException::class)
    override fun release(source: String, reason: String) {
        val nativePointer = requireNativePointer()
        check(!bridge.isCurrentThreadCommandServer(nativePointer)) {
            "CommandQueue.release() cannot be called from the command server thread as then it " +
                "may attempt to join itself. Source: $source. Reason: $reason"
        }
        cppPointer.release(source, reason)
    }

    /**
     * Submits cleanup while holding a temporary owning reference, or skips it after final release.
     *
     * Compose recomposer cancellation can close files before dependent artboards, state machines,
     * and VMIs. Once the last worker reference is released, native shutdown owns their remaining
     * server resources, so late cleanup must not submit commands to the disconnected worker.
     *
     * Checking whether the worker is disposed before submitting is insufficient: final release
     * may happen on another thread between the check and JNI submission. Atomic acquisition either
     * prevents final release until [cleanup] returns, or observes that shutdown already won.
     * The reference protects submission, not native completion; queued deletion precedes the
     * disconnect command triggered by the matching release. It is also released if [cleanup] throws.
     *
     * Only native cleanup belongs in [cleanup]. Kotlin-side cleanup must still run when skipped.
     * This does not relax checks on operational calls or unbalanced owning-reference releases.
     * Like [release], this must not be called from the command-server thread.
     *
     * @param cleanup Synchronous cleanup submission; must not retain work for later execution.
     */
    internal fun withCleanupReference(cleanup: () -> Unit) {
        if (!cppPointer.tryAcquire("Resource cleanup")) return
        try {
            cleanup()
        } finally {
            release("Resource cleanup", "Cleanup submitted")
        }
    }

    override val refCount: Int
        get() = cppPointer.refCount
    override val isDisposed: Boolean
        get() = cppPointer.isDisposed

    /**
     * Blocks the calling thread until asynchronous native shutdown completes or [timeoutMillis]
     * elapses.
     *
     * This is only for tests that must assert post-join cleanup such as listener and render-context
     * disposal.
     *
     * @param timeoutMillis Maximum time to block the caller.
     * @return `true` if shutdown completed before the timeout, otherwise `false`.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun awaitShutdown(timeoutMillis: Long): Boolean =
        shutdownComplete.await(timeoutMillis, TimeUnit.MILLISECONDS)

    /**
     * Enables or disables native command server tracing for draw and advance work.
     *
     * This setting applies to the entire command queue and takes effect for subsequent draw/advance
     * calls.
     *
     * @param enabled Whether tracing should be enabled.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setTracingEnabled(enabled: Boolean) {
        bridge.cppSetTracingEnabled(requireNativePointer(), enabled)
    }

    /**
     * Private because the mode must be fixed before any file loads; files import through the
     * mode's factory and cannot switch afterwards.
     */
    private fun setDeferredEnabled(enabled: Boolean) {
        bridge.cppSetDeferredEnabled(cppPointer.pointer, enabled)
    }

    /**
     * Tie this command queue's lifetime to a LifecycleOwner. This will call [release] when the
     * owner's lifecycle reaches DESTROYED. Returns an [AutoCloseable] that can be used to manually
     * release early; calling it is idempotent.
     *
     * Also manages the audio engine start/stop state by acquiring a reference when the lifecycle is
     * "resumed" and releasing when "paused" or destroyed.
     *
     * Typical usage from an Activity or Fragment:
     *
     * val cq = CommandQueue().also { it.withLifecycle(this, "MyActivity") }
     *
     * ⚠️ Do not use this with a command queue created with [rememberRiveWorker]. A command queue
     * created with that method has its lifecycle managed by the Composable's lifecycle.
     *
     * @param owner The LifecycleOwner to tie this command queue's lifetime to, such as an Activity
     *    or Fragment.
     * @param source A string indicating the source of the acquisition, for logging purposes, e.g.
     *    "MyActivity".
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun withLifecycle(owner: LifecycleOwner, source: String): AutoCloseable {
        checkOpen()
        lateinit var onClose: CloseOnce // lateinit to break circular reference
        var audioAcquired = false
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                if (!audioAcquired) {
                    AudioEngine.acquire()
                    audioAcquired = true
                }
            }

            override fun onPause(owner: LifecycleOwner) {
                if (audioAcquired) {
                    AudioEngine.release()
                    audioAcquired = false
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                onClose.close()
            }
        }
        onClose = CloseOnce("CommandQueue (withLifecycle)") {
            owner.lifecycle.removeObserver(observer)
            if (audioAcquired) {
                AudioEngine.release()
                audioAcquired = false
            }
            release(source, "Closed by withLifecycle")
        }
        owner.lifecycle.addObserver(observer)
        // If already RESUMED, acquire immediately since the callback won't fire
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            AudioEngine.acquire()
            audioAcquired = true
        }
        return onClose
    }

    /** Durable settled state for state machines owned by this command queue. */
    private val stateMachineSettlingStore = settlingStore ?: StateMachineSettlingStore {
        nextRequestID.getAndIncrement()
    }

    /** Durable focus state for state machines owned by this command queue. */
    private val focusStateStore = FocusStateStore {
        nextRequestID.getAndIncrement()
    }

    /** The pointer each observed state machine wants locked, as [pollMessages] last heard. */
    private val pointerLockWishes = ConcurrentHashMap<StateMachineHandle, MutableStateFlow<Int?>>()

    /** Held while a focus-changing command is submitted and recorded; see [submitFocusCommand]. */
    private val focusCommandLock = Any()

    /** Semantic trees maintained per state machine handle. */
    private val semanticTrees = mutableMapOf<Long, SemanticTreeModel>()

    /**
     * Returns the semantic tree model for the given state machine. The model is lazily created and
     * updated from JNI semantic diff callbacks. The model and its contents are confined to the
     * Android main thread.
     *
     * @param stateMachineHandle State machine whose semantic tree should be returned.
     * @return The maintained semantic tree for [stateMachineHandle].
     */
    @MainThread
    fun semanticTree(stateMachineHandle: StateMachineHandle): SemanticTreeModel =
        semanticTrees.getOrPut(stateMachineHandle.handle) { SemanticTreeModel() }

    /**
     * Emits a state-machine handle when the worker accepts a transition to its render-idle settled
     * state.
     *
     * This is a compatibility shim for code compiled against Rive 11.7 and earlier. It is backed
     * by the same generational settling store used internally, so callbacks from before the latest
     * unsettled boundary are rejected before they can be emitted. The flow is still a transient
     * event stream: a state machine may become active again before a collector reacts.
     *
     * Settled does not mean stopped, finished, or that an animation reached an authored terminal
     * state. A state machine may settle temporarily between transitions, or may never settle at
     * all. Use a data-binding trigger for authored completion signals.
     *
     * New code must not depend on this flow. It will be removed in 12.0.
     */
    @Deprecated(
        "settledFlow is a compatibility shim and will be removed in 12.0. Settled does not mean " +
            "stopped or finished; use a data-binding trigger for authored completion signals."
    )
    val settledFlow: SharedFlow<StateMachineHandle> =
        stateMachineSettlingStore.acceptedSettlements

    /**
     * Whether this worker currently owns a semantic tree for [stateMachineHandle].
     *
     * @param stateMachineHandle State machine whose semantic-tree ownership should be checked.
     * @return `true` when the worker currently maintains a tree for the handle.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    @MainThread
    internal fun hasSemanticTree(stateMachineHandle: StateMachineHandle): Boolean =
        semanticTrees.containsKey(stateMachineHandle.handle)

    /**
     * Contains the data associated with a property update event.
     *
     * @param handle The handle of the ViewModelInstance that the property belongs to.
     * @param propertyPath The path to the property that was updated.
     * @param value The new value of the property.
     */
    data class PropertyUpdate<T>(
        val handle: ViewModelInstanceHandle,
        val propertyPath: String,
        val value: T,
    )

    private val _numberPropertyFlow = MutableSharedFlow<PropertyUpdate<Float>>(
        replay = 0,
        extraBufferCapacity = MAX_CONCURRENT_SUBSCRIBERS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Hot flow that emits when any number property is updated. */
    val numberPropertyFlow: SharedFlow<PropertyUpdate<Float>> = _numberPropertyFlow

    private val _stringPropertyFlow = MutableSharedFlow<PropertyUpdate<String>>(
        replay = 0,
        extraBufferCapacity = MAX_CONCURRENT_SUBSCRIBERS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Hot flow that emits when any string property is updated. */
    val stringPropertyFlow: SharedFlow<PropertyUpdate<String>> = _stringPropertyFlow

    private val _booleanPropertyFlow = MutableSharedFlow<PropertyUpdate<Boolean>>(
        replay = 0,
        extraBufferCapacity = MAX_CONCURRENT_SUBSCRIBERS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Hot flow that emits when any boolean property is updated. */
    val booleanPropertyFlow: SharedFlow<PropertyUpdate<Boolean>> = _booleanPropertyFlow

    private val _enumPropertyFlow = MutableSharedFlow<PropertyUpdate<String>>(
        replay = 0,
        extraBufferCapacity = MAX_CONCURRENT_SUBSCRIBERS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Hot flow that emits when any enum property is updated. */
    val enumPropertyFlow: SharedFlow<PropertyUpdate<String>> = _enumPropertyFlow

    private val _colorPropertyFlow = MutableSharedFlow<PropertyUpdate<Int>>(
        replay = 0,
        extraBufferCapacity = MAX_CONCURRENT_SUBSCRIBERS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Hot flow that emits when any color property is updated. */
    val colorPropertyFlow: SharedFlow<PropertyUpdate<Int>> = _colorPropertyFlow

    private val _triggerPropertyFlow = MutableSharedFlow<PropertyUpdate<Unit>>(
        replay = 0,
        extraBufferCapacity = MAX_CONCURRENT_SUBSCRIBERS,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Hot flow that emits when any trigger property is fired. */
    val triggerPropertyFlow: SharedFlow<PropertyUpdate<Unit>> = _triggerPropertyFlow

    private val _renderContextStatus = MutableStateFlow(RenderContextStatus.Ready)

    /**
     * Whether this worker can render, or has lost the GPU device or context it renders with.
     *
     * A render context can be lost when the GPU driver resets or fails. After that, this worker
     * skips every draw to a surface, so its Rive instances stop updating, and [drawToBuffer] throws
     * [RiveDrawToBufferException]. The `Rive` composable and `RiveCanvasSession` stop their frame
     * loops on their own. Release this worker, then create a new one and load your files again.
     *
     * Currently the status only changes from [RenderContextStatus.Ready] to
     * [RenderContextStatus.Lost], and never changes back. Rive detects the loss when this worker
     * next draws, and updates the status when its message is delivered. Rive can miss a loss in
     * two cases: when the loss first shows up while Rive prepares a new or resized surface, and on
     * OpenGL, when the driver reports the loss in a way Rive does not recognize.
     */
    val renderContextStatus: StateFlow<RenderContextStatus> = _renderContextStatus.asStateFlow()

    init {
        RiveLog.d(COMMAND_QUEUE_TAG) { "Creating command queue" }
    }

    /**
     * Compatibility no-op. Worker messages are delivered automatically for its entire lifetime.
     *
     * Returns immediately, even if this worker is disposed. Code after this call or in a surrounding
     * `finally` block no longer waits for [lifecycle] to be destroyed. Tie worker cleanup, such as
     * releasing its owning reference, to the lifecycle or owning component instead of this call's
     * completion.
     *
     * @param lifecycle Ignored. Message delivery is independent of the UI lifecycle.
     * @param ticker Ignored. Message delivery no longer waits for frames.
     */
    @Deprecated("Workers deliver messages automatically. Remove this call.")
    @Suppress("UNUSED_PARAMETER")
    suspend fun beginPolling(lifecycle: Lifecycle, ticker: FrameTicker = ChoreographerFrameTicker) =
        Unit

    /** Serializes notification enqueueing with final release, including release off Main. */
    private val messageDeliveryLock = Any()
    private var messagePending = false
    private var messageDeliveryPaused = false
    private val messageHandlerDelegate = lazy {
        messageHandlerFactory { _ ->
            synchronized(messageDeliveryLock) {
                // Clear before draining so messages arriving during callbacks schedule another batch.
                messagePending = false
            }
            if (!messageDeliveryPaused) drainMessages()
            true
        }
    }
    private val messageHandler by messageHandlerDelegate

    /**
     * Schedules one main-thread drain for any number of native notifications.
     *
     * Called on the command server after a batch produces messages. Only scheduling happens here,
     * never callback delivery. The lock prevents enqueueing after disposal removes pending messages.
     */
    @Keep
    @JvmName("onMessagesAvailable")
    internal fun onMessagesAvailable() {
        synchronized(messageDeliveryLock) {
            // Final release zeros the count before disposal cancels messages. isDisposed is only
            // set after disposal returns, so it cannot prevent enqueueing during that cleanup.
            if (refCount <= 0 || messagePending || messageDeliveryPaused) return
            messagePending = true
            val message = Message.obtain(messageHandler, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                message.isAsynchronous = true
            }
            if (!messageHandler.sendMessage(message)) messagePending = false
        }
    }

    /**
     * Controls delivery for tests that inspect intermediate Compose states before native replies.
     *
     * @param paused Whether to defer automatic delivery. Resuming schedules any accumulated replies.
     */
    @MainThread
    @VisibleForTesting
    internal fun setMessageDeliveryPaused(paused: Boolean) {
        synchronized(messageDeliveryLock) {
            messageDeliveryPaused = paused
        }
        if (!paused) onMessagesAvailable()
    }

    /**
     * Synchronously delivers the currently queued messages on the Android main thread.
     *
     * Automatic delivery makes this unnecessary. Retained for callers that depend on synchronous
     * delivery of callbacks already queued when this method begins.
     *
     * @throws RiveResourceClosedException If this worker has been disposed.
     * @throws IllegalStateException If called off the Android main thread.
     */
    @Deprecated("Workers deliver messages automatically. Remove manual polling when possible.")
    @MainThread
    @Throws(RiveResourceClosedException::class, IllegalStateException::class)
    fun pollMessages() {
        if (!drainMessages()) {
            throw RiveResourceClosedException("RiveWorker is disposed")
        }
    }

    /**
     * Synchronously delivers queued messages while holding a temporary worker reference.
     *
     * @return false if final release prevents acquiring a reference, otherwise true.
     * @throws IllegalStateException If called off the Android main thread.
     */
    @MainThread
    private fun drainMessages(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "CommandQueue.pollMessages must be called on the main thread."
        }
        // A callback can release this worker's last owning reference, for example to recover from a
        // lost render context. Native shutdown would then delete the queue and its listeners while
        // they are still delivering messages, so hold a reference until the drain returns. These
        // frequent temporary references are not logged.
        if (!cppPointer.tryAcquire("Poll messages", logged = false)) {
            return false
        }
        try {
            traceSection("Rive/PollMessages") {
                bridge.cppPollMessages(cppPointer.pointer)
            }
        } finally {
            cppPointer.release("Poll messages", reason = "", logged = false)
        }
        return true
    }

    /**
     * Callback when the command server reports that the render context was lost. Delivered by
     * [pollMessages] on the main thread. Does nothing after this command queue is disposed.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onRenderContextLost")
    internal fun onRenderContextLost() {
        if (isDisposed) return
        _renderContextStatus.value = RenderContextStatus.Lost
    }

    /**
     * Create a Rive rendering surface for Rive to draw into.
     *
     * ⚠️ The returned surface must be [closed][RiveSurface.close] when no longer needed.
     *
     * OpenGL acquires the native window here and connects EGL on the worker at the first draw.
     *
     * @param surface Owned Android surface source. This command queue takes ownership and closes it
     *    if surface creation fails or when the created [RiveSurface] is destroyed on the command
     *    server thread.
     * @return A [RiveSurface] that can be used for rendering.
     * @throws RiveRenderException If the underlying Android or backend surface cannot be created.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveRenderException::class, RiveResourceClosedException::class)
    fun createRiveSurface(surface: CloseableSurface): RiveSurface = try {
        renderContext.createSurface(surface, nextDrawKey(), this)
    } catch (e: Throwable) {
        // Do not leak the Android resources if surface creation fails.
        surface.close()
        throw e
    }

    /**
     * Create an off-screen image surface for rendering to a buffer.
     *
     * ⚠️ The returned surface must be [closed][RiveSurface.close] when no longer needed.
     *
     * Uses the concrete render context to create an appropriate surface for the backend.
     *
     * @param width The width of the image surface in pixels.
     * @param height The height of the image surface in pixels.
     * @return A [RiveSurface] that can be used for off-screen rendering.
     * @throws IllegalArgumentException If [width] or [height] is not positive.
     * @throws RiveRenderException If the backend cannot create an off-screen surface.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(
        IllegalArgumentException::class,
        RiveRenderException::class,
        RiveResourceClosedException::class
    )
    fun createImageSurface(width: Int, height: Int): RiveSurface =
        renderContext.createImageSurface(width, height, nextDrawKey(), this)

    /**
     * Destroy a Rive rendering surface. The surface will not be valid for use after this call.
     *
     * [RiveSurface.close] is safe to call directly and schedules ordered disposal on this surface's
     * owning command queue.
     *
     * @param surface The [RiveSurface] to destroy.
     * @throws RiveIncompatibleResourceException If [surface] is owned by another command queue.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @deprecated Call [RiveSurface.close] directly. This method will be removed in 12.0.
     */
    @Deprecated(
        "Call RiveSurface.close() directly. This method will be removed in 12.0.",
        ReplaceWith("surface.close()")
    )
    @Throws(RiveIncompatibleResourceException::class, RiveResourceClosedException::class)
    fun destroyRiveSurface(surface: RiveSurface) {
        checkOpen()
        surface.requireOwnedBy(this)
        surface.close()
    }

    private fun nextDrawKey() = DrawKey(bridge.cppCreateDrawKey(requireNativePointer()))

    /**
     * Callback when there is any error on a file operation. Any matching continuation is resumed
     * with a [RiveFileException] containing the specific error.
     *
     * @param requestID The request ID for the original operation, used to complete the
     *    continuation.
     * @param error The error message.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFileError")
    internal fun onFileError(requestID: Long, error: String) {
        RiveLog.e(COMMAND_QUEUE_TAG) { "File error for request $requestID: $error" }
        failNativeRequest(requestID, RiveFileException("File error: $error"))
    }

    /**
     * Callback when there is any error on an artboard operation. Any matching continuation is
     * resumed with a [RiveArtboardException] containing the specific error.
     *
     * @param requestID The request ID for the original operation, used to complete the
     *    continuation.
     * @param error The error message.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onArtboardError")
    internal fun onArtboardError(requestID: Long, error: String) {
        RiveLog.e(COMMAND_QUEUE_TAG) { "Artboard error for request $requestID: $error" }
        failNativeRequest(requestID, RiveArtboardException("Artboard error: $error"))
    }

    /**
     * Callback when there is any error on a state machine operation. Any matching continuation is
     * resumed with a [RiveStateMachineException] containing the specific error.
     *
     * @param requestID The request ID for the original operation, used to complete the
     *    continuation.
     * @param error The error message.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onStateMachineError")
    internal fun onStateMachineError(requestID: Long, error: String) {
        RiveLog.e(COMMAND_QUEUE_TAG) { "State machine error for request $requestID: $error" }
        failNativeRequest(
            requestID,
            RiveStateMachineException("State machine error: $error")
        )
    }

    /**
     * Callback when there is any error on a view model instance operation. Any matching
     * continuation is resumed with a [RiveViewModelInstanceException] containing the specific
     * error.
     *
     * @param requestID The request ID for the original operation, used to complete the
     *    continuation.
     * @param error The error message.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelInstanceError")
    internal fun onViewModelInstanceError(requestID: Long, error: String) {
        RiveLog.e(COMMAND_QUEUE_TAG) { "View model instance error for request $requestID: $error" }
        failNativeRequest(
            requestID,
            RiveViewModelInstanceException("View model instance error: $error")
        )
    }

    /**
     * Loads a Rive file and suspends until the command server confirms the load.
     *
     * If the coroutine is cancelled after submission, the provisional file is deleted in command
     * order so a later successful load cannot orphan it.
     *
     * @param bytes The bytes of the Rive file to load.
     * @param deferDecoding Whether eligible file contents decode on first use instead of at import.
     * @return A [FileHandle] that represents the loaded Rive file.
     * @throws RiveFileException If the file could not be loaded.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun loadFile(bytes: ByteArray, deferDecoding: Boolean = false): FileHandle =
        suspendNativeResourceRequest(::deleteFile) { requestID ->
            FileHandle(bridge.cppLoadFile(requireNativePointer(), requestID, bytes, deferDecoding))
        }

    /**
     * Loads a Rive file whose scripts may call the named Rive Runtime Extensions, and suspends
     * until the command server confirms the load.
     *
     * The extensions must be registered first with [RiveRuntimeExtensions.register]. The grant
     * lasts until the file is deleted with [deleteFile].
     *
     * @param bytes The bytes of the Rive file to load.
     * @param deferDecoding Whether eligible file contents decode on first use instead of at import.
     * @param runtimeExtensionGrants Names of the runtime extensions (e.g. `"rive.battery"`) granted
     *    to this file's scripts. An empty list behaves like [loadFile] without grants.
     * @return A [FileHandle] that represents the loaded Rive file.
     * @throws RiveRuntimeExtensionException If [runtimeExtensionGrants] is non-empty and this build
     *    does not include the AnimaScript (WASM) scripting VM.
     * @throws RiveFileException If the file could not be loaded.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveRuntimeExtensionException::class,
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun loadFile(
        bytes: ByteArray,
        deferDecoding: Boolean,
        runtimeExtensionGrants: List<String>,
    ): FileHandle {
        if (runtimeExtensionGrants.isEmpty()) return loadFile(bytes, deferDecoding)
        val pointer = requireNativePointer()
        val grantSetId = RiveRuntimeExtensions.createGrantSet(runtimeExtensionGrants)
        // Whoever claims the grant set first owns it: the submitted file (released by
        // deleteFile, which also performs cancellation cleanup) or this function's failure path.
        val claimed = AtomicBoolean(false)
        val submittedHandle = AtomicLong(0L)
        return try {
            suspendNativeResourceRequest(::deleteFile) { requestID ->
                // If the caller already gave up, load without grants; the result is deleted.
                val grants = if (claimed.compareAndSet(false, true)) grantSetId else 0
                val handle = bridge.cppLoadFileWithRuntimeExtensionGrants(
                    pointer,
                    requestID,
                    bytes,
                    deferDecoding,
                    grants
                )
                if (grants != 0) {
                    fileGrantSets[handle] = grants
                    submittedHandle.set(handle)
                }
                FileHandle(handle)
            }
        } catch (t: Throwable) {
            if (claimed.compareAndSet(false, true)) {
                // Never submitted, so nothing else references the grant set.
                RiveRuntimeExtensions.destroyGrantSet(grantSetId)
            } else if (t !is CancellationException) {
                // A failed import has already been processed by the server, so no script uses
                // the grant set. Release it unless deleteFile already did.
                val handle = submittedHandle.get()
                if (handle == 0L || fileGrantSets.remove(handle) != null) {
                    RiveRuntimeExtensions.destroyGrantSet(grantSetId)
                }
            }
            // On cancellation after submission, deleteFile releases the file and its grants.
            throw t
        }
    }

    /**
     * Callback when a Rive file is loaded successfully, from [loadFile].
     *
     * @param requestID The request ID used when loading the file, used to complete the
     *    continuation.
     * @param fileHandle The handle of the loaded file.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFileLoaded")
    internal fun onFileLoaded(requestID: Long, fileHandle: FileHandle) {
        resumeResourceRequest(requestID, fileHandle)
    }

    /**
     * Counterpart to [loadFile] to free the resources associated to the file handle.
     *
     * This method is idempotent; calling it multiple times with the same file handle has no
     * additional effect.
     *
     * @param fileHandle The handle of the file to delete.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun deleteFile(fileHandle: FileHandle) {
        val pointer = requireNativePointer()
        bridge.cppDeleteFile(pointer, nextRequestID.getAndIncrement(), fileHandle.handle)
        // Released on the command server after the deletion queued above.
        fileGrantSets.remove(fileHandle.handle)?.let { grantSetId ->
            bridge.cppReleaseRuntimeExtensionGrants(pointer, grantSetId)
        }
    }

    /**
     * Runtime extension grant sets owned by loaded files, keyed by file handle. Entries are added
     * by [loadFile] with grants and released by [deleteFile] or command queue disposal.
     */
    private val fileGrantSets = ConcurrentHashMap<Long, Int>()

    /**
     * Query the file for available artboard names. Returns on [onArtboardsListed].
     *
     * @param fileHandle The handle of the file to query.
     * @return A list of artboard names in the file.
     * @throws RiveFileException If the file operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getArtboardNames(fileHandle: FileHandle): List<String> =
        suspendNativeRequest { requestID ->
            bridge.cppGetArtboardNames(
                requireNativePointer(),
                requestID,
                fileHandle.handle
            )
        }

    /**
     * Callback when the artboard names are listed, from [getArtboardNames].
     *
     * @param requestID The request ID used when querying the artboard names, used to complete the
     *    continuation.
     * @param names The list of artboard names in the file.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onArtboardsListed")
    internal fun onArtboardsListed(requestID: Long, names: List<String>) {
        (pendingContinuations.remove(requestID) as? Continuation<List<String>>)?.resume(names)
    }

    /**
     * Query the file for its exported file assets. Returns on [onFileAssetsListed].
     *
     * @param fileHandle The handle of the file to query.
     * @return Metadata for every file asset exported in the file.
     * @throws RiveFileException If the file operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getFileAssets(fileHandle: FileHandle): List<RiveFileAsset> =
        suspendNativeRequest { requestID ->
            bridge.cppGetFileAssets(
                requireNativePointer(),
                requestID,
                fileHandle.handle
            )
        }

    /**
     * Callback when file assets are listed, from [getFileAssets].
     *
     * @param requestID The request ID used when querying file assets, used to complete the
     *    continuation.
     * @param assets Metadata for the file's exported assets.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFileAssetsListed")
    internal fun onFileAssetsListed(requestID: Long, assets: List<RiveFileAsset>) {
        (pendingContinuations.remove(requestID) as? Continuation<List<RiveFileAsset>>)?.resume(
            assets
        )
    }

    /**
     * Query the artboard for available state machine names. Returns on [onStateMachinesListed].
     *
     * @param artboardHandle The handle of the artboard to query.
     * @return A list of state machine names in the artboard.
     * @throws RiveArtboardException If the artboard operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getStateMachineNames(artboardHandle: ArtboardHandle): List<String> =
        suspendNativeRequest { requestID ->
            bridge.cppGetStateMachineNames(
                requireNativePointer(),
                requestID,
                artboardHandle.handle
            )
        }

    /**
     * Callback when the state machine names are listed, from [getStateMachineNames].
     *
     * @param requestID The request ID used when querying the state machine names, used to complete
     *    the continuation.
     * @param names The list of state machine names in the artboard.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onStateMachinesListed")
    internal fun onStateMachinesListed(requestID: Long, names: List<String>) {
        (pendingContinuations.remove(requestID) as? Continuation<List<String>>)?.resume(names)
    }

    /**
     * Query the artboard's current dimensions. Returns on [onArtboardSizeReceived].
     *
     * @param artboardHandle The handle of the artboard to query.
     * @return The width and height in artboard coordinates.
     * @throws RiveArtboardException If the artboard cannot be found.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the query completes.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getArtboardSize(artboardHandle: ArtboardHandle): ArtboardSize =
        suspendNativeRequest { requestID ->
            bridge.cppGetArtboardSize(requireNativePointer(), requestID, artboardHandle.handle)
        }

    /** Completes [requestID] with the artboard's current [width] and [height]. */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onArtboardSizeReceived")
    internal fun onArtboardSizeReceived(requestID: Long, width: Float, height: Float) {
        (pendingContinuations.remove(requestID) as? Continuation<ArtboardSize>)?.resume(
            ArtboardSize(width, height)
        )
    }

    /**
     * Query the current volume multiplier for an artboard. Returns on
     * [onArtboardVolumeReceived].
     *
     * @param artboardHandle The handle of the artboard to query.
     * @return The current artboard volume multiplier.
     * @throws RiveArtboardException If the artboard operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getArtboardVolume(artboardHandle: ArtboardHandle): Float =
        suspendNativeRequest { requestID ->
            bridge.cppGetArtboardVolume(
                requireNativePointer(),
                requestID,
                artboardHandle.handle
            )
        }

    /**
     * Callback when the artboard volume is received, from [getArtboardVolume].
     *
     * @param requestID The request ID used when querying the artboard volume, used to complete
     *    the continuation.
     * @param volume The current artboard volume multiplier.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onArtboardVolumeReceived")
    internal fun onArtboardVolumeReceived(requestID: Long, volume: Float) {
        (pendingContinuations.remove(requestID) as? Continuation<Float>)?.resume(volume)
    }

    /**
     * Query the default view model info for an artboard. Returns on
     * [onDefaultViewModelInfoReceived] or [onNoDefaultViewModel].
     *
     * The `OrNull` suffix is temporary. This method will be renamed to
     * `getDefaultViewModelInfo` in 12.0 when the throwing method is removed.
     *
     * @param fileHandle The handle of the file containing the artboard.
     * @param artboardHandle The handle of the artboard to query.
     * @return The default view model info, or null if the artboard has no default view model.
     * @throws RiveArtboardException If the artboard operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getDefaultViewModelInfoOrNull(
        fileHandle: FileHandle,
        artboardHandle: ArtboardHandle,
    ): DefaultViewModelInfo? = suspendNativeRequest { requestID ->
        bridge.cppGetDefaultViewModelInfo(
            requireNativePointer(),
            requestID,
            fileHandle.handle,
            artboardHandle.handle
        )
    }

    /**
     * Query the default view model info for an artboard.
     *
     * @param fileHandle The handle of the file containing the artboard.
     * @param artboardHandle The handle of the artboard to query.
     * @return A [DefaultViewModelInfo] containing the view model name and view model instance
     *    name.
     * @throws RiveArtboardException If the artboard has no default view model, or if the request
     *    fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     * @deprecated Use [getDefaultViewModelInfoOrNull]. This throwing implementation will be
     *    removed in 12.0, when [getDefaultViewModelInfoOrNull] will be renamed to
     *    `getDefaultViewModelInfo` and return null for an artboard without a default view model.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    @Deprecated(
        "Use getDefaultViewModelInfoOrNull. This throwing implementation will be removed in " +
            "12.0, when getDefaultViewModelInfoOrNull will be renamed to getDefaultViewModelInfo " +
            "and return null for an artboard without a default view model."
    )
    suspend fun getDefaultViewModelInfo(
        fileHandle: FileHandle,
        artboardHandle: ArtboardHandle,
    ): DefaultViewModelInfo = getDefaultViewModelInfoOrNull(fileHandle, artboardHandle)
        ?: throw noDefaultViewModelException()

    /**
     * Callback when the default view model info is received, from
     * [getDefaultViewModelInfoOrNull].
     *
     * @param requestID The request ID used when querying, used to complete the continuation.
     * @param viewModelName The name of the default view model for the artboard.
     * @param instanceName The name of the default view model instance for the artboard.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onDefaultViewModelInfoReceived")
    internal fun onDefaultViewModelInfoReceived(
        requestID: Long,
        viewModelName: String,
        instanceName: String,
    ) {
        (pendingContinuations.remove(requestID) as? Continuation<DefaultViewModelInfo?>)
            ?.resume(DefaultViewModelInfo(viewModelName, instanceName))
    }

    /**
     * Callback when the artboard has no default view model, from
     * [getDefaultViewModelInfoOrNull].
     *
     * @param requestID The request ID used when querying, used to complete the continuation.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onNoDefaultViewModel")
    internal fun onNoDefaultViewModel(requestID: Long) {
        (pendingContinuations.remove(requestID) as? Continuation<DefaultViewModelInfo?>)
            ?.resume(null)
    }

    /**
     * Query the file for available view model names. Returns on [onViewModelsListed].
     *
     * @param fileHandle The handle of the file to query.
     * @return A list of view model names in the file.
     * @throws RiveFileException If the file operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelNames(fileHandle: FileHandle): List<String> =
        suspendNativeRequest { requestID ->
            bridge.cppGetViewModelNames(
                requireNativePointer(),
                requestID,
                fileHandle.handle
            )
        }

    /**
     * Callback when the view model names are listed, from [getViewModelNames].
     *
     * @param requestID The request ID used when querying the view model names, used to complete the
     *    continuation.
     * @param names The list of view model names in the file.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelsListed")
    internal fun onViewModelsListed(requestID: Long, names: List<String>) {
        (pendingContinuations.remove(requestID) as? Continuation<List<String>>)?.resume(names)
    }

    /**
     * Query the file for available view model instance names for the given view model. Returns on
     * [onViewModelInstancesListed].
     *
     * @param fileHandle The handle of the file that owns the view model.
     * @param viewModelName The name of the view model to query.
     * @return A list of view model instance names on the view model.
     * @throws RiveViewModelInstanceException If the file operation fails or [viewModelName] does
     *    not exist.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelInstanceNames(
        fileHandle: FileHandle,
        viewModelName: String,
    ): List<String> = suspendNativeRequest { requestID ->
        bridge.cppGetViewModelInstanceNames(
            requireNativePointer(),
            requestID,
            fileHandle.handle,
            viewModelName
        )
    }

    /**
     * Callback when the view model instance names are listed, from [getViewModelInstanceNames].
     *
     * @param requestID The request ID used when querying the view model instance names, used to
     *    complete the continuation.
     * @param names The list of view model instance names on the view model.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelInstancesListed")
    internal fun onViewModelInstancesListed(requestID: Long, names: List<String>) {
        (pendingContinuations.remove(requestID) as? Continuation<List<String>>)?.resume(names)
    }

    /**
     * Query the file for available view model properties for the given view model. Returns on
     * [onViewModelPropertiesListed].
     *
     * @param fileHandle The handle of the file that owns the view model.
     * @param viewModelName The name of the view model to query.
     * @return A list of properties on the view model.
     * @throws RiveFileException If the file operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelProperties(
        fileHandle: FileHandle,
        viewModelName: String,
    ): List<ViewModel.Property> = suspendNativeRequest { requestID ->
        bridge.cppGetViewModelProperties(
            requireNativePointer(),
            requestID,
            fileHandle.handle,
            viewModelName
        )
    }

    /**
     * Callback when the view model properties are listed, from [getViewModelProperties].
     *
     * @param requestID The request ID used when querying the view model properties, used to
     *    complete the continuation.
     * @param properties The list of properties on the view model.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelPropertiesListed")
    internal fun onViewModelPropertiesListed(
        requestID: Long,
        properties: List<ViewModel.Property>,
    ) {
        (pendingContinuations.remove(requestID) as? Continuation<List<ViewModel.Property>>)?.resume(
            properties
        )
    }

    /**
     * Query the file for available enums. Returns on [onEnumsListed].
     *
     * @param fileHandle The handle of the file to query.
     * @return A list of enums in the file.
     * @throws RiveFileException If the file operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getEnums(fileHandle: FileHandle): List<Enum> = suspendNativeRequest { requestID ->
        bridge.cppGetEnums(
            requireNativePointer(),
            requestID,
            fileHandle.handle
        )
    }

    /**
     * Callback when the enums are listed, from [getEnums].
     *
     * @param requestID The request ID used when querying the enums, used to complete the
     *    continuation.
     * @param enums The list of enums in the file.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onEnumsListed")
    internal fun onEnumsListed(requestID: Long, enums: List<Enum>) {
        (pendingContinuations.remove(requestID) as? Continuation<List<Enum>>)?.resume(enums)
    }

    /**
     * Creates the default artboard and suspends until the command server confirms creation.
     *
     * If the coroutine is cancelled after submission, the provisional artboard is deleted in
     * command order so a later successful creation cannot orphan it.
     *
     * The `Confirmed` suffix is temporary. This method will be renamed to
     * `createDefaultArtboard` in 12.0 when the fire-and-forget overload is removed.
     *
     * @param fileHandle The handle of the file that owns the artboard.
     * @return The confirmed handle of the created artboard.
     * @throws RiveFileException If the file or its default artboard cannot be resolved.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before creation is confirmed.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun createDefaultArtboardConfirmed(fileHandle: FileHandle): ArtboardHandle =
        suspendNativeResourceRequest(::deleteArtboard) { requestID ->
            ArtboardHandle(
                bridge.cppCreateDefaultArtboard(
                    requireNativePointer(),
                    requestID,
                    fileHandle.handle
                )
            )
        }

    /**
     * Creates a named artboard and suspends until the command server confirms creation.
     *
     * If the coroutine is cancelled after submission, the provisional artboard is deleted in
     * command order so a later successful creation cannot orphan it.
     *
     * The `Confirmed` suffix is temporary. This method will be renamed to
     * `createArtboardByName` in 12.0 when the fire-and-forget overload is removed.
     *
     * @param fileHandle The handle of the file that owns the artboard.
     * @param name The name of the artboard to create.
     * @return The confirmed handle of the created artboard.
     * @throws RiveFileException If the file or named artboard cannot be resolved.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before creation is confirmed.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun createArtboardByNameConfirmed(
        fileHandle: FileHandle,
        name: String,
    ): ArtboardHandle = suspendNativeResourceRequest(::deleteArtboard) { requestID ->
        ArtboardHandle(
            bridge.cppCreateArtboardByName(
                requireNativePointer(),
                requestID,
                fileHandle.handle,
                name
            )
        )
    }

    /**
     * Create the default artboard for the given file. This is the artboard marked "Default" in the
     * Rive editor.
     *
     * @param fileHandle The handle of the file that owns the artboard.
     * @return The provisional handle of the created artboard.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @deprecated Use [createDefaultArtboardConfirmed]. This API returns before native creation is
     *    confirmed and will be removed in 12.0.
     */
    @Throws(RiveResourceClosedException::class)
    @Deprecated(
        "Use createDefaultArtboardConfirmed. This fire-and-forget method will be removed in 12.0."
    )
    fun createDefaultArtboard(fileHandle: FileHandle): ArtboardHandle = ArtboardHandle(
        bridge.cppCreateDefaultArtboard(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            fileHandle.handle
        )
    )

    /**
     * Create an artboard by name for the given file. This is useful when the file has multiple
     * artboards and you want to create a specific one.
     *
     * @param fileHandle The handle of the file that owns the artboard.
     * @param name The name of the artboard to create.
     * @return The provisional handle reserved for the artboard.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @deprecated Use [createArtboardByNameConfirmed]. This API returns before native creation is
     *    confirmed and will be removed in 12.0.
     */
    @Throws(RiveResourceClosedException::class)
    @Deprecated(
        "Use createArtboardByNameConfirmed. This fire-and-forget method will be removed in 12.0."
    )
    fun createArtboardByName(fileHandle: FileHandle, name: String): ArtboardHandle = ArtboardHandle(
        bridge.cppCreateArtboardByName(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            fileHandle.handle,
            name
        )
    )

    /**
     * Callback when an artboard is instantiated successfully.
     *
     * @param requestID The request ID used to create the artboard.
     * @param artboardHandle The confirmed artboard handle.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onArtboardInstantiated")
    internal fun onArtboardInstantiated(requestID: Long, artboardHandle: ArtboardHandle) {
        resumeResourceRequest(requestID, artboardHandle)
    }

    /**
     * Delete an artboard and free its resources. This is useful when you no longer need
     * the artboard and want to free up memory. Counterpart to [createDefaultArtboardConfirmed] or
     * [createArtboardByNameConfirmed].
     *
     * Native cleanup is skipped after final worker release; shutdown releases remaining resources.
     *
     * @param artboardHandle The handle of the artboard to delete.
     */
    fun deleteArtboard(artboardHandle: ArtboardHandle) = withCleanupReference {
        bridge.cppDeleteArtboard(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            artboardHandle.handle,
        )
    }

    /**
     * Creates the default state machine and suspends until the command server confirms creation.
     *
     * Settled-state tracking starts only after confirmation. If the coroutine is cancelled after
     * submission, the provisional state machine is deleted in command order.
     *
     * The `Confirmed` suffix is temporary. This method will be renamed to
     * `createDefaultStateMachine` in 12.0 when the fire-and-forget overload is removed.
     *
     * @param artboardHandle The handle of the artboard that owns the state machine.
     * @return The confirmed handle of the created state machine.
     * @throws RiveArtboardException If the artboard or its default state machine cannot be resolved.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before creation is confirmed.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun createDefaultStateMachineConfirmed(
        artboardHandle: ArtboardHandle,
    ): StateMachineHandle = suspendNativeResourceRequest(::deleteStateMachine) { requestID ->
        StateMachineHandle(
            bridge.cppCreateDefaultStateMachine(
                requireNativePointer(),
                requestID,
                artboardHandle.handle
            )
        )
    }

    /**
     * Creates a named state machine and suspends until the command server confirms creation.
     *
     * Settled-state tracking starts only after confirmation. If the coroutine is cancelled after
     * submission, the provisional state machine is deleted in command order.
     *
     * The `Confirmed` suffix is temporary. This method will be renamed to
     * `createStateMachineByName` in 12.0 when the fire-and-forget overload is removed.
     *
     * @param artboardHandle The handle of the artboard that owns the state machine.
     * @param name The name of the state machine to create.
     * @return The confirmed handle of the created state machine.
     * @throws RiveArtboardException If the artboard or named state machine cannot be resolved.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before creation is confirmed.
     */
    @Throws(
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun createStateMachineByNameConfirmed(
        artboardHandle: ArtboardHandle,
        name: String,
    ): StateMachineHandle = suspendNativeResourceRequest(::deleteStateMachine) { requestID ->
        StateMachineHandle(
            bridge.cppCreateStateMachineByName(
                requireNativePointer(),
                requestID,
                artboardHandle.handle,
                name
            )
        )
    }

    /**
     * Create the default state machine for the given artboard. This is the state machine marked
     * "Default" in the Rive editor.
     *
     * ℹ️ State machines are initialized to the "design" state upon creation, which is almost never
     * the desired starting point for runtime use. Additionally, the Entry state absorbs the first
     * advance call due to not tracking the remaining advance time after exiting.
     *
     * For these reasons, you will almost always want to advance the state machine by 0ns after
     * binding view models and before your first real advance call to allow it to settle into its
     * initial "animated" state.
     *
     * @param artboardHandle The handle of the artboard that owns the state machine.
     * @return The provisional handle reserved for the state machine.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @deprecated Use [createDefaultStateMachineConfirmed]. This API returns before native
     *    creation is confirmed and will be removed in 12.0.
     */
    @Throws(RiveResourceClosedException::class)
    @Deprecated(
        "Use createDefaultStateMachineConfirmed. This fire-and-forget method will be removed in 12.0."
    )
    fun createDefaultStateMachine(artboardHandle: ArtboardHandle): StateMachineHandle {
        val stateMachineHandle = StateMachineHandle(
            bridge.cppCreateDefaultStateMachine(
                requireNativePointer(),
                nextRequestID.getAndIncrement(),
                artboardHandle.handle
            )
        )
        stateMachineSettlingStore.register(stateMachineHandle)
        focusStateStore.register(stateMachineHandle)
        return stateMachineHandle
    }

    /**
     * Create a state machine by name for the given artboard. This is useful when the artboard has
     * multiple state machines and you want to create a specific one.
     *
     * ℹ️ State machines are initialized to the "design" state upon creation, which is almost never
     * the desired starting point for runtime use. Additionally, the Entry state absorbs the first
     * advance call due to not tracking the remaining advance time after exiting.
     *
     * For these reasons, you will almost always want to advance the state machine by 0ns after
     * binding view models and before your first real advance call to allow it to settle into its
     * initial "animated" state.
     *
     * @param artboardHandle The handle of the artboard that owns the state machine.
     * @param name The name of the state machine to create.
     * @return The provisional handle reserved for the state machine.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @deprecated Use [createStateMachineByNameConfirmed]. This API returns before native creation
     *    is confirmed and will be removed in 12.0.
     */
    @Throws(RiveResourceClosedException::class)
    @Deprecated(
        "Use createStateMachineByNameConfirmed. This fire-and-forget method will be removed in 12.0."
    )
    fun createStateMachineByName(artboardHandle: ArtboardHandle, name: String): StateMachineHandle {
        val stateMachineHandle = StateMachineHandle(
            bridge.cppCreateStateMachineByName(
                requireNativePointer(),
                nextRequestID.getAndIncrement(),
                artboardHandle.handle,
                name
            )
        )
        stateMachineSettlingStore.register(stateMachineHandle)
        focusStateStore.register(stateMachineHandle)
        return stateMachineHandle
    }

    /**
     * Callback when a state machine is instantiated successfully.
     *
     * Confirmed creation requests defer settled-state and focus-state registration until this
     * callback. The fire-and-forget APIs scheduled for removal in 12.0 register their provisional
     * handles when submitting the request instead.
     *
     * @param requestID The request ID used to create the state machine.
     * @param stateMachineHandle The confirmed state machine handle.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onStateMachineInstantiated")
    internal fun onStateMachineInstantiated(
        requestID: Long,
        stateMachineHandle: StateMachineHandle,
    ) {
        val requiresRegistration = pendingContinuations.containsKey(requestID)
        if (requiresRegistration) {
            // Cancellation can occur after we remove the continuation from pendingContinuations
            // but before the resumed value reaches the awaiting coroutine. Register first so that
            // cancellation cleanup, which deletes and unregisters the state machine, cannot run
            // before the entry exists.
            stateMachineSettlingStore.register(stateMachineHandle)
            focusStateStore.register(stateMachineHandle)
        }
        val continuationRemovedBeforeResume =
            !resumeResourceRequest(requestID, stateMachineHandle)
        val registrationIsStale = requiresRegistration && continuationRemovedBeforeResume

        if (registrationIsStale) {
            // Cancellation can remove the continuation after the check above but before
            // registration. If so, cleanup ran before registration, so remove the entry that
            // registration just added.
            stateMachineSettlingStore.unregister(stateMachineHandle)
            focusStateStore.unregister(stateMachineHandle)
        }
    }

    /**
     * Delete a state machine and free its resources. This is useful when you no longer need the
     * state machine and want to free up memory. Counterpart to [createDefaultStateMachineConfirmed]
     * or [createStateMachineByNameConfirmed].
     *
     * Native cleanup is skipped after final worker release; shutdown releases remaining resources.
     *
     * @param stateMachineHandle The handle of the state machine to delete.
     */
    fun deleteStateMachine(stateMachineHandle: StateMachineHandle) {
        withCleanupReference {
            bridge.cppDeleteStateMachine(
                requireNativePointer(),
                nextRequestID.getAndIncrement(),
                stateMachineHandle.handle,
            )
        }
        stateMachineSettlingStore.unregister(stateMachineHandle)
        focusStateStore.unregister(stateMachineHandle)
        pointerLockWishes.remove(stateMachineHandle)?.value = null
    }

    /**
     * Removes the maintained semantic tree after native state-machine deletion completes.
     *
     * The callback is delivered in command-server message order, so any semantic diff queued before
     * deletion is applied before this cleanup runs.
     *
     * @param stateMachineHandle The deleted state machine.
     */
    @MainThread
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onStateMachineDeleted")
    internal fun onStateMachineDeleted(stateMachineHandle: StateMachineHandle) {
        semanticTrees.remove(stateMachineHandle.handle)
    }

    /**
     * Advance the state machine by the given delta time in nanoseconds.
     *
     * This operation returns after queuing the advance. An invalid state-machine handle is reported
     * asynchronously through [onStateMachineError] and logged rather than thrown from this
     * function.
     *
     * @param stateMachineHandle The handle of the state machine to advance.
     * @param deltaTime The delta time to advance the state machine by.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun advanceStateMachine(stateMachineHandle: StateMachineHandle, deltaTime: Duration) =
        bridge.cppAdvanceStateMachine(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            stateMachineHandle.handle,
            deltaTime.inWholeNanoseconds
        )

    /**
     * Returns a flow of whether a state machine owned by this command queue has no meaningful
     * changes left to apply.
     *
     * A renderer can skip advancing and drawing while the flow holds `true`. The flow starts at
     * `false` and becomes `true` once an advance settles the state machine and [pollMessages]
     * delivers that result. [unsettleStateMachine] sets it back to `false` synchronously. Deleting
     * the state machine leaves it at `true`.
     *
     * @param stateMachineHandle The state machine to observe.
     * @return A flow of whether the state machine is settled.
     * @throws IllegalStateException If the state machine is not registered with this command queue.
     */
    @RiveImplementationApi
    fun stateMachineSettled(stateMachineHandle: StateMachineHandle): StateFlow<Boolean> =
        stateMachineSettlingStore.settled(stateMachineHandle)

    /**
     * Marks a state machine owned by this command queue as having changes to apply, without
     * advancing it.
     *
     * Sets [stateMachineSettled] to `false` synchronously, so a render loop waiting on it resumes
     * advancing. Call it whenever something can change what a settled state machine shows, such as
     * pointer input, a view model change, or a resize. Settled results from advances made before
     * this call are ignored.
     *
     * @param stateMachineHandle The state machine to mark unsettled.
     * @throws IllegalStateException If the state machine is not registered with this command queue.
     */
    @RiveImplementationApi
    fun unsettleStateMachine(stateMachineHandle: StateMachineHandle): Unit =
        stateMachineSettlingStore.unsettle(stateMachineHandle)

    /**
     * Enable semantics for this state machine. This will construct the semantic tree and begin
     * circulating semantic updates.
     *
     * @param stateMachineHandle The handle of the state machine to enable semantics for.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun enableSemantics(stateMachineHandle: StateMachineHandle) = bridge.cppEnableSemantics(
        requireNativePointer(),
        stateMachineHandle.handle
    )

    /**
     * Drain the latest semantic diff for this state machine.
     *
     * The delivered semantic node bounds are mapped to view space based on [fit], [surfaceWidth],
     * and [surfaceHeight].
     *
     * @param stateMachineHandle The handle of the state machine to drain semantic diffs for.
     * @param fit The fit used when drawing the artboard.
     * @param surfaceWidth The view width in pixels.
     * @param surfaceHeight The view height in pixels.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun drainSemanticsDiff(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
    ) = bridge.cppDrainSemanticsDiff(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight
    )

    /**
     * Callback when a semantic diff is received for a state machine.
     *
     * Triggered by [drainSemanticsDiff], with node bounds already mapped to view space by the
     * command server.
     *
     * @param stateMachineHandle The state machine that produced this diff.
     * @param diff The semantic diff payload.
     */
    @MainThread
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onSemanticsDiffReceived")
    internal fun onSemanticsDiffReceived(
        stateMachineHandle: StateMachineHandle,
        diff: SemanticsDiff,
    ) {
        semanticTree(stateMachineHandle).applyDiff(diff)
        RiveLog.v(COMMAND_QUEUE_TAG) {
            "Semantics diff applied for $stateMachineHandle (treeVersion=${diff.treeVersion})"
        }
    }

    /**
     * Fire a semantic action on a semantic node.
     *
     * @param stateMachineHandle The handle of the state machine.
     * @param semanticNodeID The semantic node ID to target.
     * @param actionType The semantic action type.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun fireSemanticAction(
        stateMachineHandle: StateMachineHandle,
        semanticNodeID: Int,
        actionType: SemanticActionType,
    ) = bridge.cppFireSemanticAction(
        requireNativePointer(),
        stateMachineHandle.handle,
        semanticNodeID,
        actionType.value
    )

    /**
     * Request accessibility focus for a semantic node.
     *
     * @param stateMachineHandle The handle of the state machine.
     * @param semanticNodeID The semantic node ID to focus.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun requestSemanticFocus(stateMachineHandle: StateMachineHandle, semanticNodeID: Int) =
        bridge.cppRequestSemanticFocus(
            requireNativePointer(),
            stateMachineHandle.handle,
            semanticNodeID
        )

    /**
     * Clear Rive runtime focus for this state machine.
     *
     * This should be called when Android accessibility focus leaves the Rive content or when Rive
     * accessibility semantics are no longer exposed. It clears only Rive focus state; it does not
     * directly manipulate Android view focus or Compose focus.
     *
     * @param stateMachineHandle The handle of the state machine whose focus should be cleared.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun clearSemanticFocus(stateMachineHandle: StateMachineHandle) = bridge.cppClearSemanticFocus(
        requireNativePointer(),
        stateMachineHandle.handle
    )

    /**
     * Move Rive focus one step and suspend until the outcome arrives.
     *
     * The outcome is also published to the flow returned by [focusState], unless a later move or
     * [clearFocus] was submitted before it arrived. The command is enqueued before this suspends,
     * so cancelling only stops waiting for the outcome; focus still moves.
     *
     * @param stateMachineHandle The state machine whose focus should move.
     * @param direction The direction to move focus in.
     * @return Whether focus moved, and the focus state right after.
     * @throws RiveResourceClosedException If the owning Rive worker has been disposed.
     * @throws RiveStateMachineException If the command server has no such state machine.
     * @throws CancellationException If the coroutine is cancelled, or the owning worker is disposed,
     *    before the answer arrives.
     */
    @Throws(
        RiveResourceClosedException::class,
        RiveStateMachineException::class,
        CancellationException::class,
    )
    suspend fun moveFocus(
        stateMachineHandle: StateMachineHandle,
        direction: RiveFocusDirection,
    ): RiveFocusMoveResult {
        val pointer = requireNativePointer()
        return suspendNativeRequest { requestID ->
            submitFocusCommand(stateMachineHandle, requestID) {
                bridge.cppMoveFocus(
                    pointer,
                    stateMachineHandle.handle,
                    direction.nativeMapping,
                    requestID,
                )
            }
        }
    }

    /**
     * Delivers a key event to the focused element and its ancestors, and suspends until the
     * answer arrives.
     *
     * @param stateMachineHandle The state machine receiving the key.
     * @param press The translated key event.
     * @return Whether an element handled the key.
     * @throws RiveResourceClosedException If the owning Rive worker has been disposed.
     * @throws RiveStateMachineException If the command server has no such state machine.
     * @throws CancellationException If the coroutine is cancelled, or the owning worker is disposed,
     *    before the answer arrives.
     */
    @Throws(
        RiveResourceClosedException::class,
        RiveStateMachineException::class,
        CancellationException::class,
    )
    internal suspend fun keyInput(
        stateMachineHandle: StateMachineHandle,
        press: RiveKeyPress,
    ): Boolean {
        val pointer = requireNativePointer()
        return suspendNativeRequest { requestID ->
            bridge.cppKeyInput(
                pointer,
                stateMachineHandle.handle,
                press.key,
                press.modifiers,
                press.isPressed,
                press.isRepeat,
                requestID,
            )
        }
    }

    /**
     * Submits a focus-changing command and records it as the state machine's latest, as one step.
     *
     * [clearFocus] can run on any thread while [moveFocus] submits on the main thread, so both
     * hold [focusCommandLock]. The latest command [focusStateStore] records is then the one the
     * command server receives last. Recording after submitting discards polls already in flight;
     * see [FocusStateStore.invalidate].
     *
     * @param stateMachineHandle The state machine the command targets.
     * @param requestID The command's request ID.
     * @param submit Enqueues the command on the command server.
     */
    private inline fun submitFocusCommand(
        stateMachineHandle: StateMachineHandle,
        requestID: Long,
        submit: () -> Unit,
    ) = synchronized(focusCommandLock) {
        submit()
        focusStateStore.invalidate(stateMachineHandle, commandRequestID = requestID)
    }

    /**
     * Drop focus from this state machine's Rive focus tree.
     *
     * This clears focus held inside the Rive instance. It does not clear Android view focus,
     * Compose focus, or TalkBack accessibility focus. It also fires the blur notifications that
     * drive authored blur behavior in the file.
     *
     * @param stateMachineHandle The state machine whose focus should be dropped.
     * @throws RiveResourceClosedException If the owning Rive worker has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun clearFocus(stateMachineHandle: StateMachineHandle) {
        val pointer = requireNativePointer()
        val requestID = nextRequestID.getAndIncrement()
        submitFocusCommand(stateMachineHandle, requestID) {
            bridge.cppClearFocus(pointer, stateMachineHandle.handle, requestID)
        }
        requestFocusState(stateMachineHandle)
    }

    /**
     * Ask the command server for this state machine's current focus state.
     *
     * The answer arrives asynchronously in [onFocusStateReceived] when the queue is polled, and is
     * published to the flow returned by [focusState]. Call it once per frame after advancing. It
     * does not unsettle the state machine: a settled Rive instance cannot change focus on its own,
     * and unsettling here would keep the frame loop awake forever.
     *
     * @param stateMachineHandle The state machine to query.
     * @throws RiveResourceClosedException If the owning Rive worker has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun requestFocusState(stateMachineHandle: StateMachineHandle) = bridge.cppRequestFocusState(
        requireNativePointer(),
        stateMachineHandle.handle,
        nextRequestID.getAndIncrement()
    )

    /**
     * Ask the command server whether this state machine's Rive instance has focusable content.
     *
     * The answer arrives asynchronously in [onHasFocusNodesReceived] and is published to the flow
     * returned by [hasFocusNodes]. The value can change after load, because nested and data-bound
     * artboards can contribute focus nodes later.
     *
     * @param stateMachineHandle The state machine to query.
     * @throws RiveResourceClosedException If the owning Rive worker has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun requestHasFocusNodes(stateMachineHandle: StateMachineHandle) =
        bridge.cppRequestHasFocusNodes(
            requireNativePointer(),
            stateMachineHandle.handle,
            nextRequestID.getAndIncrement()
        )

    /**
     * Returns the latest known focus state for a state machine owned by this queue.
     *
     * @param stateMachineHandle The state machine to observe.
     * @return A flow carrying the most recent accepted focus state.
     * @throws IllegalStateException If the state machine is not registered with this queue.
     */
    fun focusState(stateMachineHandle: StateMachineHandle): StateFlow<RiveFocusState> =
        focusStateStore.focusState(stateMachineHandle)

    /**
     * Returns whether a state machine owned by this queue has any focusable content.
     *
     * @param stateMachineHandle The state machine to observe.
     * @return A flow carrying the most recently reported value.
     * @throws IllegalStateException If the state machine is not registered with this queue.
     */
    fun hasFocusNodes(stateMachineHandle: StateMachineHandle): StateFlow<Boolean> =
        focusStateStore.hasFocusNodes(stateMachineHandle)

    /**
     * Like [hasFocusNodes], but null until the first answer arrives.
     *
     * @param stateMachineHandle The state machine to observe.
     * @return A flow carrying the most recently reported value, or null before the first report.
     * @throws IllegalStateException If the state machine is not registered with this queue.
     */
    internal fun reportedHasFocusNodes(
        stateMachineHandle: StateMachineHandle,
    ): StateFlow<Boolean?> = focusStateStore.reportedHasFocusNodes(stateMachineHandle)

    /**
     * Refresh focus state for one frame. Call after advancing.
     *
     * Re-checks focusable content, because nested and data-bound artboards can contribute focus
     * nodes after load, and asks for focus state unconditionally. Gating the second request on the
     * last known content answer would skip it on the advance that first adds focusable content,
     * and that advance can also settle the state machine and end the frame loop.
     *
     * Does not throw for a state machine this queue no longer tracks, so a per-frame caller racing
     * deletion cannot crash. The command server still logs an error for each request naming a
     * deleted state machine, so stop polling once the state machine closes.
     *
     * @param stateMachineHandle The state machine to refresh.
     * @throws RiveResourceClosedException If the owning Rive worker has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pollFocus(stateMachineHandle: StateMachineHandle) {
        requestHasFocusNodes(stateMachineHandle)
        requestFocusState(stateMachineHandle)
    }

    /**
     * Callback when the command server reports a state machine's focus state.
     *
     * Triggered by [requestFocusState]. An answer to a poll sent before a focus-changing command
     * is dropped, because it describes focus from before that command.
     *
     * @param requestID The request that produced this answer.
     * @param stateMachineHandle The state machine the answer describes.
     * @param hasFocus Whether Rive holds focus on an element inside the Rive instance.
     * @param expectsKeyboardInput Whether the focused element accepts key and text input.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFocusStateReceived")
    internal fun onFocusStateReceived(
        requestID: Long,
        stateMachineHandle: StateMachineHandle,
        hasFocus: Boolean,
        expectsKeyboardInput: Boolean,
    ) {
        val focusState = riveFocusStateOf(hasFocus, expectsKeyboardInput)
        focusStateStore.applyFocusState(requestID, stateMachineHandle, focusState)
    }

    /**
     * Callback when the command server reports whether [keyInput] was handled.
     *
     * @param requestID The key input's request ID.
     * @param stateMachineHandle The state machine that received the key.
     * @param handled Whether an element handled the key.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onKeyInputHandled")
    internal fun onKeyInputHandled(
        requestID: Long,
        stateMachineHandle: StateMachineHandle,
        handled: Boolean,
    ) {
        (pendingContinuations.remove(requestID) as? Continuation<Boolean>)?.resume(handled)
    }

    /**
     * Callback when the command server reports the outcome of [moveFocus].
     *
     * Publishes the focus state here, in order with poll answers, so a poll answered after the move
     * stays current. A later focus-changing command supersedes it.
     *
     * @param requestID The move's request ID.
     * @param stateMachineHandle The state machine whose focus moved.
     * @param moved Whether focus moved.
     * @param hasFocus Whether an element holds focus after the move.
     * @param expectsKeyboardInput Whether that element accepts key and text input.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFocusMoved")
    internal fun onFocusMoved(
        requestID: Long,
        stateMachineHandle: StateMachineHandle,
        moved: Boolean,
        hasFocus: Boolean,
        expectsKeyboardInput: Boolean,
    ) {
        val result = RiveFocusMoveResult(moved, riveFocusStateOf(hasFocus, expectsKeyboardInput))
        focusStateStore.applyCommandResult(requestID, stateMachineHandle, result.focusState)
        (pendingContinuations.remove(requestID) as? Continuation<RiveFocusMoveResult>)
            ?.resume(result)
    }

    /**
     * Callback when the command server reports whether a state machine has focusable content.
     *
     * Triggered by [requestHasFocusNodes].
     *
     * @param stateMachineHandle The state machine the answer describes.
     * @param hasFocusNodes Whether the unified focus tree holds any focusable node.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onHasFocusNodesReceived")
    internal fun onHasFocusNodesReceived(
        stateMachineHandle: StateMachineHandle,
        hasFocusNodes: Boolean,
    ) = focusStateStore.applyHasFocusNodes(stateMachineHandle, hasFocusNodes)

    /**
     * Callback when the state machine settles. This is called when the state machine has determined
     * that it has no meaningful changes left to apply, and can optimize by not calling advance or
     * draw. Called when this is true from [advanceStateMachine].
     *
     * Unsettling happens when the user "perturbs" the state machine, such as by pointer events or
     * setting a value on a property.
     *
     * @param requestID The command-queue-scoped request ID of the advance that caused it to settle.
     * @param stateMachineHandle The handle of the state machine that has settled.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onStateMachineSettled")
    internal fun onStateMachineSettled(
        requestID: Long,
        stateMachineHandle: StateMachineHandle,
    ) = stateMachineSettlingStore.settle(requestID, stateMachineHandle)

    /**
     * Creates a view model instance and suspends until the command server confirms creation.
     *
     * If the coroutine is cancelled after submission, the provisional instance is deleted in
     * command order so a later successful creation cannot orphan it.
     *
     * The `Confirmed` suffix is temporary. This method will be renamed to
     * `createViewModelInstance` in 12.0 when the fire-and-forget overload is removed.
     *
     * @param fileHandle The handle of the file that owns the view model instance.
     * @param source The source from which to create the view model instance.
     * @return The confirmed handle of the created view model instance.
     * @throws RiveFileException If the file or requested view model source cannot be resolved.
     * @throws RiveViewModelInstanceException If a referenced instance source cannot be resolved.
     * @throws RiveResourceClosedException If this command queue or a referenced resource has been
     *    disposed.
     * @throws RiveIncompatibleResourceException If a referenced resource is owned by another
     *    command queue or file.
     * @throws CancellationException If the coroutine is cancelled before creation is confirmed.
     */
    @Throws(
        RiveFileException::class,
        RiveViewModelInstanceException::class,
        RiveIncompatibleResourceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun createViewModelInstanceConfirmed(
        fileHandle: FileHandle,
        source: ViewModelInstanceSource,
    ): ViewModelInstanceHandle {
        checkViewModelInstanceSource(fileHandle, source)
        return suspendNativeResourceRequest(::deleteViewModelInstance) { requestID ->
            enqueueViewModelInstanceCreation(fileHandle, source, requestID)
        }
    }

    /**
     * Create a new view model instance based on the given source. The source is a combination of a
     * view model source and an instance source, which multiply to capture all the possible ways to
     * create an instance (+1 for referencing).
     *
     * @param fileHandle The handle of the file that owns the view model instance.
     * @param source The source of the view model instance to create, which internally also has a
     *    [view model source][ViewModelSource].
     * @return The provisional handle reserved for the view model instance.
     * @throws RiveResourceClosedException If this command queue has been disposed or a resource
     *    referenced by [source] has been closed.
     * @throws RiveIncompatibleResourceException If a resource referenced by [source] is owned by
     *    another command queue or file.
     * @deprecated Use [createViewModelInstanceConfirmed]. This API returns before native creation
     *    is confirmed and will be removed in 12.0.
     */
    @Throws(RiveIncompatibleResourceException::class, RiveResourceClosedException::class)
    @Deprecated(
        "Use createViewModelInstanceConfirmed. This fire-and-forget method will be removed in 12.0."
    )
    fun createViewModelInstance(
        fileHandle: FileHandle,
        source: ViewModelInstanceSource,
    ): ViewModelInstanceHandle {
        checkViewModelInstanceSource(fileHandle, source)
        return enqueueViewModelInstanceCreation(
            fileHandle,
            source,
            nextRequestID.getAndIncrement()
        )
    }

    /**
     * Validates resources referenced by a view model instance creation request.
     *
     * @param fileHandle The file that will own the created instance.
     * @param source The source whose referenced resources must be open and compatible.
     * @throws RiveResourceClosedException If this command queue or a referenced resource has been
     *    disposed.
     * @throws RiveIncompatibleResourceException If a referenced resource has different ownership.
     */
    @Throws(RiveIncompatibleResourceException::class, RiveResourceClosedException::class)
    private fun checkViewModelInstanceSource(
        fileHandle: FileHandle,
        source: ViewModelInstanceSource,
    ) {
        checkOpen()
        source.checkOpen()
        source.requireCompatibleWith(this, fileHandle)
    }

    /**
     * Queues one of the native view model instance creation commands.
     *
     * This extraction is shared by the confirmed and deprecated fire-and-forget creation APIs.
     * Inline it into `createViewModelInstance` in 12.0 when the fire-and-forget API is removed and
     * [createViewModelInstanceConfirmed] adopts that name.
     *
     * @param fileHandle The file that owns the requested instance.
     * @param source The source from which to create the instance.
     * @param requestID The request ID associated with native completion.
     * @return The provisional handle reserved by the command queue.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    private fun enqueueViewModelInstanceCreation(
        fileHandle: FileHandle,
        source: ViewModelInstanceSource,
        requestID: Long,
    ): ViewModelInstanceHandle = when (source) {
        is ViewModelInstanceSource.Blank -> when (val vm = source.vmSource) {
            is ViewModelSource.Named ->
                ViewModelInstanceHandle(
                    bridge.cppNamedVMCreateBlankVMI(
                        requireNativePointer(),
                        requestID,
                        fileHandle.handle,
                        vm.viewModelName
                    )
                )

            is ViewModelSource.DefaultForArtboard ->
                ViewModelInstanceHandle(
                    bridge.cppDefaultVMCreateBlankVMI(
                        requireNativePointer(),
                        requestID,
                        fileHandle.handle,
                        vm.artboard.artboardHandle.handle
                    )
                )
        }

        is ViewModelInstanceSource.Default -> when (val vm = source.vmSource) {
            is ViewModelSource.Named ->
                ViewModelInstanceHandle(
                    bridge.cppNamedVMCreateDefaultVMI(
                        requireNativePointer(),
                        requestID,
                        fileHandle.handle,
                        vm.viewModelName
                    )
                )

            is ViewModelSource.DefaultForArtboard ->
                ViewModelInstanceHandle(
                    bridge.cppDefaultVMCreateDefaultVMI(
                        requireNativePointer(),
                        requestID,
                        fileHandle.handle,
                        vm.artboard.artboardHandle.handle
                    )
                )
        }

        is ViewModelInstanceSource.Named -> when (val vm = source.vmSource) {
            is ViewModelSource.Named ->
                ViewModelInstanceHandle(
                    bridge.cppNamedVMCreateNamedVMI(
                        requireNativePointer(),
                        requestID,
                        fileHandle.handle,
                        vm.viewModelName,
                        source.instanceName
                    )
                )

            is ViewModelSource.DefaultForArtboard ->
                ViewModelInstanceHandle(
                    bridge.cppDefaultVMCreateNamedVMI(
                        requireNativePointer(),
                        requestID,
                        fileHandle.handle,
                        vm.artboard.artboardHandle.handle,
                        source.instanceName
                    )
                )
        }

        is ViewModelInstanceSource.Reference -> ViewModelInstanceHandle(
            bridge.cppReferenceNestedVMI(
                requireNativePointer(),
                requestID,
                source.parentInstance.instanceHandle.handle,
                source.path
            )
        )

        is ViewModelInstanceSource.ReferenceListItem -> ViewModelInstanceHandle(
            bridge.cppReferenceListItemVMI(
                requireNativePointer(),
                requestID,
                source.parentInstance.instanceHandle.handle,
                source.pathToList,
                source.index
            )
        )
    }

    /**
     * Callback when a view model instance is instantiated successfully.
     *
     * @param requestID The request ID used to create the instance.
     * @param viewModelInstanceHandle The confirmed view model instance handle.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelInstanceInstantiated")
    internal fun onViewModelInstanceInstantiated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
    ) {
        resumeResourceRequest(requestID, viewModelInstanceHandle)
    }

    /**
     * Gets the name of the view model that defines the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance to query.
     * @return The name of the view model that defines the instance.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelInstanceViewModelName(
        viewModelInstanceHandle: ViewModelInstanceHandle,
    ): String = suspendNativeRequest { requestID ->
        bridge.cppGetViewModelInstanceViewModelName(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle
        )
    }

    /**
     * Callback when the view model name is retrieved, from
     * [getViewModelInstanceViewModelName].
     *
     * @param requestID The request ID used when querying the name, used to complete the
     *    continuation.
     * @param name The name of the view model that defines the instance.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelInstanceViewModelNameReceived")
    internal fun onViewModelInstanceViewModelNameReceived(requestID: Long, name: String) {
        (pendingContinuations.remove(requestID) as? Continuation<String>)?.resume(name)
    }

    /**
     * Gets the editor-assigned name of the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance to query.
     * @return The name of the view model instance, or an empty string for instances without a
     *    name, e.g. blank instances.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelInstanceName(viewModelInstanceHandle: ViewModelInstanceHandle): String =
        suspendNativeRequest { requestID ->
            bridge.cppGetViewModelInstanceName(
                requireNativePointer(),
                requestID,
                viewModelInstanceHandle.handle
            )
        }

    /**
     * Callback when the view model instance name is retrieved, from [getViewModelInstanceName].
     *
     * @param requestID The request ID used when querying the name, used to complete the
     *    continuation.
     * @param name The name of the view model instance.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelInstanceNameReceived")
    internal fun onViewModelInstanceNameReceived(requestID: Long, name: String) {
        (pendingContinuations.remove(requestID) as? Continuation<String>)?.resume(name)
    }

    /**
     * Delete a view model instance and free its resources. This is useful when you no longer need
     * the view model instance and want to free up memory. Counterpart to
     * [createViewModelInstanceConfirmed].
     *
     * Native cleanup is skipped after final worker release; shutdown releases remaining resources.
     *
     * @param viewModelInstanceHandle The handle of the view model instance to delete.
     */
    fun deleteViewModelInstance(viewModelInstanceHandle: ViewModelInstanceHandle) =
        withCleanupReference {
            bridge.cppDeleteViewModelInstance(
                requireNativePointer(),
                nextRequestID.getAndIncrement(),
                viewModelInstanceHandle.handle,
            )
        }

    /**
     * Set and bind the main view model instance on a state machine.
     *
     * This compatibility method queues [setMainViewModelInstance] followed by [bind]. Both
     * operations are fire-and-forget. Invalid handles are reported asynchronously through the
     * state machine error callback and command queue logging; they are not thrown by this method.
     * Do not call this for a state machine concurrently managed by [Rive] or [RiveCanvasSession];
     * raw commands bypass their declarative binding cache and can desynchronize native state from
     * the declared configuration.
     *
     * @param stateMachineHandle The handle of the state machine to update and bind.
     * @param viewModelInstanceHandle The handle of the main view model instance.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @deprecated Use [setMainViewModelInstance] followed by [bind]. This method will be removed in
     *    12.0.
     */
    @Deprecated(
        "Use setMainViewModelInstance followed by bind. This method will be removed in 12.0."
    )
    @Throws(RiveResourceClosedException::class)
    fun bindViewModelInstance(
        stateMachineHandle: StateMachineHandle,
        viewModelInstanceHandle: ViewModelInstanceHandle,
    ) {
        setMainViewModelInstance(stateMachineHandle, viewModelInstanceHandle)
        bind(stateMachineHandle)
    }

    /**
     * Set the main view model instance on a state machine without applying its bindings.
     *
     * Call [bind] after setting the main and any global instances. This operation is
     * fire-and-forget. Invalid handles are reported asynchronously through the state machine error
     * callback and command queue logging; they are not thrown by this method.
     * Do not call this for a state machine concurrently managed by [Rive] or [RiveCanvasSession];
     * raw commands bypass their declarative binding cache and can desynchronize native state from
     * the declared configuration.
     *
     * @param stateMachineHandle The handle of the state machine to update.
     * @param viewModelInstanceHandle The handle of the main view model instance.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setMainViewModelInstance(
        stateMachineHandle: StateMachineHandle,
        viewModelInstanceHandle: ViewModelInstanceHandle,
    ) = bridge.cppSetMainViewModelInstance(
        requireNativePointer(),
        nextRequestID.getAndIncrement(),
        stateMachineHandle.handle,
        viewModelInstanceHandle.handle
    )

    /**
     * Clear the main view model instance on a state machine without applying its bindings.
     *
     * Call [bind] afterward to create and apply the default main instance. This operation is
     * fire-and-forget. An invalid state machine handle is reported asynchronously through the
     * state machine error callback and command queue logging; it is not thrown by this method.
     * Do not call this for a state machine concurrently managed by [Rive] or [RiveCanvasSession];
     * raw commands bypass their declarative binding cache and can desynchronize native state from
     * the declared configuration.
     *
     * @param stateMachineHandle The handle of the state machine whose main instance should be
     *    cleared.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun clearMainViewModelInstance(stateMachineHandle: StateMachineHandle) =
        bridge.cppClearMainViewModelInstance(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            stateMachineHandle.handle
        )

    /**
     * Set a view model instance in a named global slot without applying its bindings.
     *
     * Call [bind] after setting the main and any global instances. This operation is
     * fire-and-forget. Invalid handles and names are reported asynchronously through the state
     * machine error callback and command queue logging; they are not thrown by this method.
     * Do not call this for a state machine concurrently managed by [Rive] or [RiveCanvasSession];
     * raw commands bypass their declarative binding cache and can desynchronize native state from
     * the declared configuration.
     *
     * @param stateMachineHandle The handle of the state machine to update.
     * @param name The name of the global view model slot.
     * @param viewModelInstanceHandle The handle of the view model instance to place in the slot.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @ExperimentalRiveGlobalViewModels
    @Throws(RiveResourceClosedException::class)
    fun setGlobalViewModelInstance(
        stateMachineHandle: StateMachineHandle,
        name: String,
        viewModelInstanceHandle: ViewModelInstanceHandle,
    ) = bridge.cppSetGlobalViewModelInstance(
        requireNativePointer(),
        nextRequestID.getAndIncrement(),
        stateMachineHandle.handle,
        name,
        viewModelInstanceHandle.handle
    )

    /**
     * Clear the view model instance in a named global slot without applying its bindings.
     *
     * The main instance and every other global slot are preserved. Call [bind] afterward to create
     * and apply the cleared slot's default instance. This operation is fire-and-forget. Invalid
     * handles and names are reported asynchronously through the state machine error callback and
     * command queue logging; they are not thrown by this method.
     * Do not call this for a state machine concurrently managed by [Rive] or [RiveCanvasSession];
     * raw commands bypass their declarative binding cache and can desynchronize native state from
     * the declared configuration.
     *
     * @param stateMachineHandle The handle of the state machine whose global slot should be
     *    cleared.
     * @param name The name of the global view model slot to clear.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @ExperimentalRiveGlobalViewModels
    @Throws(RiveResourceClosedException::class)
    fun clearGlobalViewModelInstance(stateMachineHandle: StateMachineHandle, name: String) =
        bridge.cppClearGlobalViewModelInstance(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            stateMachineHandle.handle,
            name
        )

    /**
     * Apply the main and global view model instances currently set on a state machine.
     *
     * Any missing main or global instances are created from their defaults before binding. This
     * operation is fire-and-forget. An invalid state machine handle is reported asynchronously
     * through the state machine error callback and command queue logging; it is not thrown by this
     * method.
     * Do not call this for a state machine concurrently managed by [Rive] or [RiveCanvasSession];
     * raw commands bypass their declarative binding cache and can desynchronize native state from
     * the declared configuration.
     *
     * Binding does not evaluate the state machine. If no renderer is actively advancing it, queue
     * [advanceStateMachine] before drawing or observing artboard or state-machine effects produced
     * by the new bindings. Advancing by 0 is sufficient to allow the state machine to adopt the
     * bound values.
     *
     * @param stateMachineHandle The handle of the state machine whose bindings should be applied.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun bind(stateMachineHandle: StateMachineHandle) = bridge.cppBind(
        requireNativePointer(),
        nextRequestID.getAndIncrement(),
        stateMachineHandle.handle
    )

    /**
     * Helper function to template property updates for all types.
     *
     * @param requestID The request ID used to identify the property update.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     * @param value The new value of the property.
     * @param flow The flow to emit the property update to.
     */
    private fun <T> onPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
        value: T,
        flow: MutableSharedFlow<PropertyUpdate<T>>,
    ) {
        flow.tryEmit(PropertyUpdate(viewModelInstanceHandle, propertyName, value))
        pendingContinuations.remove(requestID)?.resume(value as Any)
    }

    /**
     * Update a number property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be updated. Slash delimited.
     * @param value The new value of the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setNumberProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        value: Float,
    ) = bridge.cppSetNumberProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        value
    )

    /**
     * Get a number property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be retrieved. Slash delimited.
     * @return The value of the property.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getNumberProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ): Float = suspendNativeRequest { requestID ->
        bridge.cppGetNumberProperty(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle,
            propertyPath
        )
    }

    /**
     * Callback when a number property is updated, from [getNumberProperty] or [subscribeToProperty]
     * updates.
     *
     * @param requestID The request ID used when updating the property, used to complete the
     *    continuation.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     * @param value The value of the property.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onNumberPropertyUpdated")
    internal fun onNumberPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
        value: Float,
    ) = onPropertyUpdated(
        requestID,
        viewModelInstanceHandle,
        propertyName,
        value,
        _numberPropertyFlow
    )

    /**
     * Set a string property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be updated. Slash delimited.
     * @param value The new value of the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setStringProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        value: String,
    ) = bridge.cppSetStringProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        value
    )

    /**
     * Get a string property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be retrieved. Slash delimited.
     * @return The value of the property.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getStringProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ): String = suspendNativeRequest { requestID ->
        bridge.cppGetStringProperty(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle,
            propertyPath
        )
    }

    /**
     * Callback when a string property is updated, from [getStringProperty] or [subscribeToProperty]
     * updates.
     *
     * @param requestID The request ID used when updating the property, used to complete the
     *    continuation.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     * @param value The value of the property.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onStringPropertyUpdated")
    internal fun onStringPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
        value: String,
    ) = onPropertyUpdated(
        requestID,
        viewModelInstanceHandle,
        propertyName,
        value,
        _stringPropertyFlow
    )

    /**
     * Set a boolean property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be updated. Slash delimited.
     * @param value The new value of the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setBooleanProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        value: Boolean,
    ) = bridge.cppSetBooleanProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        value
    )

    /**
     * Get a boolean property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be retrieved. Slash delimited.
     * @return The value of the property.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getBooleanProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ): Boolean = suspendNativeRequest { requestID ->
        bridge.cppGetBooleanProperty(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle,
            propertyPath
        )
    }

    /**
     * Callback when a boolean property is updated, from [getBooleanProperty] or
     * [subscribeToProperty] updates.
     *
     * @param requestID The request ID used when updating the property, used to complete the
     *    continuation.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     * @param value The value of the property.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onBooleanPropertyUpdated")
    internal fun onBooleanPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
        value: Boolean,
    ) = onPropertyUpdated(
        requestID,
        viewModelInstanceHandle,
        propertyName,
        value,
        _booleanPropertyFlow
    )

    /**
     * Set an enum property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be updated. Slash delimited.
     * @param value The new value of the property, as a string.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setEnumProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        value: String,
    ) = bridge.cppSetEnumProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        value
    )

    /**
     * Get an enum property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be retrieved. Slash delimited.
     * @return The value of the property, as a string.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getEnumProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ): String = suspendNativeRequest { requestID ->
        bridge.cppGetEnumProperty(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle,
            propertyPath
        )
    }

    /**
     * Callback when an enum property is updated, from [getEnumProperty] or [subscribeToProperty]
     * updates.
     *
     * @param requestID The request ID used when updating the property, used to complete the
     *    continuation.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     * @param value The value of the property, as a string.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onEnumPropertyUpdated")
    internal fun onEnumPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
        value: String,
    ) = onPropertyUpdated(
        requestID,
        viewModelInstanceHandle,
        propertyName,
        value,
        _enumPropertyFlow
    )

    /**
     * Set a color property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be updated. Slash delimited.
     * @param value The new value of the property, as an AARRGGBB [ColorInt].
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setColorProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        @ColorInt value: Int,
    ) = bridge.cppSetColorProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        value
    )

    /**
     * Get a color property's value on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be retrieved. Slash delimited.
     * @return The value of the property, as an AARRGGBB [ColorInt].
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getColorProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ): Int = suspendNativeRequest { requestID ->
        bridge.cppGetColorProperty(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle,
            propertyPath
        )
    }

    /**
     * Callback when a color property is updated, from [getColorProperty] or [subscribeToProperty]
     * updates.
     *
     * @param requestID The request ID used when updating the property, used to complete the
     *    continuation.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     * @param value The value of the property, as an AARRGGBB [ColorInt].
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onColorPropertyUpdated")
    internal fun onColorPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
        @ColorInt value: Int,
    ) = onPropertyUpdated(
        requestID,
        viewModelInstanceHandle,
        propertyName,
        value,
        _colorPropertyFlow
    )

    /**
     * Fire a trigger property on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be fired. Slash delimited.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun fireTriggerProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ) = bridge.cppFireTriggerProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath
    )

    /**
     * Callback when a trigger property is updated, from [subscribeToProperty] updates.
     *
     * @param requestID The request ID used when updating the property, used to complete the
     *    continuation.
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyName The name of the property that was updated.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onTriggerPropertyUpdated")
    internal fun onTriggerPropertyUpdated(
        requestID: Long,
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyName: String,
    ) = onPropertyUpdated(
        requestID,
        viewModelInstanceHandle,
        propertyName,
        Unit,
        _triggerPropertyFlow
    )

    /**
     * Subscribe to changes to a property on the view model instance. Updates will be emitted on the
     * flow of the corresponding type, e.g. [numberPropertyFlow] for number properties.
     *
     * This is a low-level operation intended for implementers of a custom higher-level runtime.
     * Callers own the subscription lifecycle and must balance this call with
     * [unsubscribeFromProperty]. Do not mix direct calls with [ViewModelInstance] property flows
     * for the same instance, path, and type. Those flows reference-count their native subscription,
     * and bypassing that ownership can prevent updates or detach active collectors.
     *
     * This operation is fire-and-forget. Invalid handles, paths, or property types are reported
     * asynchronously through the view model instance error callback and command queue logging; they
     * are not thrown by this method.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be subscribed to. Slash delimited.
     * @param propertyType The type of the property to subscribe to.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun subscribeToProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        propertyType: ViewModel.PropertyDataType,
    ) = bridge.cppSubscribeToProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        propertyType.value
    )

    /**
     * Unsubscribe from changes to a property on the view model instance.
     *
     * This is a low-level operation intended for implementers of a custom higher-level runtime and
     * should balance a direct [subscribeToProperty] call. Do not mix direct calls with
     * [ViewModelInstance] property flows for the same instance, path, and type. This removes all
     * matching native subscriptions, including a subscription owned by those flows, even while
     * collectors still depend on it.
     *
     * This operation is fire-and-forget. If no matching native subscription exists, including when
     * the handle, path, or property type does not match, this is a no-op and no error callback is
     * emitted.
     *
     * Native cleanup is skipped after final worker release; shutdown releases remaining resources.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the subscribed property. Slash delimited.
     * @param propertyType The type of the subscribed property.
     */
    fun unsubscribeFromProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        propertyType: ViewModel.PropertyDataType,
    ) = withCleanupReference {
        bridge.cppUnsubscribeFromProperty(
            requireNativePointer(),
            viewModelInstanceHandle.handle,
            propertyPath,
            propertyType.value,
        )
    }

    /**
     * Assign an image to an image property on the view model instance, or clear the property if
     * [imageHandle] is null.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be assigned to. Slash delimited.
     * @param imageHandle The handle of the image to assign, or null to clear the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setImageProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        imageHandle: ImageHandle?,
    ) = bridge.cppSetImageProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        imageHandle?.handle ?: 0L
    )

    /**
     * Assign a font to a font property on the view model instance, or clear the property if
     * [fontHandle] is null.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be assigned to. Slash delimited.
     * @param fontHandle The handle of the font to assign, or null to clear the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setFontProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        fontHandle: FontHandle?,
    ) = bridge.cppSetFontProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        fontHandle?.handle ?: 0L
    )

    /**
     * Assign a blob to a blob property on the view model instance, or clear the property if
     * [blobHandle] is null.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be assigned to. Slash delimited.
     * @param blobHandle The handle of the blob to assign, or null to clear the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setBlobProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        blobHandle: BlobHandle?,
    ) = bridge.cppSetBlobProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        blobHandle?.handle ?: 0L
    )

    /**
     * Assign an artboard to a bindable artboard property on the view model instance, or clear the
     * property if [artboardHandle] is null.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be assigned to. Slash delimited.
     * @param artboardHandle The handle of the artboard to assign, or null to clear the property.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setArtboardProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        artboardHandle: ArtboardHandle?,
    ) = bridge.cppSetArtboardProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        artboardHandle?.handle ?: 0L
    )

    /**
     * Assign a view model instance to a nested view model property on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be assigned to. Slash delimited.
     * @param valueHandle The handle of the view model instance to assign.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setViewModelInstanceProperty(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        valueHandle: ViewModelInstanceHandle,
    ) = bridge.cppSetViewModelInstanceProperty(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        valueHandle.handle
    )

    /**
     * Gets the size of a list property on the view model instance.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that the property
     *    belongs to.
     * @param propertyPath The path to the property that should be retrieved. Slash delimited.
     * @return The size of the list.
     * @throws RiveViewModelInstanceException If the view model instance operation fails.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getListSize(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
    ): Int = suspendNativeRequest { requestID ->
        bridge.cppGetListSize(
            requireNativePointer(),
            requestID,
            viewModelInstanceHandle.handle,
            propertyPath
        )
    }

    /**
     * Callback when the list size is retrieved, from [getListSize].
     *
     * @param requestID The request ID used when querying the list size, used to complete the
     *    continuation.
     * @param size The size of the list.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onViewModelListSizeReceived")
    internal fun onViewModelListSizeReceived(requestID: Long, size: Int) {
        (pendingContinuations.remove(requestID) as? Continuation<Int>)?.resume(size)
    }

    /**
     * Inserts a view model instance into a list property at the specified index.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that owns the list
     *    property.
     * @param propertyPath The path to the list property. Slash delimited.
     * @param index The index at which to insert the item.
     * @param itemHandle The handle of the view model instance to insert into the list.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun insertToListAtIndex(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        index: Int,
        itemHandle: ViewModelInstanceHandle,
    ) = bridge.cppInsertToListAtIndex(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        index,
        itemHandle.handle
    )

    /**
     * Appends a view model instance to the end of a list property.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that owns the list
     *    property.
     * @param propertyPath The path to the list property. Slash delimited.
     * @param itemHandle The handle of the view model instance to append to the list.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun appendToList(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        itemHandle: ViewModelInstanceHandle,
    ) = bridge.cppAppendToList(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        itemHandle.handle
    )

    /**
     * Removes an item from a list property at the specified index.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that owns the list
     *    property.
     * @param propertyPath The path to the list property. Slash delimited.
     * @param index The index of the item to remove.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun removeFromListAtIndex(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        index: Int,
    ) = bridge.cppRemoveFromListAtIndex(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        index
    )

    /**
     * Removes a view model instance from a list property.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that owns the list
     *    property.
     * @param propertyPath The path to the list property. Slash delimited.
     * @param itemHandle The handle of the view model instance to remove from the list.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun removeFromList(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        itemHandle: ViewModelInstanceHandle,
    ) = bridge.cppRemoveFromList(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        itemHandle.handle
    )

    /**
     * Swaps two items in a list property by their indices.
     *
     * @param viewModelInstanceHandle The handle of the view model instance that owns the list
     *    property.
     * @param propertyPath The path to the list property. Slash delimited.
     * @param indexA The index of the first item to swap.
     * @param indexB The index of the second item to swap.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun swapListItems(
        viewModelInstanceHandle: ViewModelInstanceHandle,
        propertyPath: String,
        indexA: Int,
        indexB: Int,
    ) = bridge.cppSwapListItems(
        requireNativePointer(),
        viewModelInstanceHandle.handle,
        propertyPath,
        indexA,
        indexB
    )

    /**
     * Decodes an image file from the given bytes and suspends until the command server confirms the
     * decode. The bytes are for a compressed image format such as PNG or JPEG. The decoded image is
     * stored on the CommandServer.
     *
     * If the coroutine is cancelled after submission, the provisional image is deleted in command
     * order so a later successful decode cannot orphan it.
     *
     * Images may be used to supply a referenced asset in a Rive file with [registerImage] or used
     * for data binding (forthcoming).
     *
     * @param bytes The bytes of the image file to decode.
     * @return A handle to the decoded image.
     * @throws RiveImageException If the image could not be decoded, e.g. if the bytes are not a
     *    valid image.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveImageException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun decodeImage(bytes: ByteArray): ImageHandle =
        suspendNativeResourceRequest(::deleteImage) { requestID ->
            ImageHandle(bridge.cppDecodeImage(requireNativePointer(), requestID, bytes))
        }

    /**
     * Callback when an image is decoded, from [decodeImage].
     *
     * @param requestID The request ID used when decoding the image, used to complete the
     *    continuation.
     * @param imageHandle The handle of the decoded image.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onImageDecoded")
    internal fun onImageDecoded(requestID: Long, imageHandle: ImageHandle) {
        resumeResourceRequest(requestID, imageHandle)
    }

    /**
     * Callback when an image fails to decode, from [decodeImage]. This will resume the continuation
     * with an exception.
     *
     * @param requestID The request ID used when decoding the image, used to complete the
     *    continuation.
     * @param error The error message describing the failure.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onImageError")
    internal fun onImageError(requestID: Long, error: String) {
        failNativeRequest(requestID, RiveImageException("Failed to decode image: $error"))
    }

    /**
     * Delete an image and free its resources. This is useful when you no longer need the image and
     * want to free up memory. Counterpart to [decodeImage].
     *
     * @param imageHandle The handle of the image to delete.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun deleteImage(imageHandle: ImageHandle) =
        bridge.cppDeleteImage(requireNativePointer(), imageHandle.handle)

    /**
     * Register an image as an asset with the given name. This allows the image to be used to
     * fulfill a referenced asset when loading a Rive file.
     *
     * The CommandServer will keep a reference to the image. For it to be fully released, you must
     * unregister it with [unregisterImage].
     *
     * Registrations are global to this command queue, meaning that the [name] will be used to
     * fulfill any file loaded by this command queue that references the asset with the same name.
     *
     * The same image can be registered multiple times with different names, allowing it to fulfill
     * multiple referenced assets in all Rive files on this command queue.
     *
     * @param name The name of the referenced asset to fulfill. Must match the name in the zip file
     *    when exporting from Rive.
     * @param imageHandle The handle of the image to register.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun registerImage(name: String, imageHandle: ImageHandle) =
        bridge.cppRegisterImage(requireNativePointer(), name, imageHandle.handle)

    /**
     * Unregister an image that was previously registered with [registerImage]. This will remove the
     * reference to the image from the CommandServer, allowing the memory to be freed if the image
     * handle was also deleted with [deleteImage].
     *
     * @param name The name of the referenced asset to unregister, the same used in [registerImage].
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun unregisterImage(name: String) = bridge.cppUnregisterImage(requireNativePointer(), name)

    /**
     * Decodes an audio file from the given bytes and suspends until the command server confirms the
     * decode. The decoded audio is stored on the CommandServer.
     *
     * If the coroutine is cancelled after submission, the provisional audio source is deleted in
     * command order so a later successful decode cannot orphan it.
     *
     * Audio may be used to supply a referenced asset in a Rive file with [registerAudio].
     *
     * @param bytes The bytes of the audio file to decode.
     * @return A handle to the decoded audio.
     * @throws RiveAudioException If the audio could not be decoded, e.g. if the bytes are not a
     *    valid audio file.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveAudioException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun decodeAudio(bytes: ByteArray): AudioHandle =
        suspendNativeResourceRequest(::deleteAudio) { requestID ->
            AudioHandle(bridge.cppDecodeAudio(requireNativePointer(), requestID, bytes))
        }

    /**
     * Callback when audio is decoded, from [decodeAudio].
     *
     * @param requestID The request ID used when decoding the audio, used to complete the
     *    continuation.
     * @param audioHandle The handle of the decoded audio.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onAudioDecoded")
    internal fun onAudioDecoded(requestID: Long, audioHandle: AudioHandle) {
        resumeResourceRequest(requestID, audioHandle)
    }

    /**
     * Callback when audio fails to decode, from [decodeAudio]. This will resume the continuation
     * with an exception.
     *
     * @param requestID The request ID used when decoding the audio, used to complete the
     *    continuation.
     * @param error The error message describing the failure.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onAudioError")
    internal fun onAudioError(requestID: Long, error: String) {
        failNativeRequest(requestID, RiveAudioException("Failed to decode audio: $error"))
    }

    /**
     * Delete audio and free its resources. This is useful when you no longer need the audio and
     * want to free up memory. Counterpart to [decodeAudio].
     *
     * @param audioHandle The handle of the audio to delete.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun deleteAudio(audioHandle: AudioHandle) =
        bridge.cppDeleteAudio(requireNativePointer(), audioHandle.handle)

    /**
     * Register audio as an asset with the given name. This allows the audio to be used to fulfill a
     * referenced asset when loading a Rive file.
     *
     * The CommandServer will keep a reference to the audio. For it to be fully released, you must
     * unregister it with [unregisterAudio].
     *
     * Registrations are global to this command queue, meaning that the [name] will be used to
     * fulfill any file loaded by this command queue that references the asset with the same name.
     *
     * The same audio can be registered multiple times with different names, allowing it to fulfill
     * multiple referenced assets in all Rive files on this command queue.
     *
     * @param name The name of the referenced asset to fulfill. Must match the name in the zip file
     *    when exporting from Rive.
     * @param audioHandle The handle of the audio to register.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun registerAudio(name: String, audioHandle: AudioHandle) =
        bridge.cppRegisterAudio(requireNativePointer(), name, audioHandle.handle)

    /**
     * Unregister audio that was previously registered with [registerAudio]. This will remove the
     * reference to the audio from the CommandServer, allowing the memory to be freed if the audio
     * handle was also deleted with [deleteAudio].
     *
     * @param name The name of the referenced asset to unregister, the same used in [registerAudio].
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun unregisterAudio(name: String) = bridge.cppUnregisterAudio(requireNativePointer(), name)

    /**
     * Decodes a font file from the given bytes and suspends until the command server confirms the
     * decode. The bytes are for a font file, such as TTF. The decoded font is stored on the
     * CommandServer.
     *
     * If the coroutine is cancelled after submission, the provisional font is deleted in command
     * order so a later successful decode cannot orphan it.
     *
     * Fonts may be used to supply a referenced asset in a Rive file with [registerFont].
     *
     * @param bytes The bytes of the font file to decode.
     * @return A handle to the decoded font.
     * @throws RiveFontException If the font could not be decoded, e.g. if the bytes are not a valid
     *    font.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFontException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun decodeFont(bytes: ByteArray): FontHandle =
        suspendNativeResourceRequest(::deleteFont) { requestID ->
            FontHandle(bridge.cppDecodeFont(requireNativePointer(), requestID, bytes))
        }

    /**
     * Callback when a font is decoded, from [decodeFont].
     *
     * @param requestID The request ID used when decoding the font, used to complete the
     *    continuation.
     * @param fontHandle The handle of the decoded font.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFontDecoded")
    internal fun onFontDecoded(requestID: Long, fontHandle: FontHandle) {
        resumeResourceRequest(requestID, fontHandle)
    }

    /**
     * Callback when a font fails to decode, from [decodeFont]. This will resume the continuation
     * with an exception.
     *
     * @param requestID The request ID used when decoding the font, used to complete the
     *    continuation.
     * @param error The error message describing the failure.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onFontError")
    internal fun onFontError(requestID: Long, error: String) {
        failNativeRequest(requestID, RiveFontException("Failed to decode font: $error"))
    }

    /**
     * Delete a font and free its resources. This is useful when you no longer need the font and
     * want to free up memory. Counterpart to [decodeFont].
     *
     * @param fontHandle The handle of the font to delete.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun deleteFont(fontHandle: FontHandle) =
        bridge.cppDeleteFont(requireNativePointer(), fontHandle.handle)

    /**
     * Register a font as an asset with the given name. This allows the font to be used to fulfill a
     * referenced asset when loading a Rive file.
     *
     * The CommandServer will keep a reference to the font. For it to be fully released, you must
     * unregister it with [unregisterFont].
     *
     * Registrations are global to this command queue, meaning that the [name] will be used to
     * fulfill any file loaded by this command queue that references the asset with the same name.
     *
     * The same font can be registered multiple times with different names, allowing it to fulfill
     * multiple referenced assets in all Rive files on this command queue.
     *
     * @param name The name of the referenced asset to fulfill. Must match the name in the zip file
     *    when exporting from Rive.
     * @param fontHandle The handle of the font to register.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun registerFont(name: String, fontHandle: FontHandle) =
        bridge.cppRegisterFont(requireNativePointer(), name, fontHandle.handle)

    /**
     * Unregister a font that was previously registered with [registerFont]. This will remove the
     * reference to the font from the CommandServer, allowing the memory to be freed if the font
     * handle was also deleted with [deleteFont].
     *
     * @param name The name of the referenced asset to unregister, the same used in [registerFont].
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun unregisterFont(name: String) = bridge.cppUnregisterFont(requireNativePointer(), name)

    /**
     * Creates a blob from arbitrary bytes and suspends until the command server confirms the
     * decode. The blob is stored on the command server.
     *
     * If the coroutine is cancelled after submission, the provisional blob is deleted in command
     * order so a later successful decode cannot orphan it.
     *
     * @param bytes The binary data to copy into the blob.
     * @return A handle to the decoded blob.
     * @throws RiveBlobException If the blob could not be created.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveBlobException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun decodeBlob(bytes: ByteArray): BlobHandle =
        suspendNativeResourceRequest(::deleteBlob) { requestID ->
            BlobHandle(bridge.cppDecodeBlob(requireNativePointer(), requestID, bytes))
        }

    /**
     * Callback when a blob is decoded, from [decodeBlob].
     *
     * @param requestID The request ID used when decoding the blob, used to complete the
     *    continuation.
     * @param blobHandle The handle of the decoded blob.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onBlobDecoded")
    internal fun onBlobDecoded(requestID: Long, blobHandle: BlobHandle) {
        resumeResourceRequest(requestID, blobHandle)
    }

    /**
     * Callback when a blob fails to decode, from [decodeBlob]. This will resume the continuation
     * with an exception.
     *
     * @param requestID The request ID used when decoding the blob, used to complete the
     *    continuation.
     * @param error The error message describing the failure.
     */
    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onBlobError")
    internal fun onBlobError(requestID: Long, error: String) {
        // The current native BlobAsset decoder always returns true, even for empty data.
        // Keep this error path wired to the command queue's callback if that behavior changes.
        failNativeRequest(requestID, RiveBlobException("Failed to decode blob: $error"))
    }

    /**
     * Delete a blob and free its resources. This is useful when you no longer need the blob and
     * want to free up memory. Counterpart to [decodeBlob].
     *
     * @param blobHandle The handle of the blob to delete.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun deleteBlob(blobHandle: BlobHandle) =
        bridge.cppDeleteBlob(requireNativePointer(), blobHandle.handle)

    /**
     * Notify the state machine that the pointer (typically a user's touch) has moved. This is used
     * to interact with the state machine, triggering pointer events.
     *
     * The additional parameters are required for calculating the pointer position in artboard
     * space.
     *
     * @param stateMachineHandle The handle of the state machine to notify.
     * @param fit The fit mode of the artboard.
     * @param surfaceWidth The width of the surface the artboard is drawn to.
     * @param surfaceHeight The height of the surface the artboard is drawn to.
     * @param pointerID The ID of the pointer. Use the same ID for every event of one pointer.
     * @param pointerX The X coordinate of the pointer in surface space.
     * @param pointerY The Y coordinate of the pointer in surface space.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pointerMove(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
    ) = bridge.cppPointerMove(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY
    )

    /**
     * Notify the state machine that the pointer (typically a user's touch) has touched down with
     * [RivePointerButton.Primary]. This is used to interact with the state machine, triggering
     * pointer events.
     *
     * The additional parameters are required for calculating the pointer position in artboard
     * space.
     *
     * @param stateMachineHandle The handle of the state machine to notify.
     * @param fit The fit mode of the artboard.
     * @param surfaceWidth The width of the surface the artboard is drawn to.
     * @param surfaceHeight The height of the surface the artboard is drawn to.
     * @param pointerID The ID of the pointer. Use the same ID for every event of one pointer.
     * @param pointerX The X coordinate of the pointer in surface space.
     * @param pointerY The Y coordinate of the pointer in surface space.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pointerDown(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
    ): Unit = pointerDown(
        stateMachineHandle,
        fit,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY,
        RivePointerButton.Primary,
    )

    /**
     * Notify the state machine that the pointer (typically a user's touch) has touched down. This
     * is used to interact with the state machine, triggering pointer events.
     *
     * A press of [RivePointerButton.Secondary] or [RivePointerButton.Middle] reaches the state
     * machine only where one of its listeners responds to that button. A
     * [RivePointerButton.Primary] press always reaches it.
     *
     * The additional parameters are required for calculating the pointer position in artboard
     * space.
     *
     * @param stateMachineHandle The handle of the state machine to notify.
     * @param fit The fit mode of the artboard.
     * @param surfaceWidth The width of the surface the artboard is drawn to.
     * @param surfaceHeight The height of the surface the artboard is drawn to.
     * @param pointerID The ID of the pointer. Use the same ID for every event of one pointer.
     * @param pointerX The X coordinate of the pointer in surface space.
     * @param pointerY The Y coordinate of the pointer in surface space.
     * @param button The mouse button that was pressed. See [RivePointerButton] for how input maps
     *    to it.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pointerDown(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
        button: RivePointerButton,
    ): Unit = bridge.cppPointerDown(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY,
        button.nativeMapping
    )

    /**
     * Notify the state machine that the pointer (typically a user's touch) has lifted up, ending a
     * [RivePointerButton.Primary] press. This is used to interact with the state machine,
     * triggering pointer events.
     *
     * The additional parameters are required for calculating the pointer position in artboard
     * space.
     *
     * @param stateMachineHandle The handle of the state machine to notify.
     * @param fit The fit mode of the artboard.
     * @param surfaceWidth The width of the surface the artboard is drawn to.
     * @param surfaceHeight The height of the surface the artboard is drawn to.
     * @param pointerID The ID of the pointer. Use the same ID for every event of one pointer.
     * @param pointerX The X coordinate of the pointer in surface space.
     * @param pointerY The Y coordinate of the pointer in surface space.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pointerUp(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
    ): Unit = pointerUp(
        stateMachineHandle,
        fit,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY,
        RivePointerButton.Primary,
    )

    /**
     * Notify the state machine that the pointer (typically a user's touch) has lifted up. This is
     * used to interact with the state machine, triggering pointer events.
     *
     * A release of [RivePointerButton.Secondary] or [RivePointerButton.Middle] reaches the state
     * machine only when its press did. A [RivePointerButton.Primary] release always reaches it.
     *
     * Send a [RivePointerButton.Secondary] or [RivePointerButton.Middle] release only for a press
     * you sent with [pointerDown]. Otherwise it can pair with an earlier press of that pointer and
     * button that reached the state machine but was never released.
     *
     * The additional parameters are required for calculating the pointer position in artboard
     * space.
     *
     * @param stateMachineHandle The handle of the state machine to notify.
     * @param fit The fit mode of the artboard.
     * @param surfaceWidth The width of the surface the artboard is drawn to.
     * @param surfaceHeight The height of the surface the artboard is drawn to.
     * @param pointerID The ID of the pointer. Use the same ID for every event of one pointer.
     * @param pointerX The X coordinate of the pointer in surface space.
     * @param pointerY The Y coordinate of the pointer in surface space.
     * @param button The mouse button of the press that this release ends, because Android reports
     *    no buttons when a pointer goes up.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pointerUp(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
        button: RivePointerButton,
    ): Unit = bridge.cppPointerUp(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY,
        button.nativeMapping
    )

    /**
     * Ends a press without activating the target, then exits at the last known position.
     *
     * @param stateMachineHandle State machine that received the press.
     * @param fit Fit used to render the artboard.
     * @param surfaceWidth Surface width in pixels.
     * @param surfaceHeight Surface height in pixels.
     * @param pointerID Identifier of the pressed pointer.
     * @param pointerX Last known surface X coordinate.
     * @param pointerY Last known surface Y coordinate.
     * @throws RiveResourceClosedException If the worker has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun pointerCancel(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
    ) = bridge.cppPointerCancel(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY
    )

    /**
     * Notify the state machine that the pointer (typically a user's touch) has exited the surface.
     * This is used to interact with the state machine, triggering pointer events.
     *
     * The additional parameters are required for calculating the pointer position in artboard
     * space.
     *
     * @param stateMachineHandle The handle of the state machine to notify.
     * @param fit The fit mode of the artboard.
     * @param surfaceWidth The width of the surface the artboard is drawn to.
     * @param surfaceHeight The height of the surface the artboard is drawn to.
     * @param pointerID The ID of the pointer. Use the same ID for every event of one pointer.
     * @param pointerX The X coordinate of the pointer in surface space.
     * @param pointerY The Y coordinate of the pointer in surface space.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun pointerExit(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        pointerX: Float,
        pointerY: Float,
    ) = bridge.cppPointerExit(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        pointerX,
        pointerY
    )

    /**
     * Says whether the host can lock the pointer. Until it can, every ask is refused.
     *
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun canLockPointer(stateMachineHandle: StateMachineHandle, value: Boolean) =
        bridge.cppCanLockPointer(requireNativePointer(), stateMachineHandle.handle, value)

    /**
     * Answers a lock [pointerLockWanted] asked for, or says the platform took the lock away.
     *
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun pointerLockChanged(stateMachineHandle: StateMachineHandle, locked: Boolean) =
        bridge.cppPointerLockChanged(requireNativePointer(), stateMachineHandle.handle, locked)

    /**
     * Moves a locked pointer by a distance in surface space.
     *
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun pointerMoveRelative(
        stateMachineHandle: StateMachineHandle,
        fit: Fit,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        movementX: Float,
        movementY: Float,
    ) = bridge.cppPointerMoveRelative(
        requireNativePointer(),
        stateMachineHandle.handle,
        fit.nativeMapping,
        fit.alignment.nativeMapping,
        fit.scaleFactor,
        surfaceWidth,
        surfaceHeight,
        pointerID,
        movementX,
        movementY
    )

    /**
     * The pointer a state machine wants locked, or null. Asks arrive only after
     * [canLockPointer], and deleting the state machine leaves it at null.
     */
    internal fun pointerLockWanted(stateMachineHandle: StateMachineHandle): StateFlow<Int?> =
        pointerLockWishes.getOrPut(stateMachineHandle) { MutableStateFlow(null) }

    @Keep // Called from JNI
    @Suppress("Unused")
    @JvmName("onPointerLockWanted")
    internal fun onPointerLockWanted(
        stateMachineHandle: StateMachineHandle,
        wanted: Boolean,
        pointerID: Int,
    ) {
        pointerLockWishes[stateMachineHandle]?.value = pointerID.takeIf { wanted }
    }

    /**
     * Resizes an artboard to match the dimensions of the given surface.
     *
     * ℹ️ This is required when setting the fit type to [Fit.Layout], where the artboard is expected
     * to match the dimensions of the surface it is drawn to and layout its children within those
     * bounds.
     *
     * @param artboardHandle The handle of the artboard to resize.
     * @param surface The surface whose width and height will be used to resize the artboard.
     * @param scaleFactor The scale factor to apply when resizing. The artboard will be resized to
     *    surface dimensions divided by this factor.
     * @throws RiveResourceClosedException If this command queue has been disposed or [surface] has
     *    been closed.
     * @throws RiveIncompatibleResourceException If [surface] is owned by another command queue.
     */
    @Throws(
        RiveResourceClosedException::class,
        RiveIncompatibleResourceException::class
    )
    fun resizeArtboard(
        artboardHandle: ArtboardHandle,
        surface: RiveSurface,
        scaleFactor: Float = 1f,
    ) {
        checkOpen()
        surface.checkOpen()
        surface.requireOwnedBy(this)
        bridge.cppResizeArtboard(
            requireNativePointer(),
            artboardHandle.handle,
            surface.width,
            surface.height,
            scaleFactor
        )
    }

    /**
     * Resets an artboard to its original dimensions.
     *
     * ℹ️ This should be called if the artboard was previously resized with [resizeArtboard] and you
     * now have a fit type other than [Fit.Layout], to restore the artboard to its original size.
     *
     * @param artboardHandle The handle of the artboard to reset.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun resetArtboardSize(artboardHandle: ArtboardHandle) = bridge.cppResetArtboardSize(
        requireNativePointer(),
        artboardHandle.handle
    )

    /**
     * Set the volume multiplier for an artboard.
     *
     * This is a fire-and-forget operation. Invalid handles are reported through the global
     * artboard error callback and logged by [onArtboardError].
     *
     * @param artboardHandle The handle of the artboard to update.
     * @param volume The volume multiplier to apply.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    fun setArtboardVolume(artboardHandle: ArtboardHandle, volume: Float) =
        bridge.cppSetArtboardVolume(
            requireNativePointer(),
            nextRequestID.getAndIncrement(),
            artboardHandle.handle,
            volume
        )

    /**
     * Draw the artboard with the given state machine.
     *
     * Unchanged draws are skipped when this surface already presents the same artboard revision
     * and presentation parameters. This does not advance or settle the state machine.
     *
     * @param artboardHandle The handle of the artboard to draw.
     * @param stateMachineHandle The handle of the state machine to use for drawing.
     * @param surface The surface to draw to.
     * @param fit The fit mode of the artboard.
     * @param clearColor The color to clear the surface with before drawing, in AARRGGBB format.
     * @throws RiveResourceClosedException If this command queue has been disposed or [surface] has
     *    been closed.
     * @throws RiveIncompatibleResourceException If [surface] is owned by another command queue.
     */
    @Throws(
        RiveResourceClosedException::class,
        RiveIncompatibleResourceException::class
    )
    fun draw(
        artboardHandle: ArtboardHandle,
        stateMachineHandle: StateMachineHandle,
        surface: RiveSurface,
        fit: Fit,
        clearColor: Int = Color.TRANSPARENT,
    ) {
        checkOpen()
        val surfaceNativePointer = surface.requireNativePointer()
        surface.requireOwnedBy(this)
        bridge.cppDraw(
            requireNativePointer(),
            renderContext.nativeObjectPointer,
            surfaceNativePointer,
            surface.drawKey.handle,
            artboardHandle.handle,
            stateMachineHandle.handle,
            surface.width,
            surface.height,
            fit.nativeMapping,
            fit.alignment.nativeMapping,
            fit.scaleFactor,
            clearColor
        )
    }

    /**
     * Cancel a pending coalesced draw for the given draw key.
     *
     * This is used by [RiveSurface.close] to prevent a queued draw from presenting to a surface
     * that is being disposed. Cancellation is best-effort within command server batching: draws
     * already admitted to execution may still complete.
     *
     * @param drawKey The draw key to cancel.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun cancelDraw(drawKey: DrawKey) =
        bridge.cppCancelDraw(requireNativePointer(), drawKey.handle)

    /**
     * Renders the current state of an artboard/state machine pair into an off-screen buffer that
     * can be used for snapshot comparisons.
     *
     * ⚠️ Unlike other CommandQueue methods, this method is synchronous and blocks the calling
     * thread.
     *
     * @param artboardHandle The handle of the artboard to draw.
     * @param stateMachineHandle The handle of the state machine to advance/draw.
     * @param surface The surface to draw to, likely created from [createImageSurface].
     * @param buffer The byte array buffer to render into. Must be at least width * height * 4 bytes
     *    in size.
     * @param width The width of the buffer to render.
     * @param height The height of the buffer to render.
     * @param fit Fit to use when drawing.
     * @param clearColor Clear color used prior to drawing, defaults to transparent.
     * @throws RiveDrawToBufferException If the buffer could not be drawn to for any reason. Further
     *    details can be found in the exception message.
     * @throws RiveResourceClosedException If this command queue has been disposed or [surface] has
     *    been closed.
     * @throws RiveIncompatibleResourceException If [surface] is owned by another command queue.
     */
    @Throws(
        RiveResourceClosedException::class,
        RiveIncompatibleResourceException::class,
        RiveDrawToBufferException::class
    )
    fun drawToBuffer(
        artboardHandle: ArtboardHandle,
        stateMachineHandle: StateMachineHandle,
        surface: RiveSurface,
        buffer: ByteArray,
        width: Int,
        height: Int,
        fit: Fit = Fit.Contain(),
        clearColor: Int = Color.TRANSPARENT,
    ) {
        checkOpen()
        val surfaceNativePointer = surface.requireNativePointer()
        surface.requireOwnedBy(this)
        bridge.cppDrawToBuffer(
            requireNativePointer(),
            renderContext.nativeObjectPointer,
            surfaceNativePointer,
            surface.drawKey.handle,
            artboardHandle.handle,
            stateMachineHandle.handle,
            width,
            height,
            fit.nativeMapping,
            fit.alignment.nativeMapping,
            fit.scaleFactor,
            clearColor,
            buffer
        )
    }

    /**
     * Enqueue arbitrary Kotlin code to be run on the command server thread.
     *
     * This allows executing Kotlin-side logic in the context of the command server thread. This can
     * be useful for operations that need to be queued orderly with other commands, such as freeing
     * resources that should only be freed after prior commands using them have completed.
     *
     * This is an escape hatch for Android-specific edge cases. Features that apply across Rive
     * runtimes must be implemented through the shared command and message protocol instead.
     *
     * The operation is fire-and-forget, so no response is expected.
     *
     * @param work The lambda to execute on the command server thread.
     * @throws RiveResourceClosedException If this command queue has been disposed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun runOnCommandServer(work: () -> Unit) =
        bridge.cppRunOnCommandServer(requireNativePointer(), work)

    /**
     * The map of all pending continuations, keyed by request ID. Entries are added when a suspend
     * request is made, and removed when the request is completed.
     *
     * @see [suspendNativeRequest]
     */
    private val pendingContinuations = ConcurrentHashMap<Long, CancellableContinuation<Any>>()

    /**
     * Cleanup actions for pending requests that create native resources.
     *
     * The action remains registered until completion so a resource delivered after cancellation
     * can still be deleted. Requests whose JNI submission returns a provisional handle may run the
     * same action earlier; each action is guarded so cleanup is scheduled at most once.
     */
    private val pendingResourceCleanups = ConcurrentHashMap<Long, (Any) -> Unit>()

    /**
     * Cancels all pending native requests because command queue disposal prevents any later JNI
     * callback from completing them.
     */
    private fun cancelPendingContinuations() {
        pendingContinuations.values.toList().forEach { cont ->
            cont.cancel(
                CancellationException("RiveWorker was disposed before operation could complete.")
            )
        }
        pendingContinuations.clear()
        // Native shutdown owns all remaining resources, and no callbacks can arrive after it.
        pendingResourceCleanups.clear()
    }

    /**
     * A monotonically increasing request ID used to identify JNI requests. This allows pairing
     * outgoing requests with incoming callbacks.
     *
     * @see [suspendNativeRequest]
     */
    private val nextRequestID = AtomicLong()

    init {
        // Publish the receiver only after all callback-visible Kotlin state has been initialized.
        bridge.cppStartMessageDelivery(cppPointer.pointer, this)
    }

    /**
     * Completes a pending resource request and arranges cleanup if cancellation occurs before the
     * resumed value reaches the awaiting coroutine.
     *
     * This is the success counterpart to [suspendNativeResourceRequest]. That function stores the
     * continuation and its cleanup action under [requestID]. A native success callback passes the
     * confirmed [resource] here to consume both entries.
     *
     * A missing continuation means the caller cancelled before native completion. In that case,
     * any retained cleanup action deletes the newly delivered resource immediately.
     *
     * @param requestID The request ID associated with the native resource creation.
     * @param resource The resource handle delivered by native code.
     * @return True if a pending continuation was removed and resumed, or false if cancellation had
     *    already removed it. Cancellation may still prevent the resumed value from reaching the
     *    awaiting coroutine.
     * @see [suspendNativeResourceRequest]
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T : Any> resumeResourceRequest(requestID: Long, resource: T): Boolean {
        val cleanup = pendingResourceCleanups.remove(requestID)

        @Suppress("UNCHECKED_CAST")
        val continuation =
            pendingContinuations.remove(requestID) as? CancellableContinuation<T>
        if (continuation == null) {
            cleanup?.invoke(resource)
            return false
        }
        continuation.resume(resource) {
            cleanup?.invoke(resource)
        }
        return true
    }

    /**
     * Fails a pending native request and discards any resource cleanup awaiting successful output.
     *
     * This is the failure counterpart to both [suspendNativeResourceRequest] and
     * [suspendNativeRequest]. Resource requests install an additional cleanup action, while
     * non-resource requests install only a continuation. Removing both entries supports either
     * request type.
     *
     * @param requestID The request ID associated with the failed operation.
     * @param throwable The typed exception reported by the native listener.
     * @see [suspendNativeResourceRequest]
     * @see [suspendNativeRequest]
     */
    private fun failNativeRequest(requestID: Long, throwable: Throwable) {
        pendingResourceCleanups.remove(requestID)
        pendingContinuations.remove(requestID)?.resumeWithException(throwable)
    }

    /**
     * Runs [work] immediately when already on Main, or dispatches it to Main otherwise. Dispatch
     * mechanics remain internal so callers can express Main-confined operations as regular lambdas.
     *
     * @param context The coroutine context used to query and dispatch to Main.
     * @param onFailure Handles a failure to dispatch or execute [work].
     * @param work The work that must run on Main.
     */
    private fun runOrDispatchOnMain(
        context: CoroutineContext,
        onFailure: (Throwable) -> Unit,
        work: () -> Unit,
    ) {
        try {
            val main = Dispatchers.Main.immediate
            if (main.isDispatchNeeded(context)) {
                main.dispatch(context) {
                    try {
                        work()
                    } catch (t: Throwable) {
                        onFailure(t)
                    }
                }
            } else {
                work()
            }
        } catch (t: Throwable) {
            onFailure(t)
        }
    }

    /**
     * Makes a cancellable JNI request that creates a native resource.
     *
     * The caller's continuation remains responsible for the request while JNI submission alone is
     * dispatched to Main. Submission, cancellation handling, and cleanup are serialized on Main,
     * so request state needs no additional synchronization. This avoids an intermediate dispatcher
     * handoff that could otherwise drop a confirmed handle while returning it to the caller.
     *
     * JNI submission synchronously returns the provisional handle reserved by the command queue.
     * Cancellation queues deletion immediately after creation, without waiting for the command
     * server's confirmation callback to be polled.
     * Native callbacks complete the stored request through [resumeResourceRequest] on success or
     * [failNativeRequest] on failure.
     *
     * TODO: Refactor suspension functionality into an interior utility class.
     *
     * @param cleanup Queues deletion of a submitted resource.
     * @param nativeFn Submits native work and returns its provisional handle.
     * @return The resource handle after native creation is confirmed.
     * @throws CancellationException If the coroutine is cancelled before the confirmed resource
     *    reaches the caller.
     * @see [resumeResourceRequest]
     * @see [failNativeRequest]
     */
    @Throws(CancellationException::class)
    private suspend inline fun <reified T : Any> suspendNativeResourceRequest(
        crossinline cleanup: (T) -> Unit,
        crossinline nativeFn: (Long) -> T,
    ): T = suspendCancellableCoroutine { cont ->
        val requestID = nextRequestID.getAndIncrement()
        var provisionalResource: T? = null // Accessed only by work serialized on Main.
        var cleanupScheduled = false // Accessed only by work serialized on Main.
        // Confirmation delivery and direct cancellation can both request deletion. Route them
        // through one Main-confined action so the native resource is deleted at most once.
        val cleanupOnce: (Any) -> Unit = { value ->
            runOrDispatchOnMain(
                context = cont.context,
                onFailure = { t ->
                    // Worker disposal also releases its native resources, so cleanup can race
                    // safely with shutdown without replacing the caller's cancellation.
                    RiveLog.e(COMMAND_QUEUE_TAG, t) {
                        "Failed to clean up resource for cancelled request $requestID"
                    }
                }
            ) {
                if (!cleanupScheduled) {
                    cleanupScheduled = true
                    @Suppress("UNCHECKED_CAST")
                    cleanup(value as T)
                }
            }
        }

        // Invoked when the caller cancels. Remove the callback state and promptly delete any
        // provisional handle. Cancellation before submission is handled by the guard below.
        cont.invokeOnCancellation {
            runOrDispatchOnMain(
                context = cont.context,
                onFailure = { t ->
                    // A retained cleanup remains a fallback if confirmation is later polled.
                    RiveLog.e(COMMAND_QUEUE_TAG, t) {
                        "Failed to process cancellation for resource request $requestID"
                    }
                }
            ) {
                pendingContinuations.remove(requestID)
                pendingResourceCleanups.remove(requestID)
                provisionalResource?.let(cleanupOnce)
            }
        }

        // These failures occur before JNI returns a handle, so there is no resource to clean up.
        val failBeforeProvisionalHandle: (Throwable) -> Unit = { throwable ->
            pendingContinuations.remove(requestID)
            pendingResourceCleanups.remove(requestID)
            // Exceptional resume is ignored if cancellation won, avoiding a check-then-act race.
            cont.resumeWithException(throwable)
        }

        runOrDispatchOnMain(
            context = cont.context,
            onFailure = failBeforeProvisionalHandle
        ) {
            if (cont.isCancelled) {
                return@runOrDispatchOnMain // Cancellation happened before submission was scheduled.
            }

            @Suppress("UNCHECKED_CAST")
            pendingContinuations[requestID] = cont as CancellableContinuation<Any>
            pendingResourceCleanups[requestID] = cleanupOnce

            provisionalResource = nativeFn(requestID)
        }
    }

    /**
     * Make a JNI request that returns a value of type [T], split across a callback.
     * The native function is called with a new, monotonically increasing request ID.
     * [suspendCancellableCoroutine] is used to suspend the calling coroutine until the native
     * callback returns. This generates a "continuation" that is stored in a map based on the
     * request ID. When the native callback is invoked, it retrieves the continuation from the map
     * and resumes it with the result.
     *
     * Request registration and JNI submission are deliberately confined to Main. Although native
     * command enqueueing is synchronized, Main provides a stable ordering boundary for suspending
     * requests alongside message polling and Android resource-lifecycle work. Keeping one boundary
     * makes command ordering predictable and simplifies coordination with cleanup paths where the
     * order of resource creation, use, and deletion is significant.
     *
     * @param nativeFn A lambda function invoked by the caller, using trailing lambda syntax, which
     *    takes the request ID as a parameter and performs the JNI function call.
     * @return The result of the JNI function call.
     * @throws CancellationException If the coroutine is cancelled before the native callback
     *    returns, the continuation is removed from the map and a [CancellationException] is thrown.
     */
    @Throws(CancellationException::class)
    private suspend inline fun <reified T> suspendNativeRequest(
        crossinline nativeFn: (Long) -> Unit,
    ): T = withContext(Dispatchers.Main.immediate) {
        // Preserve the request-ordering boundary.
        suspendCancellableCoroutine { cont ->
            val requestID = nextRequestID.getAndIncrement()

            // Store the continuation
            @Suppress("UNCHECKED_CAST")
            pendingContinuations[requestID] = cont as CancellableContinuation<Any>

            cont.invokeOnCancellation {
                pendingContinuations.remove(requestID)
            }

            try {
                nativeFn(requestID)
            } catch (t: Throwable) {
                // Bridge calls can fail before native work is accepted, for example if JNI raises
                // an exception. Do not leave a continuation waiting for a callback that cannot come.
                pendingContinuations.remove(requestID)
                throw t
            }
        }
    }
}

/**
 * A handle to a Rive file on the CommandServer. Created with [CommandQueue.loadFile] and deleted
 * with [CommandQueue.deleteFile].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class FileHandle(val handle: Long) {
    override fun toString(): String = "FileHandle($handle)"
}

/**
 * A handle to an artboard instance on the CommandServer. Created with
 * [CommandQueue.createDefaultArtboardConfirmed] or
 * [CommandQueue.createArtboardByNameConfirmed] and deleted with [CommandQueue.deleteArtboard].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class ArtboardHandle(val handle: Long) {
    override fun toString(): String = "ArtboardHandle($handle)"
}

/**
 * A handle to a state machine instance on the CommandServer. Created with
 * [CommandQueue.createDefaultStateMachineConfirmed] or
 * [CommandQueue.createStateMachineByNameConfirmed] and deleted with
 * [CommandQueue.deleteStateMachine].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class StateMachineHandle(val handle: Long) {
    override fun toString(): String = "StateMachineHandle($handle)"
}

/**
 * A handle to a view model instance on the CommandServer. Created with
 * [CommandQueue.createViewModelInstanceConfirmed] and deleted with
 * [CommandQueue.deleteViewModelInstance].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class ViewModelInstanceHandle(val handle: Long) {
    override fun toString(): String = "ViewModelInstanceHandle($handle)"
}

/**
 * A handle to a RenderImage on the CommandServer. Created with [CommandQueue.decodeImage] and
 * deleted with [CommandQueue.deleteImage].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class ImageHandle(val handle: Long) {
    override fun toString(): String = "ImageHandle($handle)"
}

/**
 * A handle to a AudioSource on the CommandServer. Created with [CommandQueue.decodeAudio] and
 * deleted with [CommandQueue.deleteAudio].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class AudioHandle(val handle: Long) {
    override fun toString(): String = "AudioHandle($handle)"
}

/**
 * A handle to a Font on the CommandServer. Created with [CommandQueue.decodeFont] and deleted with
 * [CommandQueue.deleteFont].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class FontHandle(val handle: Long) {
    override fun toString(): String = "FontHandle($handle)"
}

/**
 * A handle to a Blob on the CommandServer. Created with [CommandQueue.decodeBlob] and deleted with
 * [CommandQueue.deleteBlob].
 *
 * @param handle The handle issued by the native CommandQueue.
 */
@JvmInline
value class BlobHandle(val handle: Long) {
    /** Returns a diagnostic description of this native handle. */
    override fun toString(): String = "BlobHandle($handle)"
}

data class DefaultViewModelInfo(val viewModelName: String, val instanceName: String)

/**
 * A key used to uniquely identify a draw operation in the CommandQueue. This is useful when the
 * same CommandQueue issues multiple draw calls. If the same key is used before the render loop
 * flushes the queue, the previous draw call will be replaced with the new one.
 *
 * @param handle The handle issued by the native CommandQueue for this draw operation.
 */
@JvmInline
value class DrawKey(val handle: Long)

/**
 * Holds the native pointers to the listeners used by the CommandQueue. Android uses only one
 * listener of each type to simplify lifetime management. This is as opposed to a listener for each
 * handle.
 *
 * This class is constructed from C++.
 */
@Keep // Called from JNI
data class Listeners(
    val fileListener: Long,
    val artboardListener: Long,
    val stateMachineListener: Long,
    val viewModelInstanceListener: Long,
    val imageListener: Long,
    val audioListener: Long,
    val fontListener: Long,
    val blobListener: Long,
    val runtimeMessageListener: Long,
) : AutoCloseable {
    private external fun cppDelete(
        fileListener: Long,
        artboardListener: Long,
        stateMachineListener: Long,
        viewModelInstanceListener: Long,
        imageListener: Long,
        audioListener: Long,
        fontListener: Long,
        blobListener: Long,
        runtimeMessageListener: Long,
    )

    /**
     * Dispose of the listeners and free their resources. This should be called when the
     * CommandQueue is disposed.
     */
    override fun close() = cppDelete(
        fileListener,
        artboardListener,
        stateMachineListener,
        viewModelInstanceListener,
        imageListener,
        audioListener,
        fontListener,
        blobListener,
        runtimeMessageListener,
    )
}
