@file:OptIn(ExperimentalHardwareBitmapRendering::class)

package app.rive

import android.graphics.Bitmap
import android.os.Build
import android.os.Trace
import app.rive.core.ArtboardHandle
import app.rive.core.CommandQueue
import app.rive.core.FileHandle
import app.rive.core.RiveSurface
import app.rive.core.StateMachineHandle
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

private const val HARDWARE_TEST_WIDTH = 64
private const val HARDWARE_TEST_HEIGHT = 32
private const val HARDWARE_TEST_FILE_HANDLE = 10L
private const val HARDWARE_TEST_ARTBOARD_HANDLE = 20L
private const val HARDWARE_TEST_STATE_MACHINE_HANDLE = 30L

class HardwareRenderBufferUnitTest : FunSpec({
    beforeSpec {
        mockkStatic(Trace::class)
        every { Trace.beginSection(any()) } just runs
        every { Trace.endSection() } just runs
    }

    afterSpec {
        unmockkStatic(Trace::class)
    }

    test("Constructor rejects invalid configuration before creating a frame source") {
        val worker = mockk<CommandQueue>(relaxed = true)
        val factory = mockk<HardwareFrameSourceFactory>()

        shouldThrow<IllegalArgumentException> {
            HardwareRenderBuffer.createForTesting(0, HARDWARE_TEST_HEIGHT, worker, factory)
        }
        shouldThrow<IllegalArgumentException> {
            HardwareRenderBuffer.createForTesting(HARDWARE_TEST_WIDTH, 0, worker, factory)
        }
        shouldThrow<IllegalArgumentException> {
            HardwareRenderBuffer.createForTesting(
                HARDWARE_TEST_WIDTH,
                HARDWARE_TEST_HEIGHT,
                worker,
                factory,
                firstFrameTimeoutMillis = -1L,
            )
        }
        shouldThrow<IllegalStateException> {
            HardwareRenderBuffer.createForTesting(
                HARDWARE_TEST_WIDTH,
                HARDWARE_TEST_HEIGHT,
                worker,
                factory,
                sdkInt = Build.VERSION_CODES.P,
            )
        }

        verify(exactly = 0) { factory.create(any(), any(), any()) }
    }

    test("Constructor creates and observes an injected frame source") {
        val worker = mockk<CommandQueue>(relaxed = true)
        val surface = TestRiveSurface(
            worker,
            width = HARDWARE_TEST_WIDTH,
            height = HARDWARE_TEST_HEIGHT,
            resizable = false,
        )
        val source = FakeHardwareFrameSource(surface)
        val factory = mockk<HardwareFrameSourceFactory>()
        every {
            factory.create(HARDWARE_TEST_WIDTH, HARDWARE_TEST_HEIGHT, worker)
        } returns source

        val buffer = HardwareRenderBuffer.createForTesting(
            HARDWARE_TEST_WIDTH,
            HARDWARE_TEST_HEIGHT,
            worker,
            factory,
        )

        buffer.width shouldBe HARDWARE_TEST_WIDTH
        buffer.height shouldBe HARDWARE_TEST_HEIGHT
        buffer.surface shouldBe surface
        source.hasListener.shouldBeTrue()
    }

    test(
        "Constructor completes cleanup when registration and source close throw the same failure"
    ) {
        val worker = mockk<CommandQueue>(relaxed = true)
        val surface = TestRiveSurface(
            worker,
            width = HARDWARE_TEST_WIDTH,
            height = HARDWARE_TEST_HEIGHT,
            resizable = false,
        )
        val failure = IllegalStateException("Listener registration failed")
        val bitmap = testBitmap()
        val source = FakeHardwareFrameSource(
            surface,
            listenerRegistrationFailure = failure,
            closeFailure = failure,
            frameDuringListenerRegistration = bitmap,
        )

        val error = shouldThrow<IllegalStateException> {
            HardwareRenderBuffer.createForTesting(
                HARDWARE_TEST_WIDTH,
                HARDWARE_TEST_HEIGHT,
                worker,
                HardwareFrameSourceFactory { _, _, _ -> source },
            )
        }

        error shouldBe failure
        source.closeCount shouldBe 1
        surface.closed.shouldBeFalse()
        verify(exactly = 1) { bitmap.recycle() }
    }

    test("Close closes the frame source once and leaves surface disposal to it") {
        val subject = HardwareRenderBufferSubject()

        subject.buffer.close()
        subject.buffer.close()

        subject.buffer.closed.shouldBeTrue()
        subject.surface.closed.shouldBeFalse()
        subject.source.closeCount shouldBe 1
    }

    test("A frame already in flight when close begins is recycled") {
        val subject = HardwareRenderBufferSubject()
        val bitmap = testBitmap()
        subject.buffer.close()

        subject.source.emitInFlightFrame(bitmap)

        verify(exactly = 1) { bitmap.recycle() }
    }

    test("Close completes remaining cleanup and preserves failures when source close fails") {
        val closeFailure = IllegalStateException("Frame source close failed")
        val recycleFailure = IllegalStateException("Bitmap recycle failed")
        val subject = HardwareRenderBufferSubject(closeFailure = closeFailure)
        val current = testBitmap()
        val pending = testBitmap(recycleFailure)
        subject.source.emitFrame(current)
        subject.buffer.consumeLatestBitmap()
        subject.source.emitFrame(pending)

        val error = shouldThrow<IllegalStateException> { subject.buffer.close() }

        error shouldBe closeFailure
        error.suppressed.toList() shouldContainExactly listOf(recycleFailure)
        subject.buffer.closed.shouldBeTrue()
        subject.surface.closed.shouldBeFalse()
        verify(exactly = 1) { pending.recycle() }
        verify(exactly = 1) { current.recycle() }
    }

    test("Operations after close throw the resource closed exception") {
        val subject = HardwareRenderBufferSubject()
        subject.buffer.close()

        shouldThrow<RiveResourceClosedException> {
            subject.buffer.render(subject.artboard, subject.stateMachine)
        }
        shouldThrow<RiveResourceClosedException> {
            subject.buffer.consumeLatestBitmap()
        }

        verify(exactly = 0) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("Render rejects a closed artboard before drawing") {
        val subject = HardwareRenderBufferSubject()
        subject.artboard.close()

        shouldThrow<RiveResourceClosedException> {
            subject.buffer.render(subject.artboard, subject.stateMachine)
        }

        verify(exactly = 0) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("Render rejects a closed state machine before drawing") {
        val subject = HardwareRenderBufferSubject()
        subject.stateMachine.close()

        shouldThrow<RiveResourceClosedException> {
            subject.buffer.render(subject.artboard, subject.stateMachine)
        }

        verify(exactly = 0) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("Render rejects incompatible resource arguments before drawing") {
        val subject = HardwareRenderBufferSubject()

        shouldThrow<RiveIncompatibleResourceException> {
            subject.buffer.render(subject.foreignArtboard, subject.stateMachine)
        }
        shouldThrow<RiveIncompatibleResourceException> {
            subject.buffer.render(subject.artboard, subject.foreignStateMachine)
        }
        shouldThrow<RiveIncompatibleResourceException> {
            subject.buffer.render(subject.artboard, subject.siblingStateMachine)
        }

        verify(exactly = 0) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("Render returns before a frame is published") {
        // A zero timeout would make a render that waits for the frame throw.
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 0L)

        subject.buffer.render(subject.artboard, subject.stateMachine)

        subject.buffer.consumeLatestBitmap() shouldBe null
        verify(exactly = 1) {
            subject.worker.draw(
                subject.artboard.artboardHandle,
                subject.stateMachine.stateMachineHandle,
                subject.surface,
                any(),
                any(),
            )
        }
    }

    test("Render reports a first frame still missing after the timeout") {
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 0L)
        subject.buffer.render(subject.artboard, subject.stateMachine)

        shouldThrow<RiveRenderException> {
            subject.buffer.render(subject.artboard, subject.stateMachine)
        }
        verify(exactly = 1) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("Render reports an image acquisition failure without drawing") {
        val subject = HardwareRenderBufferSubject()
        val failure = IllegalStateException("Frame acquisition failed")
        subject.source.emitFailure(failure)

        val error = shouldThrow<RiveRenderException> {
            subject.buffer.render(subject.artboard, subject.stateMachine)
        }

        error.cause shouldBe failure
        verify(exactly = 0) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("Frame production check reports a first frame still missing after the timeout") {
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 0L)
        subject.buffer.render(subject.artboard, subject.stateMachine)

        shouldThrow<RiveRenderException> {
            subject.buffer.checkFrameProduction()
        }
    }

    test("Frame production check does nothing before the first render") {
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 0L)

        subject.buffer.checkFrameProduction()
    }

    test("Frame production check does nothing once a frame is published") {
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 0L)
        subject.buffer.render(subject.artboard, subject.stateMachine)
        subject.source.emitFrame(testBitmap())

        subject.buffer.checkFrameProduction()
    }

    test("Frame production check reports an image acquisition failure") {
        val subject = HardwareRenderBufferSubject()
        val failure = IllegalStateException("Frame acquisition failed")
        subject.source.emitFailure(failure)

        val error = shouldThrow<RiveRenderException> {
            subject.buffer.checkFrameProduction()
        }

        error.cause shouldBe failure
    }

    test("Render and the frame production check don't throw before the timeout") {
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 60_000L)

        subject.buffer.render(subject.artboard, subject.stateMachine)
        subject.buffer.render(subject.artboard, subject.stateMachine)
        subject.buffer.checkFrameProduction()

        verify(exactly = 2) { subject.worker.draw(any(), any(), any(), any(), any()) }
    }

    test("isAwaitingFirstFrame tracks pending first frame until publication") {
        val subject = HardwareRenderBufferSubject(firstFrameTimeoutMillis = 60_000L)

        subject.buffer.isAwaitingFirstFrame shouldBe false

        subject.buffer.render(subject.artboard, subject.stateMachine)
        subject.buffer.isAwaitingFirstFrame shouldBe true

        subject.source.emitFrame(testBitmap())
        subject.buffer.isAwaitingFirstFrame shouldBe false
    }

    test("Consume returns null before a frame is published") {
        val subject = HardwareRenderBufferSubject()

        subject.buffer.consumeLatestBitmap() shouldBe null
    }

    test("Consume reports frame-source failures") {
        val subject = HardwareRenderBufferSubject()
        val failure = IllegalStateException("Frame acquisition failed")
        subject.source.emitFailure(failure)

        val error = shouldThrow<RiveRenderException> {
            subject.buffer.consumeLatestBitmap()
        }

        error.cause shouldBe failure
    }

    test("Publishing swaps frames and recycles superseded bitmaps") {
        val subject = HardwareRenderBufferSubject()
        val first = testBitmap()
        val second = testBitmap()
        val third = testBitmap()

        subject.source.emitFrame(first)
        subject.source.emitFrame(second)
        subject.buffer.consumeLatestBitmap() shouldBe second
        subject.source.emitFrame(third)
        subject.buffer.consumeLatestBitmap() shouldBe third
        subject.buffer.close()

        verify(exactly = 1) { first.recycle() }
        verify(exactly = 1) { second.recycle() }
        verify(exactly = 1) { third.recycle() }
    }

    test("Publishing emits frame availability") {
        val subject = HardwareRenderBufferSubject()

        coroutineScope {
            val frameAvailable = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(1_000L) { subject.buffer.frameAvailable.first() }
            }
            subject.source.emitFrame(testBitmap())
            frameAvailable.await()
        }
    }

    test("Image acquisition failures emit frame availability") {
        val subject = HardwareRenderBufferSubject()
        val failure = IllegalStateException("Frame acquisition failed")

        coroutineScope {
            val frameAvailable = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(1_000L) { subject.buffer.frameAvailable.first() }
            }
            subject.source.emitFailure(failure)
            frameAvailable.await()
        }

        val error = shouldThrow<RiveRenderException> {
            subject.buffer.consumeLatestBitmap()
        }
        error.cause shouldBe failure
    }
})

