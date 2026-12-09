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
        val quitCounts = mutableListOf<AtomicInteger>()
        val pool = createTestThreadPool(threads, quitCounts)
        val first = pool.acquire()
        val second = pool.acquire()

        pool.release()
        val quitsAfterFirstRelease = quitCounts.single().get()
        pool.release()

        threads.shouldHaveSize(1)
        first shouldBeSameInstanceAs second
        quitsAfterFirstRelease shouldBe 0
        verify(exactly = 1) { threads.single().quitSafely() }
    }

    test("SharedImageReaderThread starts a fresh thread after full release") {
        val threads = mutableListOf<HandlerThread>()
        val pool = createTestThreadPool(threads)
        val firstHandler = pool.acquire()
        pool.release()

        val secondHandler = pool.acquire()
        pool.release()

        threads.shouldHaveSize(2)
        threads[0] shouldNotBeSameInstanceAs threads[1]
        secondHandler shouldNotBeSameInstanceAs firstHandler
        verify(exactly = 1) { threads[0].quitSafely() }
        verify(exactly = 1) { threads[1].quitSafely() }
    }

    test("SharedImageReaderThread starts a fresh thread when the existing thread is no longer alive") {
        val threads = mutableListOf<HandlerThread>()
        val quitCounts = mutableListOf<AtomicInteger>()
        val pool = createTestThreadPool(threads, quitCounts)
        val firstHandler = pool.acquire()
        every { threads[0].isAlive } returns false

        val secondHandler = pool.acquire()
        pool.release()
        val quitsAfterFirstRelease = quitCounts[1].get()
        pool.release()

        threads.shouldHaveSize(2)
        threads[0] shouldNotBeSameInstanceAs threads[1]
        secondHandler shouldNotBeSameInstanceAs firstHandler
        quitsAfterFirstRelease shouldBe 0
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

    test("SharedImageReaderThread release without matching acquire throws") {
        val pool = SharedImageReaderThread()

        shouldThrow<IllegalStateException> { pool.release() }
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
        check(inFlightStarted.await(2, TimeUnit.SECONDS))

        val stopThread = Thread {
            source.stop()
            source.stop()
            stopReturned.countDown()
        }.apply { start() }
        val returnedWhileInFlight = stopReturned.await(50, TimeUnit.MILLISECONDS)
        allowFinish.countDown()
        val returnedAfterFinish = stopReturned.await(2, TimeUnit.SECONDS)
        callback.onImageAvailable(imageReader)
        callbackThread.join(2_000L)
        stopThread.join(2_000L)

        returnedWhileInFlight.shouldBeFalse()
        returnedAfterFinish.shouldBeTrue()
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
    quitCounts: MutableList<AtomicInteger>? = null,
    handlerFactory: (HandlerThread) -> Handler = { mockk(relaxed = true) },
): SharedImageReaderThread = SharedImageReaderThread(
    threadFactory = {
        val thread = mockk<HandlerThread>(relaxed = true)
        val quits = AtomicInteger(0)
        every { thread.isAlive } returns true
        every { thread.quitSafely() } answers {
            quits.incrementAndGet()
            true
        }
        threads.add(thread)
        quitCounts?.add(quits)
        thread
    },
    handlerFactory = handlerFactory,
)
