package app.rive.core

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Build
import android.view.Surface
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import app.rive.RiveInitializationException
import app.rive.RiveLog
import app.rive.RiveRenderException
import app.rive.RiveResourceClosedException
import app.rive.RiveShutdownException

/**
 * A backend agnostic rendering context base class. Implementers contain the necessary state for
 * Rive to render, both in Kotlin and with associated native objects.
 *
 * Meant for use with a single [CommandQueue].
 *
 * ⚠️ As it contains native resources, it implements [CheckableAutoCloseable] and should be
 * [closed][CheckableAutoCloseable.close] when no longer needed, unless it is passed to a
 * [CommandQueue], in which case it assumes ownership of this object and will close it when it is
 * disposed.
 */
internal abstract class RenderContext : CheckableAutoCloseable {
    /** The native pointer to the backend-specific RenderContext object. */
    abstract val nativeObjectPointer: Long

    private val closer = CloseOnce("RenderContext") {
        dispose()
    }

    /** Disposes backend-specific resources. */
    protected abstract fun dispose()

    override fun close() = closer.close()
    override val closed: Boolean
        get() = closer.closed

    /**
     * Creates a backend-specific [RiveSurface] from an Android [CloseableSurface].
     *
     * ⚠️ The returned [RiveSurface] must be [closed][RiveSurface.close] when no longer needed.
     *
     * @param surface Owned Android surface source to render against.
     * @param drawKey The key used to uniquely identify the draw operation in the CommandQueue.
     * @param commandQueue The owning command queue. The created surface acquires a reference so it
     *    can later schedule ordered disposal.
     * @return The created [RiveSurface].
     * @throws RiveRenderException If the backend cannot create a renderable surface.
     * @throws RiveResourceClosedException If the surface cannot acquire the disposed Rive worker.
     */
    @Throws(RiveRenderException::class, RiveResourceClosedException::class)
    internal abstract fun createSurface(
        surface: CloseableSurface,
        drawKey: DrawKey,
        commandQueue: CommandQueue,
    ): RiveSurface

    /**
     * Creates an off-screen [RiveSurface] that renders into a pixel buffer instead of an Android
     * [Surface]. This surface can be used to capture rendered output for tasks such as snapshot
     * testing.
     *
     * ⚠️ The returned [RiveSurface] must be [closed][RiveSurface.close] when no longer needed.
     *
     * @param width The width of the surface in pixels.
     * @param height The height of the surface in pixels.
     * @param drawKey The key used to uniquely identify the draw operation in the CommandQueue.
     * @param commandQueue The owning command queue. The created surface acquires a reference so it
     *    can later schedule ordered disposal.
     * @return The created [RiveSurface].
     * @throws IllegalArgumentException If the requested dimensions are invalid.
     * @throws RiveRenderException If the backend cannot create an off-screen surface.
     * @throws RiveResourceClosedException If the surface cannot acquire the disposed Rive worker.
     */
    @Throws(
        IllegalArgumentException::class,
        RiveRenderException::class,
        RiveResourceClosedException::class
    )
    internal abstract fun createImageSurface(
        width: Int,
        height: Int,
        drawKey: DrawKey,
        commandQueue: CommandQueue,
    ): RiveSurface
}

/**
 * OpenGL ES rendering context implementation of [RenderContext].
 *
 * It wraps an initialized EGL display, config, and context for rendering with OpenGL ES 2.0. Invoke
 * [RenderContextGL] via its companion object to allocate EGL resources safely.
 *
 * ⚠️ As it contains native resources, it implements [CheckableAutoCloseable] and should be
 * [closed][CheckableAutoCloseable.close] when no longer needed, unless it is passed to a
 * [CommandQueue], in which case it assumes ownership of this object and will close it when it is
 * disposed.
 *
 * @param display The EGL display.
 * @param config The EGL config.
 * @param context The EGL context.
 * @throws RiveInitializationException If unable to initialize native OpenGL resources.
 */
