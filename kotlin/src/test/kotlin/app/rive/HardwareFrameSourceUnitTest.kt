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
import io.kotest.matchers.booleans.shouldBeFalse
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

    test("SharedImageReaderThread starts a fresh thread after full release or dead thread") {
        var secondAlive = true
        val threads = mutableListOf<HandlerThread>()
        val pool = createTestThreadPool(threads) { index ->
            if (index == 1) ({ secondAlive }) else ({ true })
        }
        pool.acquire()
        pool.release()
        val liveHandler = pool.acquire()
        secondAlive = false

        val replacementHandler = pool.acquire()
        pool.release()
        verify(exactly = 0) { threads[2].quitSafely() }
        pool.release()

        threads.shouldHaveSize(3)
        threads[0] shouldNotBeSameInstanceAs threads[1]
        threads[1] shouldNotBeSameInstanceAs threads[2]
        replacementHandler shouldNotBeSameInstanceAs liveHandler
        verify(exactly = 1) { threads[0].quitSafely() }
        verify(exactly = 1) { threads[2].quitSafely() }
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

    test("stop suppresses late callbacks, waits for in-flight callback, and releases thread once") {
        val releases = AtomicInteger(0)
        val imageReader = mockk<ImageReader>(relaxed = true)
        val listenerSlot = slot<ImageReader.OnImageAvailableListener>()
        val inFlightStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val stopReturned = CountDownLatch(1)
        every { imageReader.setOnImageAvailableListener(capture(listenerSlot), any()) } just runs
        every { imageReader.acquireLatestImage() } answers {
            inFlightStarted.countDown()
            allowFinish.await(2, TimeUnit.SECONDS)
            null
        }
        val source = AndroidHardwareFrameSource(
            mockk(relaxed = true),
            imageReader,
            mockk<RiveSurface>(relaxed = true),
            releaseThread = { releases.incrementAndGet() },
        )
        source.setListener(mockk(relaxed = true))
        val callback = listenerSlot.captured
        val callbackThread = Thread { callback.onImageAvailable(imageReader) }.apply { start() }
        inFlightStarted.await(2, TimeUnit.SECONDS).shouldBeTrue()

        val stopThread = Thread {
            source.stop()
            source.stop()
            stopReturned.countDown()
        }.apply { start() }
        val returnedWhileInFlight = stopReturned.await(50, TimeUnit.MILLISECONDS)
        allowFinish.countDown()
        stopReturned.await(2, TimeUnit.SECONDS).shouldBeTrue()
        callback.onImageAvailable(imageReader)
        callbackThread.join(2_000L)
        stopThread.join(2_000L)

        returnedWhileInFlight.shouldBeFalse()
        verify(exactly = 1) { imageReader.acquireLatestImage() }
        releases.get() shouldBe 1
    }

    test("stop called synchronously from inside a listener callback completes without deadlock") {
        val releases = AtomicInteger(0)
        val imageReader = mockk<ImageReader>(relaxed = true)
        val listenerSlot = slot<ImageReader.OnImageAvailableListener>()
        val failureCount = AtomicInteger(0)
        every { imageReader.setOnImageAvailableListener(capture(listenerSlot), any()) } just runs
        every { imageReader.acquireLatestImage() } throws IllegalStateException("Reader closed")
        val source = AndroidHardwareFrameSource(
            mockk(relaxed = true),
            imageReader,
            mockk<RiveSurface>(relaxed = true),
            releaseThread = { releases.incrementAndGet() },
        )
        source.setListener(
            object : HardwareFrameSource.Listener {
                override fun onFrame(bitmap: Bitmap) {}

                override fun onFailure(failure: Throwable) {
                    failureCount.incrementAndGet()
                    source.stop()
                }
            }
        )

        listenerSlot.captured.onImageAvailable(imageReader)

        failureCount.get() shouldBe 1
        releases.get() shouldBe 1
        verify(exactly = 1) { imageReader.setOnImageAvailableListener(null, null) }
    }
})

private fun createTestThreadPool(
    threads: MutableList<HandlerThread>,
    handlerFactory: (HandlerThread) -> Handler = { mockk(relaxed = true) },
    aliveForIndex: (Int) -> () -> Boolean = { { true } },
): SharedImageReaderThread = SharedImageReaderThread(
    threadFactory = {
        val alive = aliveForIndex(threads.size)
        mockk<HandlerThread>(relaxed = true).apply {
            every { isAlive } answers { alive() }
            every { quitSafely() } returns true
            threads.add(this)
        }
    },
    handlerFactory = handlerFactory,
)
