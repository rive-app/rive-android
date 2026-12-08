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

    test(
        "SharedImageReaderThread reuses one thread across concurrent callers until final release"
    ) {
        val createdThreads = mutableListOf<HandlerThread>()
        val pool = SharedImageReaderThread(
            threadFactory = {
                mockHandlerThread().also(createdThreads::add)
            },
            handlerFactory = { thread ->
                mockk<Handler>(relaxed = true).also { handler ->
                    every { handler.looper } returns thread.looper
                }
            },
        )
        val ready = CountDownLatch(2)
        val startAcquire = CountDownLatch(1)
        val leases = arrayOfNulls<SharedImageReaderThread.Lease>(2)

        val worker0 = Thread {
            ready.countDown()
            startAcquire.await(2, TimeUnit.SECONDS)
            leases[0] = pool.acquire()
        }.apply { start() }
        val worker1 = Thread {
            ready.countDown()
            startAcquire.await(2, TimeUnit.SECONDS)
            leases[1] = pool.acquire()
        }.apply { start() }
        ready.await(2, TimeUnit.SECONDS).shouldBeTrue()
        startAcquire.countDown()
        worker0.join(2_000L)
        worker1.join(2_000L)
        val firstLease = checkNotNull(leases[0])
        val secondLease = checkNotNull(leases[1])
        firstLease.release()
        verify(exactly = 0) { createdThreads.single().quitSafely() }
        secondLease.release()

        createdThreads.shouldHaveSize(1)
        firstLease.handler shouldBeSameInstanceAs secondLease.handler
        verify(exactly = 1) { createdThreads.single().quitSafely() }
    }

    test("Releasing a lease twice is idempotent and preserves an active sibling lease") {
        val createdThreads = mutableListOf<HandlerThread>()
        val pool = SharedImageReaderThread(
            threadFactory = {
                mockHandlerThread().also(createdThreads::add)
            },
            handlerFactory = { mockk(relaxed = true) },
        )
        val lease1 = pool.acquire()
        val lease2 = pool.acquire()

        lease1.release()
        lease1.release()
        verify(exactly = 0) { createdThreads.single().quitSafely() }
        lease2.release()

        verify(exactly = 1) { createdThreads.single().quitSafely() }
    }

    test("Re-acquiring after all leases are released starts a fresh thread") {
        val createdThreads = mutableListOf<HandlerThread>()
        val pool = SharedImageReaderThread(
            threadFactory = {
                mockHandlerThread().also(createdThreads::add)
            },
            handlerFactory = { mockk(relaxed = true) },
        )
        pool.acquire().release()

        pool.acquire().release()

        createdThreads.shouldHaveSize(2)
        createdThreads[0] shouldNotBeSameInstanceAs createdThreads[1]
        verify(exactly = 1) { createdThreads[0].quitSafely() }
        verify(exactly = 1) { createdThreads[1].quitSafely() }
    }

    test("Re-acquiring when the existing thread is no longer alive starts a fresh thread") {
        var firstAlive = true
        val createdThreads = mutableListOf<HandlerThread>()
        val pool = SharedImageReaderThread(
            threadFactory = {
                val aliveCheck = if (createdThreads.isEmpty()) ({ firstAlive }) else ({ true })
                mockHandlerThread(alive = aliveCheck).also(createdThreads::add)
            },
            handlerFactory = { mockk(relaxed = true) },
        )
        val lease1 = pool.acquire()
        firstAlive = false

        val lease2 = pool.acquire()
        lease1.release()
        verify(exactly = 0) { createdThreads[1].quitSafely() }
        lease2.release()

        createdThreads.shouldHaveSize(2)
        createdThreads[0] shouldNotBeSameInstanceAs createdThreads[1]
        lease2.handler shouldNotBeSameInstanceAs lease1.handler
        verify(exactly = 1) { createdThreads[1].quitSafely() }
    }

    test("Handler creation failure quits the created thread without incrementing activeCount") {
        var failHandler = true
        val createdThreads = mutableListOf<HandlerThread>()
        val pool = SharedImageReaderThread(
            threadFactory = {
                mockHandlerThread().also(createdThreads::add)
            },
            handlerFactory = {
                if (failHandler) {
                    throw IllegalStateException("Handler creation failed")
                }
                mockk(relaxed = true)
            },
        )

        shouldThrow<IllegalStateException> { pool.acquire() }
        failHandler = false
        pool.acquire().release()

        createdThreads.shouldHaveSize(2)
        verify(exactly = 1) { createdThreads[0].quitSafely() }
        verify(exactly = 1) { createdThreads[1].quitSafely() }
    }

    test("stop suppresses late callbacks and waits for an in-flight callback") {
        val lease = TrackingLease(mockk(relaxed = true))
        val imageReader = mockk<ImageReader>(relaxed = true)
        val listenerSlot = slot<ImageReader.OnImageAvailableListener>()
        val inFlightStarted = CountDownLatch(1)
        val allowInFlightFinish = CountDownLatch(1)
        val stopReturned = CountDownLatch(1)
        val failureCount = AtomicInteger(0)
        every {
            imageReader.setOnImageAvailableListener(capture(listenerSlot), any())
        } just runs
        every { imageReader.acquireLatestImage() } answers {
            inFlightStarted.countDown()
            allowInFlightFinish.await(2, TimeUnit.SECONDS)
            null
        }
        val source =
            AndroidHardwareFrameSource(lease, imageReader, mockk<RiveSurface>(relaxed = true))
        source.setListener(
            object : HardwareFrameSource.Listener {
                override fun onFrame(bitmap: Bitmap) {}

                override fun onFailure(failure: Throwable) {
                    failureCount.incrementAndGet()
                }
            }
        )
        val callback = listenerSlot.captured
        val callbackThread = Thread { callback.onImageAvailable(imageReader) }.apply { start() }
        inFlightStarted.await(2, TimeUnit.SECONDS).shouldBeTrue()

        val stopThread = Thread {
            source.stop()
            stopReturned.countDown()
        }.apply { start() }
        val returnedWhileInFlight = stopReturned.await(50, TimeUnit.MILLISECONDS)
        allowInFlightFinish.countDown()
        stopReturned.await(2, TimeUnit.SECONDS).shouldBeTrue()
        callback.onImageAvailable(imageReader)
        callbackThread.join(2_000L)
        stopThread.join(2_000L)

        returnedWhileInFlight.shouldBeFalse()
        verify(exactly = 1) { imageReader.acquireLatestImage() }
        failureCount.get() shouldBe 0
        lease.releaseCount shouldBe 1
    }

    test("stop called synchronously from inside a listener callback completes without deadlock") {
        val lease = TrackingLease(mockk(relaxed = true))
        val imageReader = mockk<ImageReader>(relaxed = true)
        val listenerSlot = slot<ImageReader.OnImageAvailableListener>()
        val failureCount = AtomicInteger(0)
        every {
            imageReader.setOnImageAvailableListener(capture(listenerSlot), any())
        } just runs
        every { imageReader.acquireLatestImage() } throws IllegalStateException("Reader closed")
        val source =
            AndroidHardwareFrameSource(lease, imageReader, mockk<RiveSurface>(relaxed = true))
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
        lease.releaseCount shouldBe 1
        verify(exactly = 1) { imageReader.setOnImageAvailableListener(null, null) }
    }
})

private fun mockHandlerThread(alive: () -> Boolean = { true }): HandlerThread {
    val thread = mockk<HandlerThread>(relaxed = true)
    every { thread.isAlive } answers { alive() }
    every { thread.quitSafely() } returns true
    return thread
}

private class TrackingLease(override val handler: Handler) : SharedImageReaderThread.Lease {
    var releaseCount = 0
        private set

    override fun release() {
        releaseCount += 1
    }
}