internal data class RenderContextGL internal constructor(
    val display: EGLDisplay,
    val config: EGLConfig,
    val context: EGLContext,
) : RenderContext(),
    CheckableAutoCloseable {
    private external fun cppConstructor(display: Long, context: Long): Long
    private external fun cppDelete(pointer: Long)

    /** Destroys an EGL surface after switching away from it when current. */
    private external fun cppDestroySurface(contextPointer: Long, surface: Long): Int

    /**
     * Releases an EGL surface, keeping the worker's EGL context current when possible.
     *
     * If the worker cannot switch to its background pbuffer first, it unbinds the EGL context,
     * still destroys the surface so it is not leaked, and makes the pbuffer current again if the
     * context still works. If that also fails, the render context is marked as lost.
     *
     * Call on the command-server thread, before releasing the Android backing surface.
     * @param surface Window or capture pbuffer surface owned by this context.
     * @throws RiveShutdownException If destroying the surface fails.
     */
    @WorkerThread
    fun destroySurface(surface: EGLSurface) {
        val error = cppDestroySurface(nativeObjectPointer, surface.nativeHandle)
        if (error != EGL14.EGL_SUCCESS) {
            throw RiveShutdownException(
                "Unable to destroy EGL surface: ${EGLError.errorString(error)}"
            )
        }
    }

    /** Creates a native GL surface wrapper for an EGL surface. */
    private external fun cppCreateSurface(eglSurface: Long, width: Int, height: Int): Long

    companion object {
        const val TAG = "Rive/RenderContextGL"

        /**
         * Creates an initialized [RenderContextGL], cleaning up any partially allocated EGL
         * resources if initialization fails.
         *
         * @return The initialized [RenderContextGL].
         * @throws RiveInitializationException If creating EGL or native context resources fails.
         */
        operator fun invoke(): RenderContextGL = create()

        /**
         * Creates an initialized [RenderContextGL] using injectable EGL and context factories.
         *
         * Allocates the display first, then creates the config, context, and [RenderContextGL]
         * instance inside a failure boundary that destroys any created context and terminates the
         * display if any step throws.
         *
         * @param displayFactory Allocates and initializes the EGL display.
         * @param configFactory Chooses an EGL config for the display.
         * @param contextFactory Creates an EGL context for the display and config.
         * @param destroyContext Destroys a created EGL context during failure cleanup.
         * @param terminateDisplay Terminates an initialized EGL display during failure cleanup.
         * @param renderContextFactory Constructs [RenderContextGL] and initializes native state.
         * @return The initialized [RenderContextGL].
         * @throws Throwable Rethrows any initialization failure after cleanup completes.
         */
        @VisibleForTesting
        internal fun create(
            displayFactory: () -> EGLDisplay = ::createDisplay,
            configFactory: (EGLDisplay) -> EGLConfig = ::createConfig,
            contextFactory: (EGLDisplay, EGLConfig) -> EGLContext = ::createContext,
            destroyContext: (EGLDisplay, EGLContext) -> Boolean = EGL14::eglDestroyContext,
            terminateDisplay: (EGLDisplay) -> Boolean = EGL14::eglTerminate,
            renderContextFactory: (EGLDisplay, EGLConfig, EGLContext) -> RenderContextGL =
                ::RenderContextGL,
        ): RenderContextGL {
            val display = displayFactory()
            var context: EGLContext? = null
            try {
                val config = configFactory(display)
                context = contextFactory(display, config)
                return renderContextFactory(display, config, context)
            } catch (failure: Throwable) {
                cleanupPartiallyInitializedEGL(
                    display = display,
                    context = context,
                    destroyContext = destroyContext,
                    terminateDisplay = terminateDisplay,
                    failure = failure,
                )
            }
        }

        /**
         * Destroys any partially initialized EGL context and terminates [display] before
         * rethrowing [failure].
         */
        private fun cleanupPartiallyInitializedEGL(
            display: EGLDisplay,
            context: EGLContext?,
            destroyContext: (EGLDisplay, EGLContext) -> Boolean,
            terminateDisplay: (EGLDisplay) -> Boolean,
            failure: Throwable,
        ): Nothing {
            if (context != null) {
                try {
                    if (!destroyContext(display, context)) {
                        RiveLog.e(TAG) { "eglDestroyContext failed during RenderContextGL cleanup" }
                    }
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
            try {
                if (!terminateDisplay(display)) {
                    RiveLog.e(TAG) { "eglTerminate failed during RenderContextGL cleanup" }
                }
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }

        /**
         * Gets and initializes the EGL display.
         *
         * @throws RiveInitializationException If unable to get or initialize the EGL display.
         */
        private fun createDisplay(): EGLDisplay {
            RiveLog.d(TAG) { "Getting EGL display" }
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                val error = EGLError.errorString(EGL14.eglGetError())
                RiveLog.e(TAG) { "eglGetDisplay failed with error: $error" }
                throw RiveInitializationException("Unable to get EGL display", Throwable(error))
            }

            RiveLog.d(TAG) { "Initializing EGL" }
            val majorVersion = IntArray(1)
            val minorVersion = IntArray(1)
            if (!EGL14.eglInitialize(display, majorVersion, 0, minorVersion, 0)) {
                val error = EGLError.errorString(EGL14.eglGetError())
                RiveLog.e(TAG) { "eglInitialize failed with error: $error" }
                throw RiveInitializationException("Unable to initialize EGL", Throwable(error))
            }
            RiveLog.d(TAG) { "EGL initialized with version ${majorVersion[0]}.${minorVersion[0]}" }

            return display
        }

        /**
         * Chooses an EGL config for OpenGL ES 2.0 windowed rendering with 8 bits per channel RGBA
         * and 8 bits for the stencil buffer.
         *
         * @param display The EGL display.
         * @throws RiveInitializationException If unable to find a suitable EGL config.
         */
        private fun createConfig(display: EGLDisplay): EGLConfig {
            val configAttributes = intArrayOf(
                // We want OpenGL ES 2.0
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                // Request both window and pbuffer surfaces
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                // 8 bits per channel RGBA
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                // No depth buffer
                EGL14.EGL_DEPTH_SIZE, 0,
                // 8 bits for the stencil buffer
                EGL14.EGL_STENCIL_SIZE, 8,
                EGL14.EGL_NONE
            )

            RiveLog.d(TAG) { "Choosing EGL config" }
            val numConfigs = IntArray(1)
            val configs = arrayOfNulls<EGLConfig>(1)
            val success = EGL14.eglChooseConfig(
                display,
                configAttributes,
                0,
                configs,
                0,
                configs.size,
                numConfigs,
                0
            )
            if (!success) {
                val error = EGLError.errorString(EGL14.eglGetError())
                RiveLog.e(TAG) { "eglChooseConfig failed with error: $error" }
                throw RiveInitializationException(
                    "EGL config creation failed: $error",
                    Throwable(error)
                )
            } else if (numConfigs[0] <= 0 || configs[0] == null) {
                RiveLog.e(TAG) { "eglChooseConfig could not find a suitable config" }
                throw RiveInitializationException("Unable to find a suitable EGL config")
            } else {
                val chosenConfig = configs[0]!!
                fun attr(name: Int): Int {
                    val value = IntArray(1)
                    EGL14.eglGetConfigAttrib(display, chosenConfig, name, value, 0)
                    return value[0]
                }

                RiveLog.d(TAG) {
                    "EGL config chosen successfully:\n" +
                        "  R=${attr(EGL14.EGL_RED_SIZE)}\n" +
                        "  G=${attr(EGL14.EGL_GREEN_SIZE)}\n" +
                        "  B=${attr(EGL14.EGL_BLUE_SIZE)}\n" +
                        "  A=${attr(EGL14.EGL_ALPHA_SIZE)}\n" +
                        "  Depth=${attr(EGL14.EGL_DEPTH_SIZE)}\n" +
                        "  Stencil=${attr(EGL14.EGL_STENCIL_SIZE)}"
                }

                return chosenConfig
            }
        }

        /**
         * Creates an EGL context for OpenGL ES 2.0 rendering.
         *
         * @param display The EGL display.
         * @param config The EGL config.
         * @throws RiveInitializationException If unable to create the EGL context.
         */
        private fun createContext(display: EGLDisplay, config: EGLConfig): EGLContext {
            val contextAttributes = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION,
                2,
                EGL14.EGL_NONE
            )
            RiveLog.d(TAG) { "Creating EGL context" }
            val context = EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                contextAttributes,
                0
            )
            if (context == EGL14.EGL_NO_CONTEXT) {
                val error = EGLError.errorString(EGL14.eglGetError())
                RiveLog.e(TAG) { "eglCreateContext failed with error: $error" }
                throw RiveInitializationException("Unable to create EGL context", Throwable(error))
            }

            return context
        }
    }

    private val cppPointer = UniquePointer(
        cppConstructor(display.nativeHandle, context.nativeHandle),
        TAG
    ) { pointer ->
        RiveLog.d(TAG) { "Deleting RenderContextGL native object" }
        cppDelete(pointer)
    }

    /** The native pointer to the RenderContextGL object. */
    override val nativeObjectPointer: Long
        get() = cppPointer.pointer

    /**
     * Disposes of the EGL context and display, and deletes the native RenderContextGL object.
     *
     * Each step runs even if an earlier one fails, so one failure does not leak the remaining
     * resources.
     *
     * @throws RiveShutdownException If unable to destroy the EGL context or terminate the EGL
     *    display. When both fail, the first failure is thrown.
     */
    override fun dispose() {
        RiveLog.d(TAG) { "Destroying EGL context" }
        val destroyFailure = if (EGL14.eglDestroyContext(display, context)) {
            null
        } else {
            val error = EGLError.errorString(EGL14.eglGetError())
            RiveLog.e(TAG) { "eglDestroyContext failed with error: $error" }
            RiveShutdownException("Unable to destroy EGL context", Throwable(error))
        }

        RiveLog.d(TAG) { "Terminating EGL display" }
        val terminateFailure = if (EGL14.eglTerminate(display)) {
            null
        } else {
            val error = EGLError.errorString(EGL14.eglGetError())
            RiveLog.e(TAG) { "eglTerminate failed with error: $error" }
            RiveShutdownException("Unable to terminate EGL display", Throwable(error))
        }

        cppPointer.close()
        (destroyFailure ?: terminateFailure)?.let { throw it }
    }

    /**
     * Creates a [RiveSurfaceGL] from the given Android [CloseableSurface].
     *
     * ⚠️ The returned [RiveSurface] must be [closed][RiveSurface.close] when no longer needed.
     *
     * @param surface Owned Android surface source to render against.
     * @param drawKey The key used to uniquely identify the draw operation in the CommandQueue.
     * @param commandQueue The owning command queue. The created surface acquires a reference so it
     *    can later schedule ordered disposal.
     * @return The created [RiveSurfaceGL].
     * @throws RiveRenderException If the backing Android surface is invalid or EGL window surface
     *    creation fails.
     * @throws RiveResourceClosedException If the surface cannot acquire the disposed Rive worker.
     */
    @Throws(RiveRenderException::class, RiveResourceClosedException::class)
    override fun createSurface(
        surface: CloseableSurface,
        drawKey: DrawKey,
        commandQueue: CommandQueue,
    ): RiveSurface {
        if (!surface.surface.isValid) {
            throw RiveRenderException("Unable to create Android Surface")
        }

        RiveLog.d(TAG) { "Creating EGL window surface" }
        val eglSurface = EGL14.eglCreateWindowSurface(
            display,
            config,
            surface.surface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            val error = EGLError.errorString(EGL14.eglGetError())
            RiveLog.e(TAG) { "eglCreateWindowSurface failed with error: $error" }
            throw RiveRenderException("Unable to create EGL surface", Throwable(error))
        }

        var nativeSurface = 0L
        return try {
            val width = surface.width
            val height = surface.height
            RiveLog.d(TAG) { "Created EGL surface ($width x $height)" }

            nativeSurface = cppCreateSurface(eglSurface.nativeHandle, width, height)

            val riveSurface = RiveSurfaceGL(
                eglSurface,
                this,
                surface,
                commandQueue,
                nativeSurface,
                drawKey,
                width,
                height,
                surface.resizable
            )
            nativeSurface = 0L
            riveSurface
        } catch (e: Throwable) {
            // Do not leak the EGL surface if we failed to create the RiveSurfaceGL wrapper.
            EGL14.eglDestroySurface(display, eglSurface)
            if (nativeSurface != 0L) {
                RiveSurface.cppDeleteSurface(nativeSurface)
            }
            throw e
        }
    }

    /**
     * Creates an off-screen [RiveSurface] that renders into an EGL PBuffer. This surface can be
     * used to capture rendered output for tasks such as snapshot testing.
     *
     * ⚠️ The returned [RiveSurface] must be [closed][RiveSurface.close] when no longer needed.
     *
     * @param width The width of the surface in pixels.
     * @param height The height of the surface in pixels.
     * @param drawKey The key used to uniquely identify the draw operation in the CommandQueue.
     * @param commandQueue The owning command queue. The created surface acquires a reference so it
     *    can later schedule ordered disposal.
     * @return The created [RiveSurface].
     * @throws IllegalArgumentException If [width] or [height] is not positive.
     * @throws RiveRenderException If EGL PBuffer surface creation fails.
     * @throws RiveResourceClosedException If the surface cannot acquire the disposed Rive worker.
     */
    @Throws(
        IllegalArgumentException::class,
        RiveRenderException::class,
        RiveResourceClosedException::class
    )
    override fun createImageSurface(
        width: Int,
        height: Int,
        drawKey: DrawKey,
        commandQueue: CommandQueue,
    ): RiveSurface {
        require(width > 0 && height > 0) { "Image surfaces require a positive width and height." }
        RiveLog.d(TAG) { "Creating EGL PBuffer surface ($width x $height)" }
        val attrs = intArrayOf(
            EGL14.EGL_WIDTH,
            width,
            EGL14.EGL_HEIGHT,
            height,
            EGL14.EGL_NONE
        )
        val eglSurface = EGL14.eglCreatePbufferSurface(display, config, attrs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            val error = EGLError.errorString(EGL14.eglGetError())
            RiveLog.e(TAG) { "eglCreatePbufferSurface failed with error: $error" }
            throw RiveRenderException("Unable to create EGL PBuffer surface", Throwable(error))
        }

        var nativeSurface = 0L
        return try {
            nativeSurface = cppCreateSurface(eglSurface.nativeHandle, width, height)
            val riveSurface = RiveSurfaceGLPBuffer(
                eglSurface,
                this,
                commandQueue,
                nativeSurface,
                drawKey,
                width,
                height
            )
            nativeSurface = 0L
            riveSurface
        } catch (e: Throwable) {
            // Do not leak the EGL surface if we failed to create the RiveSurfaceGLPBuffer wrapper.
            EGL14.eglDestroySurface(display, eglSurface)
            if (nativeSurface != 0L) {
                RiveSurface.cppDeleteSurface(nativeSurface)
            }
            throw e
        }
    }
}