private class HardwareRenderBufferSubject(
    firstFrameTimeoutMillis: Long = 0L,
    closeFailure: Throwable? = null,
) {
    val worker = mockk<CommandQueue>(relaxed = true)
    val foreignWorker = mockk<CommandQueue>(relaxed = true)
    val surface = TestRiveSurface(
        worker,
        width = HARDWARE_TEST_WIDTH,
        height = HARDWARE_TEST_HEIGHT,
        resizable = false,
    )
    val source = FakeHardwareFrameSource(surface, closeFailure = closeFailure)
    val artboard = Artboard(
        ArtboardHandle(HARDWARE_TEST_ARTBOARD_HANDLE),
        worker,
        FileHandle(HARDWARE_TEST_FILE_HANDLE),
        "Artboard",
    )
    val foreignArtboard = Artboard(
        ArtboardHandle(HARDWARE_TEST_ARTBOARD_HANDLE + 1L),
        foreignWorker,
        FileHandle(HARDWARE_TEST_FILE_HANDLE),
        "Foreign Artboard",
    )
    val stateMachine = StateMachine(
        StateMachineHandle(HARDWARE_TEST_STATE_MACHINE_HANDLE),
        worker,
        artboard.artboardHandle,
        "State Machine",
    )
    val foreignStateMachine = StateMachine(
        StateMachineHandle(HARDWARE_TEST_STATE_MACHINE_HANDLE + 1L),
        foreignWorker,
        foreignArtboard.artboardHandle,
        "Foreign State Machine",
    )
    val siblingStateMachine = StateMachine(
        StateMachineHandle(HARDWARE_TEST_STATE_MACHINE_HANDLE + 2L),
        worker,
        ArtboardHandle(HARDWARE_TEST_ARTBOARD_HANDLE + 2L),
        "Sibling State Machine",
    )
    val buffer = HardwareRenderBuffer.createForTesting(
        HARDWARE_TEST_WIDTH,
        HARDWARE_TEST_HEIGHT,
        worker,
        HardwareFrameSourceFactory { _, _, _ -> source },
        firstFrameTimeoutMillis = firstFrameTimeoutMillis,
    )
}

