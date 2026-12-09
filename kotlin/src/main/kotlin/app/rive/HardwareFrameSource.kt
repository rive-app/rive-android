package app.rive

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.RequiresApi
import androidx.annotation.VisibleForTesting
import app.rive.core.ImageReaderSurface
import app.rive.core.RiveSurface
import app.rive.core.RiveWorker
import app.rive.core.traceSection

/**
 * Supplies hardware bitmap frames and the Rive surface into which those frames are rendered.
 *
 * Implementations own their callback infrastructure, but [surface] remains open after [stop] so
 * [HardwareRenderBuffer] can dispose buffered bitmaps before closing the surface in queue order.
 */
internal interface HardwareFrameSource {
    /** Surface into which the owning Rive worker renders. */
    val surface: RiveSurface

    /**
     * Sets the receiver for subsequent frames and failures, or clears it when [listener] is null.
     *
     * @param listener Receiver for frame-source events, or null to stop delivering events.
     */
    fun setListener(listener: Listener?)

    /** Stops callback delivery and waits for any in flight callback for this source to finish. */
    fun stop()

    /** Receives frames and acquisition failures from a [HardwareFrameSource]. */
    interface Listener {
        /**
         * Publishes a newly acquired hardware bitmap.
         *
         * @param bitmap Bitmap whose ownership transfers to the listener.
         */
        fun onFrame(bitmap: Bitmap)

        /**
         * Reports a failure while acquiring or wrapping a frame.
         *
         * @param failure Failure encountered by the frame source.
         */
        fun onFailure(failure: Throwable)
    }
}

/** Creates a [HardwareFrameSource] for a fixed-size hardware render buffer. */
internal fun interface HardwareFrameSourceFactory {
    /**
     * Creates a frame source owned by [riveWorker].
     *
     * @param width Frame width in pixels.
     * @param height Frame height in pixels.
     * @param riveWorker Worker that owns the returned source's surface.
     * @return The created frame source.
     * @throws RiveRenderException If the frame source or render surface cannot be created.
     * @throws RiveResourceClosedException If [riveWorker] has been disposed.
     */
    fun create(width: Int, height: Int, riveWorker: RiveWorker): HardwareFrameSource
}

/**
 * Thread safe reference counted shared [HandlerThread] for [AndroidHardwareFrameSource]
 * callbacks.
 */
internal class SharedImageReaderThread(
    private val threadFactory: () -> HandlerThread = {
        HandlerThread("Rive/ImageReader").apply { start() }
    },
    private val handlerFactory: (HandlerThread) -> Handler = { Handler(it.looper) },
) {
    private class ActiveThread(val thread: HandlerThread, val handler: Handler)

    private val lock = Any()

    // Guarded by lock.
    private var active: ActiveThread? = null

    // Guarded by lock.
    private var refCount = 0

    /** Acquires a shared callback [Handler], starting a new [HandlerThread] when needed. */
    fun acquire(): Handler {
        synchronized(lock) {
            val existing = active
            val current = if (existing != null && existing.thread.isAlive) {
                existing
            } else {
                val created = startThread()
                active = created
                created
            }
            refCount++
            return current.handler
        }
    }

    /** Releases a shared callback reference and quits the thread when the last reference drops. */
    fun release() {
        val threadToQuit = synchronized(lock) {
            check(refCount > 0) { "SharedImageReaderThread released without a matching acquire" }
            refCount--
            if (refCount == 0) {
                val releasedThread = active?.thread
                active = null
                releasedThread
            } else {
                null
            }
        }
        threadToQuit?.quitSafely()
    }

    private fun startThread(): ActiveThread {
        val thread = threadFactory()
        val handler = try {
            handlerFactory(thread)
        } catch (failure: Throwable) {
            thread.quitSafely()
            throw failure
        }
        return ActiveThread(thread, handler)
    }
}

