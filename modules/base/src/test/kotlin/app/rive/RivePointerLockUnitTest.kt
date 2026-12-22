package app.rive

import android.view.MotionEvent
import app.rive.core.ArtboardHandle
import app.rive.core.CommandQueue
import app.rive.core.StateMachineHandle
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.just
import io.mockk.runs
import io.mockk.verify

private const val MOUSE = 7
private const val PRIMARY = MotionEvent.BUTTON_PRIMARY
private const val SECONDARY = MotionEvent.BUTTON_SECONDARY

/** Records what a [RivePointerLock] asks of its host, in order. */
private class LockHost {
    val calls = mutableListOf<String>()
    var canAsk = true
    val lock = RivePointerLock(
        capture = { on ->
            calls += "capture $on"
            canAsk
        },
        answer = { locked -> calls += "answer $locked" },
        move = { id, x, y -> calls += "move $id $x $y" },
        press = { id, down, buttons -> calls += "press $id $down $buttons" },
    )

    /** Presses the mouse and has Android grant the capture its drag asks for. */
    fun lockMouse() {
        lock.mousePointer = MOUSE
        lock.mouseDown = true
        lock.wanted(MOUSE)
        lock.captureChanged(true)
        calls.clear()
    }
}

class RivePointerLockUnitTest : FunSpec({
    test("a mouse's ask captures the pointer and the grant answers it") {
        val host = LockHost()
        host.lock.mousePointer = MOUSE
        host.lock.wanted(MOUSE)
        host.lock.pointer shouldBe MOUSE
        host.calls shouldBe listOf("capture true")
        host.lock.captureChanged(true)
        host.calls shouldBe listOf("capture true", "answer true")
    }

    test("a finger's ask is refused") {
        val host = LockHost()
        host.lock.mousePointer = MOUSE
        host.lock.wanted(3)
        host.lock.pointer shouldBe null
        host.calls shouldBe listOf("answer false")
    }

    test("captured motion moves the pointer and a lifted button lifts it") {
        val host = LockHost()
        host.lockMouse()
        host.lock.captured(relative = true, x = 4f, y = -2f, buttonState = PRIMARY)
        host.lock.captured(relative = true, x = 0f, y = 0f, buttonState = 0)
        host.calls shouldBe listOf("move $MOUSE 4.0 -2.0", "press $MOUSE false [Primary]")
    }

    test("a release lifts the buttons the mouse pressed before the lock") {
        val host = LockHost()
        host.lock.mouseButtons = listOf(RivePointerButton.Secondary)
        host.lockMouse()
        host.lock.captured(relative = true, x = 0f, y = 0f, buttonState = 0)
        host.calls shouldBe listOf("press $MOUSE false [Secondary]")
    }

    test("a press while locked sends the buttons it holds, and its release lifts them") {
        val host = LockHost()
        host.lock.mousePointer = MOUSE
        host.lock.wanted(MOUSE)
        host.lock.captureChanged(true)
        host.calls.clear()
        host.lock.captured(relative = true, x = 0f, y = 0f, buttonState = SECONDARY)
        host.lock.captured(relative = true, x = 0f, y = 0f, buttonState = 0)
        host.calls shouldBe listOf(
            "press $MOUSE true [Secondary]",
            "press $MOUSE false [Secondary]",
        )
    }

    test("nothing moves before Android grants the capture") {
        val host = LockHost()
        host.lock.mousePointer = MOUSE
        host.lock.wanted(MOUSE)
        host.lock.captured(relative = true, x = 4f, y = 0f, buttonState = PRIMARY)
        host.calls shouldBe listOf("capture true")
    }

    test("an ask that ends gives the capture back without an answer") {
        val host = LockHost()
        host.lockMouse()
        host.lock.wanted(null)
        host.lock.pointer shouldBe null
        host.calls shouldBe listOf("capture false")
    }

    test("a capture Android takes away is answered") {
        val host = LockHost()
        host.lockMouse()
        host.lock.captureChanged(false)
        host.lock.pointer shouldBe null
        host.calls shouldBe listOf("capture false", "answer false")
    }

    test("a release answers once and another view's capture is left alone") {
        val host = LockHost()
        host.lockMouse()
        host.lock.release()
        host.lock.release()
        host.lock.captureChanged(true)
        host.lock.captureChanged(false)
        host.calls shouldBe listOf("capture false", "answer false")
    }

    test("an ask Android would never answer is refused") {
        val host = LockHost()
        host.canAsk = false
        host.lock.mousePointer = MOUSE
        host.lock.wanted(MOUSE)
        host.lock.pointer shouldBe null
        host.calls shouldBe listOf("capture true", "capture false", "answer false")
    }

    test("an ask dropped as an earlier capture ended is made again") {
        val host = LockHost()
        host.lock.mousePointer = MOUSE
        host.lock.wanted(MOUSE)
        host.lock.captureChanged(false)
        host.lock.pointer shouldBe MOUSE
        host.lock.captureChanged(true)
        host.calls shouldBe listOf("capture true", "capture true", "answer true")
    }

    test("a host that can't lock refuses an ask it never took up") {
        val host = LockHost()
        host.lock.refuse()
        host.calls shouldBe listOf("answer false")
    }

    test("a captured device that reports no distance ends the lock") {
        val host = LockHost()
        host.lockMouse()
        host.lock.captured(relative = false, x = 300f, y = 200f, buttonState = PRIMARY)
        host.calls shouldBe listOf("capture false", "answer false")
    }
})