/**
 * Vulkan rendering context implementation of [RenderContext].
 *
 * Native code owns the Vulkan instance, device, Android surface, swapchain, and Rive Vulkan
 * context. Kotlin owns only the Android [Surface] wrapper lifetime and opaque native handles.
 *
 * @throws RiveInitializationException If native Vulkan resources cannot be initialized.
 */
internal class RenderContextVulkan :
    RenderContext(),
    CheckableAutoCloseable {
    private external fun cppConstructor(enableDebugNames: Boolean): Long
    private external fun cppDelete(pointer: Long)

    companion object {
        const val TAG = "Rive/RenderContextVulkan"
    }

    private val cppPointer = UniquePointer(
        cppConstructor(enableDebugNames = supportsVulkanDebugNames(Build.HARDWARE)),
        TAG,
    ) { pointer ->
        RiveLog.d(TAG) { "Deleting RenderContextVulkan native object" }
        cppDelete(pointer)
    }

    /** The native pointer to the RenderContextVulkan object. */
    override val nativeObjectPointer: Long
        get() = cppPointer.pointer

    override fun dispose() = cppPointer.close()

    @Throws(RiveRenderException::class, RiveResourceClosedException::class)
    override fun createSurface(
        surface: CloseableSurface,
        drawKey: DrawKey,
        commandQueue: CommandQueue,
    ): RiveSurface = RiveSurfaceVulkan.create(this, surface, commandQueue, drawKey)

    @Throws(
        IllegalArgumentException::class,
        RiveRenderException::class,
        RiveResourceClosedException::class
    )
    override fun createImageSurface(
        width: Int,
        height: Int,
        drawKey: DrawKey,
        commandQueue: CommandQueue,
    ): RiveSurface = RiveSurfaceVulkanImage.create(this, width, height, commandQueue, drawKey)
}

/**
 * Determines whether optional Vulkan object names are safe for this Android graphics stack.
 *
 * Android's emulator drivers currently crash in `vkSetDebugUtilsObjectNameEXT`, so object names
 * are disabled there without disabling Vulkan rendering itself.
 *
 * @param hardware Android's hardware identifier.
 * @return `false` for recognized emulator hardware and `true` otherwise.
 */
private fun supportsVulkanDebugNames(hardware: String): Boolean = when (hardware) {
    "goldfish", "ranchu", "gce_x86" -> false
    else -> true
}
