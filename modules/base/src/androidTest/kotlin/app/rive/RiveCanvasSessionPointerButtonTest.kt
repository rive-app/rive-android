package app.rive

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.rive.runtime.kotlin.test.R
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.runner.RunWith

/**
 * Sends mouse and stylus events to a [RiveCanvasSession] and checks which listeners of the
 * `mouse_buttons` fixture set their view model properties.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
@OptIn(ExperimentalHardwareBitmapRendering::class)
class RiveCanvasSessionPointerButtonTest : RiveAndroidTest() {
    /** A right click on Plain doesn't fire its primary-only click listener. */
    @Test
    fun rightClickSkipsPrimaryOnlyTarget() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, PLAIN_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_UP, PLAIN_X, NO_BUTTONS)

            assertStillFalse("plainClick")
        }
    }

    /** A stylus tap on Plain with the barrel button held fires its primary click listener. */
    @Test
    fun stylusBarrelPressIsPrimary() {
        withPlayingSession {
            // For apps targeting below API 23, Android also sets BUTTON_SECONDARY on a barrel
            // press. With that bit present, only the rule that every stylus press is primary
            // keeps this press from mapping to Secondary.
            stylus(
                MotionEvent.ACTION_DOWN,
                PLAIN_X,
                MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY,
            )
            stylus(MotionEvent.ACTION_UP, PLAIN_X, NO_BUTTONS)

            awaitTrue("plainClick")
        }
    }

    /**
     * A right release on Pad doesn't fire its secondary up listener when the press was on Plain,
     * which has no secondary listener.
     */
    @Test
    fun rightPressWithoutListenerDropsItsRelease() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, PLAIN_X, MotionEvent.BUTTON_SECONDARY)
            // An up listener fires for any release over its target, wherever the press was, so
            // only dropping this release keeps it from Pad's secondary up listener.
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)

            assertStillFalse("secondaryUp")
        }
    }

    /**
     * A right release on Pad fires no up listener when the press was outside the region, even after
     * a cancel ended an earlier right press on Pad without its release.
     */
    @Test
    fun rightPressOutsideRegionAfterCancelDropsItsRelease() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, PAD_X, MotionEvent.BUTTON_SECONDARY)
            awaitTrue("secondaryDown")
            // The cancel sends Rive an exit, and Rive keeps this press for a release that never
            // comes.
            mouse(MotionEvent.ACTION_CANCEL, PAD_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_DOWN, OUTSIDE_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)

            assertStillFalse("secondaryUp", "primaryUp")
        }
    }

    /**
     * A right release on Pad fires no up listener when the press came while the region was empty,
     * even after an earlier right press on Pad was released while the region was empty.
     */
    @Test
    fun rightPressWhileRegionIsEmptyDropsItsRelease() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, PAD_X, MotionEvent.BUTTON_SECONDARY)
            awaitTrue("secondaryDown")
            // Nothing reaches Rive while the region is empty, so Rive keeps the first press, and a
            // right up from the last release would pair with it.
            setRegion(Rect())
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)
            mouse(MotionEvent.ACTION_DOWN, PAD_X, MotionEvent.BUTTON_SECONDARY)
            setRegion(Rect(0, 0, REGION_WIDTH, REGION_HEIGHT))
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)

            assertStillFalse("secondaryUp", "primaryUp")
        }
    }

    /**
     * A primary release on Pad fires its primary up listener even when the press was outside the
     * region.
     */
    @Test
    fun primaryPressOutsideRegionKeepsItsRelease() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, OUTSIDE_X, MotionEvent.BUTTON_PRIMARY)
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)

            awaitTrue("primaryUp")
        }
    }

    /**
     * A right press on Pad that leaves the region and comes back fires Pad's secondary up listener
     * when it's released there.
     */
    @Test
    fun rightDragOutOfRegionAndBackKeepsItsRelease() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, PAD_X, MotionEvent.BUTTON_SECONDARY)
            // Leaving the region sends Rive an exit.
            mouse(MotionEvent.ACTION_MOVE, OUTSIDE_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_MOVE, PAD_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)

            awaitTrue("secondaryUp")
        }
    }

    /**
     * A right release on Pad fires Pad's secondary up listener after an
     * [MotionEvent.ACTION_OUTSIDE], which doesn't end the gesture.
     */
    @Test
    fun rightPressKeepsItsReleaseThroughActionOutside() {
        withPlayingSession {
            mouse(MotionEvent.ACTION_DOWN, PAD_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_OUTSIDE, OUTSIDE_X, MotionEvent.BUTTON_SECONDARY)
            mouse(MotionEvent.ACTION_UP, PAD_X, NO_BUTTONS)

            awaitTrue("secondaryUp")
        }
    }

    /**
     * Plays a session over the `mouse_buttons` fixture with its default view model instance bound,
     * and runs [block] once its first frame is available.
     *
     * @param block The test steps.
     */
    private fun withPlayingSession(block: suspend PlayingSession.() -> Unit) {
        runBlocking {
            val resources = loadDefaultRiveResources(R.raw.mouse_buttons)
            ViewModelInstance.create(
                resources.file,
                ViewModelSource.DefaultForArtboard(resources.artboard).defaultInstance(),
            ).use { instance ->
                coroutineScope {
                    val lifecycleOwner = withContext(Dispatchers.Main.immediate) {
                        TestLifecycleOwner()
                    }
                    val session = withContext(Dispatchers.Main.immediate) {
                        RiveCanvasSession(
                            context = context,
                            riveWorker = riveWorker,
                            artboard = resources.artboard,
                            stateMachine = resources.stateMachine,
                            viewModelInstance = instance,
                            fit = Fit.Fill,
                        ).also { it.setRegion(Rect(0, 0, REGION_WIDTH, REGION_HEIGHT)) }
                    }
                    val firstFrame = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(RESPONSE_TIMEOUT) { session.frameAvailable.first() }
                    }
                    val playback = launch(Dispatchers.Main.immediate) {
                        session.beginPlaying(lifecycleOwner.lifecycle)
                    }
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            lifecycleOwner.moveToState(Lifecycle.State.RESUMED)
                        }
                        firstFrame.await()
                        PlayingSession(session, instance).block()
                    } finally {
                        // A playback failure cancels this scope, but the session must still be
                        // closed before RiveAndroidTest releases the worker.
                        withContext(NonCancellable) {
                            withContext(Dispatchers.Main.immediate) { session.close() }
                            playback.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }

    /** Lifecycle owner used to drive the session's playback. */
    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.CREATED
        }

        override val lifecycle: Lifecycle
            get() = registry

        /** Moves the lifecycle to [state]. */
        fun moveToState(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    /**
     * A playing session over the `mouse_buttons` fixture and the view model instance it binds.
     *
     * Events use pointer ID 0 at [POINTER_Y]. The region starts at the artboard's size and the fit
     * is [Fit.Fill], so a point in that region is the same artboard point.
     */
    private class PlayingSession(
        private val session: RiveCanvasSession,
        private val instance: ViewModelInstance,
    ) {
        /**
         * Sends a mouse event to the session.
         *
         * @param action The [MotionEvent] action.
         * @param x The horizontal position.
         * @param buttonState The buttons held during the event.
         */
        suspend fun mouse(action: Int, x: Float, buttonState: Int) {
            send(action, x, buttonState, MotionEvent.TOOL_TYPE_MOUSE, InputDevice.SOURCE_MOUSE)
        }

        /**
         * Sends a stylus event to the session.
         *
         * @param action The [MotionEvent] action.
         * @param x The horizontal position.
         * @param buttonState The buttons held during the event.
         */
        suspend fun stylus(action: Int, x: Float, buttonState: Int) {
            send(action, x, buttonState, MotionEvent.TOOL_TYPE_STYLUS, InputDevice.SOURCE_STYLUS)
        }

        /**
         * Sets the session's region on the main thread.
         *
         * @param region The new region.
         */
        suspend fun setRegion(region: Rect) {
            withContext(Dispatchers.Main.immediate) { session.setRegion(region) }
        }

        /** Waits until the boolean view model property [name] is true. */
        suspend fun awaitTrue(name: String) {
            val value = withTimeoutOrNull(RESPONSE_TIMEOUT) {
                instance.getBooleanFlow(name).first { it }
            }
            assertNotNull(value, "$name didn't become true within $RESPONSE_TIMEOUT")
        }

        /**
         * Checks that each boolean view model property in [names] is false once earlier events are
         * handled.
         */
        suspend fun assertStillFalse(vararg names: String) {
            // Rive handles pointer events in order, so once a primary press on Pad has set
            // primaryDown, every earlier event has been handled.
            mouse(MotionEvent.ACTION_DOWN, PAD_X, MotionEvent.BUTTON_PRIMARY)
            awaitTrue("primaryDown")

            names.forEach { name ->
                val value = withTimeoutOrNull(RESPONSE_TIMEOUT) {
                    instance.getBooleanFlow(name).first()
                }
                assertNotNull(value, "$name wasn't read within $RESPONSE_TIMEOUT")
                assertFalse(value, "$name became true")
            }
        }

        private suspend fun send(
            action: Int,
            x: Float,
            buttonState: Int,
            toolType: Int,
            source: Int,
        ) {
            val properties = MotionEvent.PointerProperties().apply {
                id = POINTER_ID
                this.toolType = toolType
            }
            val coords = MotionEvent.PointerCoords().apply {
                this.x = x
                y = POINTER_Y
            }
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(
                now,
                now,
                action,
                1,
                arrayOf(properties),
                arrayOf(coords),
                0,
                buttonState,
                1f,
                1f,
                0,
                0,
                source,
                0,
            )
            try {
                withContext(Dispatchers.Main.immediate) { session.onTouchEvent(event) }
            } finally {
                event.recycle()
            }
        }
    }

    private companion object {
        val RESPONSE_TIMEOUT = 5.seconds

        // The artboard's size.
        const val REGION_WIDTH = 300
        const val REGION_HEIGHT = 200
        const val POINTER_ID = 0
        const val NO_BUTTONS = 0

        // Points on Pad (x 0 to 200), on Plain (x 200 to 300), and right of the region.
        const val PAD_X = 100f
        const val PLAIN_X = 250f
        const val OUTSIDE_X = 350f
        const val POINTER_Y = 100f
    }
}