class CommandQueuePointerLockUnitTest : FunSpec({
    val fixture = installCommandQueueTestFixture()
    val bridge = fixture.commandQueueBridgeMock

    test("the wanted pointer follows the messages until the state machine is deleted") {
        val commandQueue = CommandQueue(fixture.renderContextMock, bridge)
        every {
            bridge.cppCreateDefaultStateMachine(COMMAND_QUEUE_ADDR, any(), ARTBOARD_HANDLE_NUM)
        } returns HANDLE_NUM
        every { bridge.cppDeleteStateMachine(COMMAND_QUEUE_ADDR, any(), HANDLE_NUM) } just runs
        @Suppress("DEPRECATION")
        val handle = commandQueue.createDefaultStateMachine(ArtboardHandle(ARTBOARD_HANDLE_NUM))
        val wanted = commandQueue.pointerLockWanted(handle)
        wanted.value shouldBe null

        commandQueue.onPointerLockWanted(handle, wanted = true, pointerID = MOUSE)
        wanted.value shouldBe MOUSE
        commandQueue.onPointerLockWanted(handle, wanted = false, pointerID = MOUSE)
        wanted.value shouldBe null

        commandQueue.onPointerLockWanted(handle, wanted = true, pointerID = MOUSE)
        commandQueue.deleteStateMachine(handle)
        wanted.value shouldBe null
        commandQueue.onPointerLockWanted(handle, wanted = true, pointerID = MOUSE)
        wanted.value shouldBe null
    }

    test("the lock commands reach the command server") {
        val commandQueue = CommandQueue(fixture.renderContextMock, bridge)
        val handle = StateMachineHandle(HANDLE_NUM)
        every { bridge.cppCanLockPointer(any(), any(), any()) } just runs
        every { bridge.cppPointerLockChanged(any(), any(), any()) } just runs
        every {
            bridge.cppPointerMoveRelative(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
            )
        } just runs

        commandQueue.canLockPointer(handle, true)
        commandQueue.pointerLockChanged(handle, false)
        commandQueue.pointerMoveRelative(handle, Fit.Contain(), 100f, 50f, MOUSE, 4f, -2f)

        val fit = Fit.Contain()
        verify { bridge.cppCanLockPointer(COMMAND_QUEUE_ADDR, HANDLE_NUM, true) }
        verify { bridge.cppPointerLockChanged(COMMAND_QUEUE_ADDR, HANDLE_NUM, false) }
        verify {
            bridge.cppPointerMoveRelative(
                COMMAND_QUEUE_ADDR,
                HANDLE_NUM,
                fit.nativeMapping,
                fit.alignment.nativeMapping,
                fit.scaleFactor,
                100f,
                50f,
                MOUSE,
                4f,
                -2f,
            )
        }
    }
})