private class FakeHardwareFrameSource(
    override val surface: RiveSurface,
    private val listenerRegistrationFailure: Throwable? = null,
    private val closeFailure: Throwable? = null,
    private val frameDuringListenerRegistration: Bitmap? = null,
) : HardwareFrameSource {
    private var listener: HardwareFrameSource.Listener? = null
    private var lastListener: HardwareFrameSource.Listener? = null

    var closeCount = 0
        private set

    val hasListener: Boolean
        get() = listener != null

    override fun setListener(listener: HardwareFrameSource.Listener?) {
        this.listener = listener
        if (listener != null) {
            lastListener = listener
            frameDuringListenerRegistration?.let { listener.onFrame(it) }
            listenerRegistrationFailure?.let { throw it }
        }
    }

    override fun close() {
        closeCount += 1
        listener = null
        // Model the interval before the queued ImageReader cleanup closes the surface.
        closeFailure?.let { throw it }
    }

    /** Publishes [bitmap] to the current listener. */
    fun emitFrame(bitmap: Bitmap) {
        listener?.onFrame(bitmap)
    }

    /** Simulates a frame callback admitted before [close] removed the listener. */
    fun emitInFlightFrame(bitmap: Bitmap) {
        lastListener?.onFrame(bitmap)
    }

    /** Publishes [failure] to the current listener. */
    fun emitFailure(failure: Throwable) {
        listener?.onFailure(failure)
    }
}

/** @return A mock bitmap that tracks recycled state. */
private fun testBitmap(recycleFailure: Throwable? = null): Bitmap {
    val bitmap = mockk<Bitmap>()
    var recycled = false
    every { bitmap.isRecycled } answers { recycled }
    every { bitmap.recycle() } answers {
        recycleFailure?.let { throw it }
        recycled = true
    }
    return bitmap
}
