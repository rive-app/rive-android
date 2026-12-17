package app.rive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.rive.core.AudioEngine
import app.rive.core.AudioHandle
import app.rive.core.FontHandle
import app.rive.core.ImageHandle
import app.rive.core.RiveWorker
import kotlinx.coroutines.awaitCancellation

const val RIVE_WORKER_TAG = "Rive/Worker"

/**
 * A [RiveWorker] is the worker that runs Rive in a thread. It holds all of the state, including
 * assets ([images][ImageHandle], [audio][AudioHandle], and [fonts][FontHandle]), [RiveFile]s,
 * [artboards][Artboard], state machines, and [view model instances][ViewModelInstance].
 *
 * The lifetime of the Rive worker reference created by this composable is managed by this
 * composable. It releases that reference when it falls out of scope. The worker fully disposes once
 * any other Rive resources that acquired it, such as files, assets, or surfaces, are also closed.
 *
 * This function throws a [RiveInitializationException] if the Rive worker cannot be created. If
 * you want to handle failure gracefully, use [rememberRiveWorkerOrNull] instead.
 *
 * @param tracingEnabled Whether native draw/advance tracing is enabled for the worker.
 * @param renderBackend Preferred render backend. OpenGL is used by default to preserve backward
 *    compatibility. Vulkan is available for higher performance and may become the default in a
 *    future release. If Vulkan is requested below Android API 29 / Android 10, or Vulkan native
 *    initialization fails, the worker may fall back to OpenGL. Known compatibility issues can
 *    override this preference or restrict fallback.
 * @param precompileShaders Whether to start background warmup of common Rive draw shaders.
 *    Create the worker ahead of drawing to give compilation time to finish. Requires parallel
 *    compilation support on OpenGL and does not precompile GPU Canvas shaders. Vulkan
 *    temporarily skips warmup on PowerVR GPUs. Changing this option recreates the worker.
 * @return The created [RiveWorker].
 * @throws RiveInitializationException If the Rive worker cannot be created for any reason.
 * @see RiveWorker
 * @see rememberRiveWorkerOrNull
 */
@Composable
@Throws(RiveInitializationException::class)
fun rememberRiveWorker(
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    tracingEnabled: Boolean = false,
    precompileShaders: Boolean = false,
): RiveWorker {
    val errorState = remember { mutableStateOf<Throwable?>(null) }
    val riveWorker = rememberRiveWorkerOrNull(
        errorState,
        tracingEnabled = tracingEnabled,
        renderBackend = renderBackend,
        precompileShaders = precompileShaders,
    )
    return riveWorker ?: throw RiveInitializationException(
        "Failed to create Rive worker",
        errorState.value,
    )
}

/**
 * Compatibility overload. Message delivery is always automatic, including when [autoPoll] is false.
 *
 * @param autoPoll Ignored. Remove this argument to use the replacement overload.
 * @see rememberRiveWorker
 */
@Deprecated(
    "Workers always deliver messages automatically. Use the overload without autoPoll.",
    ReplaceWith(
        "rememberRiveWorker(renderBackend = renderBackend, " +
            "tracingEnabled = tracingEnabled, precompileShaders = precompileShaders)"
    )
)
@Suppress("UNUSED_PARAMETER")
@Composable
@Throws(RiveInitializationException::class)
fun rememberRiveWorker(
    autoPoll: Boolean,
    tracingEnabled: Boolean = false,
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    precompileShaders: Boolean = false,
): RiveWorker = rememberRiveWorker(
    renderBackend = renderBackend,
    tracingEnabled = tracingEnabled,
    precompileShaders = precompileShaders,
)

/**
 * A nullable variant of [rememberRiveWorker] that returns null if the Rive worker cannot be
 * created.
 *
 * Use this variant if you want to handle the failure of Rive worker creation gracefully, which may
 * be desirable in production.
 *
 * @param errorState A mutable state that holds the error if the Rive worker creation fails. Useful
 *    if you want to display or pass the error. It keeps the first error until you set it to null.
 * @param tracingEnabled Whether native draw/advance tracing is enabled for the worker.
 * @param renderBackend Preferred render backend. OpenGL is used by default to preserve backward
 *    compatibility. Vulkan is available for higher performance and may become the default in a
 *    future release. If Vulkan is requested below Android API 29 / Android 10, or Vulkan native
 *    initialization fails, the worker may fall back to OpenGL. Known compatibility issues can
 *    override this preference or restrict fallback.
 * @param precompileShaders Whether to start shader warmup, as in [rememberRiveWorker].
 *    Changing this option recreates the worker.
 * @return The created [RiveWorker], or null if creation failed.
 * @see rememberRiveWorker
 */
