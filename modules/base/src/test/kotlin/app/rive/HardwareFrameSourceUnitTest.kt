@file:OptIn(ExperimentalHardwareBitmapRendering::class)

package app.rive

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Trace
import app.rive.core.RiveSurface
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HardwareFrameSourceUnitTest : FunSpec({
    beforeSpec {
        mockkStatic(Trace::class)
        every { Trace.beginSection(any()) } just runs
        every { Trace.endSection() } just runs
        mockkStatic(ColorSpace::class)
        every { ColorSpace.get(any<ColorSpace.Named>()) } returns mockk()
    }

    afterSpec {
        unmockkStatic(ColorSpace::class)
        unmockkStatic(Trace::class)
    }

    test("SharedImageReaderThread reuses one thread across active acquires until final release") {
        val threads = mutableListOf<HandlerThread>()
        val pool = createTestThreadPool(threads)
        val first = pool.acquire()
        val second = pool.acquire()

        pool.release()
        verify(exactly = 0) { threads.single().quitSafely() }
        pool.release()

        threads.shouldHaveSize(1)
        first shouldBeSameInstanceAs second
        verify(exactly = 1) { threads.single().quitSafely() }
    }

    test("SharedImageReaderThread starts a fresh thread after final release") {
        val threads = mutableListOf<HandlerThread>()
        val pool = createTestThreadPool(threads)
        val first = pool.acquire()
        pool.release()

        val second = pool.acquire()
        pool.release()

        threads.shouldHaveSize(2)
        second shouldNotBeSameInstanceAs first
        verify(exactly = 1) { threads[0].quitSafely() }
        verify(exactly = 1) { threads[1].quitSafely() }
    }

    test("SharedImageReaderThread quits created thread and preserves refCount on handler error") {
        var failHandler = true
        val threads = mutableListOf<HandlerThread>()
        val pool = createTestThreadPool(threads, handlerFactory = {
            if (failHandler) throw IllegalStateException("Handler creation failed")
            mockk(relaxed = true)
        })

        shouldThrow<IllegalStateException> { pool.acquire() }
        failHandler = false
        pool.acquire()
        pool.release()

        threads.shouldHaveSize(2)
        verify(exactly = 1) { threads[0].quitSafely() }
        verify(exactly = 1) { threads[1].quitSafely() }
    }

    test("close returns during readback and queues surface close behind the callback") {
        val executor = Executors.newSingleThreadExecutor()
        val handler = mockk<Handler>()
        every { handler.post(any()) } answers {
            executor.execute(firstArg<Runnable>())
            true
        }
        val reader = mockk<ImageReader>(relaxed = true)
        val callback = slot<ImageReader.OnImageAvailableListener>()
        every { reader.setOnImageAvailableListener(capture(callback), any()) } just runs
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        every { reader.acquireLatestImage() } answers {
            started.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            null
        }
        val surface = mockk<RiveSurface>(relaxed = true)
        val released = CountDownLatch(1)
        val source = AndroidHardwareFrameSource(handler, reader, surface, released::countDown)
        source.setListener(mockk(relaxed = true))
        try {
            val read = executor.submit { callback.captured.onImageAvailable(reader) }
            started.await(2, TimeUnit.SECONDS).shouldBeTrue()
            source.close()
            source.close()
            verify(exactly = 0) { surface.close() }
            released.count shouldBe 1L
            finish.countDown()
            read.get(2, TimeUnit.SECONDS)
            released.await(2, TimeUnit.SECONDS).shouldBeTrue()
            callback.captured.onImageAvailable(reader)
            verify(exactly = 1) { reader.acquireLatestImage() }
            verify(exactly = 1) { surface.close() }
            verify(exactly = 1) { handler.post(any()) }
        } finally {
            finish.countDown()
            executor.shutdownNow()
        }
    }

    test("close inside a listener callback defers cleanup until the callback returns") {
        val cleanup = slot<Runnable>()
        val handler = mockk<Handler>()
        every { handler.post(capture(cleanup)) } returns true
        val releases = AtomicInteger(0)
        val imageReader = mockk<ImageReader>(relaxed = true)
        val listenerSlot = slot<ImageReader.OnImageAvailableListener>()
        val failureCount = AtomicInteger(0)
        every { imageReader.setOnImageAvailableListener(capture(listenerSlot), any()) } just runs
        every { imageReader.acquireLatestImage() } throws IllegalStateException("Reader closed")
        val source = AndroidHardwareFrameSource(
            handler,
            imageReader,
            mockk<RiveSurface>(relaxed = true),
            releaseThread = { releases.incrementAndGet() },
        )
        source.setListener(
            object : HardwareFrameSource.Listener {
                override fun onFrame(bitmap: Bitmap) {}

                override fun onFailure(failure: Throwable) {
                    failureCount.incrementAndGet()
                    source.close()
                }
            }
        )

        listenerSlot.captured.onImageAvailable(imageReader)

        releases.get() shouldBe 0
        cleanup.captured.run()
        failureCount.get() shouldBe 1
        releases.get() shouldBe 1
        verify(exactly = 1) { imageReader.setOnImageAvailableListener(null, null) }
    }
})

/** Records each mock thread in [threads] so tests can verify its lifetime. */
private fun createTestThreadPool(
    threads: MutableList<HandlerThread>,
    handlerFactory: (HandlerThread) -> Handler = { mockk(relaxed = true) },
): SharedImageReaderThread = SharedImageReaderThread(
    threadFactory = {
        mockk<HandlerThread>(relaxed = true).apply {
            every { quitSafely() } returns true
            threads.add(this)
        }
    },
    handlerFactory = handlerFactory,
)
