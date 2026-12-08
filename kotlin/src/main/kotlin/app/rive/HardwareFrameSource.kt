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
import app.rive.core.ImageReaderSurface
import app.rive.core.RiveSurface
import app.rive.core.RiveWorker
import app.rive.core.traceSection
import java.util.concurrent.atomic.AtomicBoolean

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
 * Reference counted shared [HandlerThread] for [AndroidHardwareFrameSource] [ImageReader] callbacks.
 */
internal class SharedImageReaderThread(
    private val threadFactory: () -> HandlerThread = {
        HandlerThread("Rive/ImageReader").apply { start() }
    },
    private val handlerFactory: (HandlerThread) -> Handler = { thread ->
        Handler(thread.looper)
    },
) {
    /** Lease keeping the shared [HandlerThread] alive until [release] is called. */
    internal interface Lease {
        /** Handler bound to the shared [HandlerThread]'s looper. */
        val handler: Handler

        /** Releases this lease, quitting the shared thread when the last lease is released. */
        fun release()
    }

    private val lock = Any()
    private var sharedThread: HandlerThread? = null
    private var sharedHandler: Handler? = null
    private var activeCount = 0

    /** Acquires a [Lease] backed by a live shared [HandlerThread], starting one if needed. */
    fun acquire(): Lease {
        val handler = synchronized(lock) {
            val existingThread = sharedThread
            val existingHandler = sharedHandler
            val resolvedHandler = if (
                existingThread != null &&
                existingHandler != null &&
                existingThread.isAlive
            ) {
                existingHandler
            } else {
                val createdThread = threadFactory()
                val createdHandler = try {
                    handlerFactory(createdThread)
                } catch (failure: Throwable) {
                    createdThread.quitSafely()
                    throw failure
                }
                sharedThread = createdThread
                sharedHandler = createdHandler
                createdHandler
            }
            activeCount += 1
            resolvedHandler
        }

        return object : Lease {
            private val released = AtomicBoolean(false)

            override val handler: Handler = handler

            override fun release() {
                if (!released.compareAndSet(false, true)) {
                    return
                }
                val threadToQuit = synchronized(lock) {
                    activeCount -= 1
                    if (activeCount == 0) {
                        val currentThread = sharedThread
                        sharedThread = null
                        sharedHandler = null
                        currentThread
                    } else {
                        null
                    }
                }
                threadToQuit?.quitSafely()
            }
        }
    }
}

/** Android [ImageReader] backed implementation used by the public hardware buffer constructor. */
@RequiresApi(Build.VERSION_CODES.Q)
internal class AndroidHardwareFrameSource internal constructor(
    private val threadLease: SharedImageReaderThread.Lease,
    private val imageReader: ImageReader,
    override val surface: RiveSurface,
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
        override fun create(width: Int, height: Int, riveWorker: RiveWorker): HardwareFrameSource =
            create(width, height, riveWorker, sharedThread)

        /**
         * Creates an Android frame source using [threadPool] for callback scheduling.
         *
         * @param width Frame width in pixels.
         * @param height Frame height in pixels.
         * @param riveWorker Worker that owns the returned Rive surface.
         * @param threadPool Shared thread pool supplying the callback handler lease.
         * @return The created frame source.
         * @throws RiveRenderException If the reader or render surface cannot be created.
         * @throws RiveResourceClosedException If [riveWorker] has been disposed.
         */
        internal fun create(
            width: Int,
            height: Int,
            riveWorker: RiveWorker,
            threadPool: SharedImageReaderThread,
        ): HardwareFrameSource {
            val lease = threadPool.acquire()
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
                AndroidHardwareFrameSource(lease, createdReader, surface)
            } catch (failure: Throwable) {
                try {
                    // A created RiveSurface owns the ImageReaderSurface; before that point, the
                    // frame source factory retains responsibility for the reader backed surface.
                    when {
                        createdSurface != null -> createdSurface.close()
                        readerSurface != null -> readerSurface.close()
                        else -> reader?.close()
                    }
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
                try {
                    lease.release()
                } catch (releaseFailure: Throwable) {
                    failure.addSuppressed(releaseFailure)
                }
                throw failure
            }
        }
    }

    private val srgbColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    private val callbackLock = Any()

    @Volatile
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
            if (listener == null) null else threadLease.handler,
        )
    }

    override fun stop() {
        stopped = true
        try {
            synchronized(callbackLock) {
                setListener(null)
            }
        } finally {
            // Listener removal can fail after the reader changes state; the lease is still ours.
            threadLease.release()
        }
    }

    /** Acquires, wraps, and publishes the latest image available from [reader]. */
    private fun onImageAvailable(reader: ImageReader) {
        synchronized(callbackLock) {
            if (stopped) {
                return
            }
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
}