@Composable
fun rememberRiveWorkerOrNull(
    errorState: MutableState<Throwable?> = mutableStateOf(null),
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    tracingEnabled: Boolean = false,
    precompileShaders: Boolean = false,
): RiveWorker? = rememberRiveWorkerImpl(
    errorState,
    tracingEnabled,
    deferred = false,
    renderBackend,
    precompileShaders,
)

/**
 * Compatibility overload. Message delivery is always automatic, including when [autoPoll] is false.
 *
 * @param autoPoll Ignored. Remove this argument to use the replacement overload.
 * @see rememberRiveWorkerOrNull
 */
@Deprecated(
    "Workers always deliver messages automatically. Use the overload without autoPoll.",
    ReplaceWith(
        "rememberRiveWorkerOrNull(errorState = errorState, renderBackend = renderBackend, " +
            "tracingEnabled = tracingEnabled, precompileShaders = precompileShaders)"
    )
)
@Suppress("UNUSED_PARAMETER")
@Composable
fun rememberRiveWorkerOrNull(
    errorState: MutableState<Throwable?> = mutableStateOf(null),
    autoPoll: Boolean,
    tracingEnabled: Boolean = false,
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    precompileShaders: Boolean = false,
): RiveWorker? = rememberRiveWorkerOrNull(
    errorState = errorState,
    renderBackend = renderBackend,
    tracingEnabled = tracingEnabled,
    precompileShaders = precompileShaders,
)

/**
 * A [rememberRiveWorker] that can render GPU Canvas content. Outside of composition, use
 * `RiveWorker(enableGPUCanvas = true)`.
 *
 * GPU Canvas content draws through a deferred renderer, which does not improve rendering
 * performance yet. This function will be removed once every Rive worker can render GPU Canvas
 * content.
 *
 * This function throws a [RiveInitializationException] if the Rive worker cannot be created. If
 * you want to handle failure gracefully, use [rememberDeferredRiveWorkerOrNull] instead.
 *
 * @param tracingEnabled Whether native draw/advance tracing is enabled for the worker.
 * @param renderBackend Preferred render backend, with the same fallback as [rememberRiveWorker].
 * @param precompileShaders Whether to start background warmup of common Rive draw shaders.
 *    Create the worker ahead of drawing to give compilation time to finish. Requires parallel
 *    compilation support on OpenGL and does not precompile GPU Canvas shaders. Vulkan
 *    temporarily skips warmup on PowerVR GPUs. Changing this option recreates the worker.
 * @return The created [RiveWorker].
 * @throws RiveInitializationException If the Rive worker cannot be created for any reason.
 * @see rememberDeferredRiveWorkerOrNull
 */
@ExperimentalDeferredRendering
@Composable
@Throws(RiveInitializationException::class)
fun rememberDeferredRiveWorker(
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    tracingEnabled: Boolean = false,
    precompileShaders: Boolean = false,
): RiveWorker {
    val errorState = remember { mutableStateOf<Throwable?>(null) }
    val riveWorker = rememberDeferredRiveWorkerOrNull(
        errorState,
        tracingEnabled = tracingEnabled,
        renderBackend = renderBackend,
        precompileShaders = precompileShaders,
    )
    return riveWorker ?: throw RiveInitializationException(
        "Failed to create Rive worker",
        errorState.value,
    )
}

/**
 * Compatibility overload. Message delivery is always automatic, including when [autoPoll] is false.
 *
 * @param autoPoll Ignored. Remove this argument to use the replacement overload.
 * @see rememberDeferredRiveWorker
 */