/** Android [ImageReader]-backed implementation used by the public hardware buffer constructor. */
@RequiresApi(Build.VERSION_CODES.Q)
internal class AndroidHardwareFrameSource @VisibleForTesting internal constructor(
    private val imageReaderHandler: Handler,
    private val imageReader: ImageReader,
    override val surface: RiveSurface,
    private val releaseThread: () -> Unit = sharedThread::release,
) : HardwareFrameSource {
    companion object : HardwareFrameSourceFactory {
        private val sharedThread = SharedImageReaderThread()

        /**
         * Creates an Android frame source and transfers its [ImageReader] to the returned surface.
         *
         * @param width Frame width in pixels.
         * @param height Frame height in pixels.
         * @param riveWorker Worker that owns the returned Rive surface.
         * @return The created frame source.
         * @throws RiveRenderException If the reader or render surface cannot be created.
         * @throws RiveResourceClosedException If [riveWorker] has been disposed.
         */
        override fun create(width: Int, height: Int, riveWorker: RiveWorker): HardwareFrameSource {
            val handler = sharedThread.acquire()
            var reader: ImageReader? = null
            var readerSurface: ImageReaderSurface? = null
            var createdSurface: RiveSurface? = null
            return try {
                val createdReader = ImageReader.newInstance(
                    width,
                    height,
                    PixelFormat.RGBA_8888,
                    2,
                    HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or
                        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
                )
                reader = createdReader
                val closeableSurface = ImageReaderSurface(createdReader)
                readerSurface = closeableSurface
                val surface = riveWorker.createRiveSurface(closeableSurface)
                createdSurface = surface
                AndroidHardwareFrameSource(handler, createdReader, surface)
            } catch (failure: Throwable) {
                try {
                    // A created RiveSurface owns the ImageReaderSurface; before that point, the
                    // frame-source factory retains responsibility for the reader-backed surface.
                    when {
                        createdSurface != null -> createdSurface.close()
                        readerSurface != null -> readerSurface.close()
                        else -> reader?.close()
                    }
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
                try {
                    sharedThread.release()
                } catch (releaseFailure: Throwable) {
                    failure.addSuppressed(releaseFailure)
                }
                throw failure
            }
        }
    }

    private val srgbColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    private val callbackLock = Any()

    // Guarded by callbackLock.
    private var stopped = false

    @Volatile
    private var listener: HardwareFrameSource.Listener? = null

    override fun setListener(listener: HardwareFrameSource.Listener?) {
        this.listener = listener
        imageReader.setOnImageAvailableListener(
            if (listener ==
                null
            ) {
                null
            } else {
                ImageReader.OnImageAvailableListener(::onImageAvailable)
            },
            if (listener == null) null else imageReaderHandler,
        )
    }

    override fun stop() {
        var shouldRelease = false
        try {
            synchronized(callbackLock) {
                shouldRelease = !stopped
                stopped = true
                setListener(null)
            }
        } finally {
            if (shouldRelease) {
                releaseThread()
            }
        }
    }

    /** Acquires, wraps, and publishes the latest image available from [reader]. */
    private fun onImageAvailable(reader: ImageReader) {
        synchronized(callbackLock) {
            if (stopped) {
                return
            }
            acquireAndPublishFrame(reader)
        }
    }

    private fun acquireAndPublishFrame(reader: ImageReader) {
        val activeListener = listener ?: return
        try {
            val image = traceSection(
                "Rive/RenderBuffer/Hardware/Callback/AcquireLatestImage"
            ) {
                reader.acquireLatestImage()
            } ?: return

            var hardwareBuffer: HardwareBuffer? = null
            val wrappedBitmap = try {
                traceSection("Rive/RenderBuffer/Hardware/Callback/WrapHardwareBuffer") {
                    val buffer = image.hardwareBuffer
                        ?: throw RiveRenderException("Image did not provide a HardwareBuffer")
                    hardwareBuffer = buffer
                    Bitmap.wrapHardwareBuffer(buffer, srgbColorSpace)
                        ?: throw RiveRenderException("Failed to wrap HardwareBuffer as Bitmap")
                }
            } finally {
                hardwareBuffer?.close()
                image.close()
            }

            activeListener.onFrame(wrappedBitmap)
        } catch (failure: Exception) {
            listener?.onFailure(failure)
        } catch (failure: Error) {
            listener?.onFailure(failure)
            throw failure
        }
    }
}