@ExperimentalDeferredRendering
@Deprecated(
    "Workers always deliver messages automatically. Use the overload without autoPoll.",
    ReplaceWith(
        "rememberDeferredRiveWorker(renderBackend = renderBackend, " +
            "tracingEnabled = tracingEnabled, precompileShaders = precompileShaders)"
    )
)
@Suppress("UNUSED_PARAMETER")
@Composable
@Throws(RiveInitializationException::class)
fun rememberDeferredRiveWorker(
    autoPoll: Boolean,
    tracingEnabled: Boolean = false,
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    precompileShaders: Boolean = false,
): RiveWorker = rememberDeferredRiveWorker(
    renderBackend = renderBackend,
    tracingEnabled = tracingEnabled,
    precompileShaders = precompileShaders,
)

/**
 * A nullable variant of [rememberDeferredRiveWorker] that returns null if the Rive worker cannot be
 * created.
 *
 * Use this variant if you want to handle the failure of Rive worker creation gracefully, which may
 * be desirable in production.
 *
 * This function will be removed once every Rive worker can render GPU Canvas content.
 *
 * @param errorState A mutable state that holds the error if the Rive worker creation fails. Useful
 *    if you want to display or pass the error. It keeps the first error until you set it to null.
 * @param renderBackend Preferred render backend, with the same fallback as [rememberRiveWorker].
 * @param tracingEnabled Whether native draw/advance tracing is enabled for the worker.
 * @param precompileShaders Whether to start shader warmup, as in [rememberDeferredRiveWorker].
 *    Changing this option recreates the worker.
 * @return The created [RiveWorker], or null if creation failed.
 * @see rememberDeferredRiveWorker
 */
@ExperimentalDeferredRendering
@Composable
fun rememberDeferredRiveWorkerOrNull(
    errorState: MutableState<Throwable?> = mutableStateOf(null),
    renderBackend: RenderBackend = RenderBackend.OpenGL,
    tracingEnabled: Boolean = false,
    precompileShaders: Boolean = false,
): RiveWorker? = rememberRiveWorkerImpl(
    errorState,
    tracingEnabled,
    deferred = true,
    renderBackend,
    precompileShaders,
)

/** Owns worker references and audio lifecycle integration for all public worker composables. */
@Composable
private fun rememberRiveWorkerImpl(
    errorState: MutableState<Throwable?>,
    tracingEnabled: Boolean,
    deferred: Boolean,
    renderBackend: RenderBackend,
    precompileShaders: Boolean,
): RiveWorker? {
    val lifecycleOwner = LocalLifecycleOwner.current
    // Deferred is fixed per queue because files import through the mode's factory, so a change
    // rebuilds the worker.
    val worker = remember(renderBackend, deferred, precompileShaders) {
        runCatching {
            RiveWorker(
                renderBackend = renderBackend,
                tracingEnabled = tracingEnabled,
                enableGPUCanvas = deferred,
                precompileShaders = precompileShaders,
            )
        }
            .onFailure {
                if (errorState.value == null) {
                    errorState.value = it
                }
                RiveLog.e(RIVE_WORKER_TAG) { "Failed to create Rive worker: ${it.message}" }
            }.getOrNull()
    }

    // Apply runtime tracing toggle changes without recreating the worker.
    LaunchedEffect(worker, tracingEnabled) {
        if (worker == null) return@LaunchedEffect
        worker.setTracingEnabled(tracingEnabled)
    }

    /*
     * Manage audio engine start/stop state based on the surrounding lifecycle. Acquires a reference
     * when RESUMED and releases when exiting RESUMED.
     */
    LaunchedEffect(worker, lifecycleOwner) {
        if (worker == null) return@LaunchedEffect

        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            AudioEngine.acquire()
            try {
                // Wait while RESUMED - the coroutine will be cancelled when lifecycle exits RESUMED
                awaitCancellation()
            } finally {
                // Release the audio engine reference when exiting RESUMED state
                AudioEngine.release()
            }
        }
    }

    // Disposes the Rive worker when it falls out of scope.
    DisposableEffect(worker) {
        if (worker == null) return@DisposableEffect onDispose {}

        onDispose {
            worker.release(RIVE_WORKER_TAG, "Compose dispose")
        }
    }

    return worker
}
