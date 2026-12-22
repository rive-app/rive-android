package app.rive.compose

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.InjectionScope
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.rive.Fit
import app.rive.Result
import app.rive.Rive
import app.rive.RiveAndroidTest
import app.rive.RiveFileSource
import app.rive.ViewModelInstance
import app.rive.ViewModelSource
import app.rive.rememberStateMachineResult
import app.rive.rememberViewModelInstanceResult
import app.rive.runtime.kotlin.test.R
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Sends pointer input to the Compose [Rive] surface and checks which listeners of the
 * `mouse_buttons` fixture set their view model properties.
 */
@RunWith(AndroidJUnit4::class)
class PointerButtonComposeTest : RiveAndroidTest() {
    @get:Rule
    val composeRule = createComposeRule()

    // Fit.Fill stretches the 300x200 artboard over the node, so the centers of Pad (artboard
    // point 100, 100) and Plain (250, 100) are fractions of the node's size.
    private val InjectionScope.pad: Offset
        get() = percentOffset(1f / 3f, 0.5f)
    private val InjectionScope.plain: Offset
        get() = percentOffset(5f / 6f, 0.5f)

    /** The view that hosts [Rive], published by [showSurface]. */
    private val shownView = AtomicReference<View?>()

    /** A right click on Plain doesn't fire its primary-only click listener. */
    @Test
    fun rightClickSkipsPrimaryOnlyTarget() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)

        node.performMouseInput { rightClick(plain) }
        // Rive handles pointer events in order, so once a primary click on Pad has set
        // primaryDown, the right click has been handled.
        node.performMouseInput { click(pad) }
        composeRule.awaitProperty("primaryDown", instance::getBooleanFlow, true)

        val plainClick = runBlocking {
            withTimeout(TIMEOUT) { instance.getBooleanFlow("plainClick").first() }
        }
        assertFalse(plainClick, "Plain's click listener fired")
    }

    /** A right release on Pad fires its secondary up listener. */
    @Test
    fun rightReleaseReachesSecondaryUpListener() {
        val instance = showSurface()

        composeRule.onNodeWithTag(RIVE_TAG).performMouseInput { rightClick(pad) }

        composeRule.awaitProperty("secondaryUp", instance::getBooleanFlow, true)
    }

    /**
     * A left press made for one state machine sends no up to the state machine that replaces it,
     * so its primary up listener doesn't fire, and that state machine still handles a left click.
     */
    @Test
    fun releaseAfterStateMachineSwapSkipsUpListener() {
        val useSecondStateMachine = mutableStateOf(false)
        val instance = showSurface(useSecondStateMachine)
        val node = composeRule.onNodeWithTag(RIVE_TAG)

        node.performMouseInput {
            moveTo(pad)
            press(MouseButton.Primary)
        }
        composeRule.awaitProperty("primaryDown", instance::getBooleanFlow, true)
        composeRule.runOnIdle { useSecondStateMachine.value = true }
        composeRule.waitForIdle()
        node.performMouseInput { release(MouseButton.Primary) }
        // Rive handles pointer events in order, so once a right press has set secondaryDown, the
        // left release has been handled.
        node.performMouseInput { press(MouseButton.Secondary) }
        composeRule.awaitProperty("secondaryDown", instance::getBooleanFlow, true)

        val primaryUp = runBlocking {
            withTimeout(TIMEOUT) { instance.getBooleanFlow("primaryUp").first() }
        }
        assertFalse(primaryUp, "The primary up listener fired for the left release")
        node.performMouseInput {
            release(MouseButton.Secondary)
            click(pad)
        }
        composeRule.awaitProperty("primaryClick", instance::getBooleanFlow, true)
    }

    /**
     * A finger that lands on Pad beside a stylus holding its secondary button presses Primary, as
     * every touchscreen press does.
     */
    @Test
    fun fingerBesideStylusButtonPressesPrimary() {
        val instance = showSurface()
        val bounds = composeRule.onNodeWithTag(RIVE_TAG).fetchSemanticsNode().boundsInRoot
        val stylus = Offset(bounds.left + bounds.width * 5f / 6f, bounds.center.y)
        val finger = Offset(bounds.left + bounds.width / 3f, bounds.center.y)
        val fingerDown = MotionEvent.ACTION_POINTER_DOWN or
            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val downTime = SystemClock.uptimeMillis()

        // The stylus lands on Plain, which has no down listener, so only the finger can set
        // primaryDown.
        composeRule.runOnIdle {
            sendStylusEvent(downTime, MotionEvent.ACTION_DOWN, stylus)
            sendStylusEvent(downTime, fingerDown, stylus, finger)
        }

        composeRule.awaitProperty("primaryDown", instance::getBooleanFlow, true)
        composeRule.runOnIdle {
            sendStylusEvent(downTime, MotionEvent.ACTION_CANCEL, stylus, finger)
        }
    }

    /**
     * Sends [Rive] a touchscreen event with a stylus that holds its secondary button and, if
     * given, a finger.
     */
    private fun sendStylusEvent(
        downTime: Long,
        action: Int,
        stylus: Offset,
        finger: Offset? = null,
    ) {
        val positions = listOfNotNull(stylus, finger)
        val properties = Array(positions.size) { index ->
            MotionEvent.PointerProperties().apply {
                id = index
                toolType = if (index == 0) {
                    MotionEvent.TOOL_TYPE_STYLUS
                } else {
                    MotionEvent.TOOL_TYPE_FINGER
                }
            }
        }
        val coords = Array(positions.size) { index ->
            MotionEvent.PointerCoords().apply {
                x = positions[index].x
                y = positions[index].y
            }
        }
        val event = MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            positions.size,
            properties,
            coords,
            0,
            MotionEvent.BUTTON_STYLUS_SECONDARY,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN or InputDevice.SOURCE_STYLUS,
            0,
        )
        try {
            assertNotNull(shownView.get()).dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    /**
     * Shows the `mouse_buttons` fixture and returns its bound view model instance.
     *
     * @param useSecondStateMachine Whether [Rive] shows a second state machine of the same
     *    artboard instead of the first. Changing it replaces the state machine.
     */
    private fun showSurface(
        useSecondStateMachine: State<Boolean> = mutableStateOf(false),
    ): ViewModelInstance {
        val shownInstance = AtomicReference<ViewModelInstance?>()
        composeRule.setContent {
            val view = LocalView.current
            val resources = rememberTestRiveResources(
                RiveFileSource.RawRes.from(R.raw.mouse_buttons),
                riveWorker,
            )
            if (resources !is Result.Success) return@setContent
            val (file, artboard, firstStateMachine) = resources.value
            val secondStateMachine = rememberStateMachineResult(artboard)
            if (secondStateMachine !is Result.Success) return@setContent
            val stateMachine = if (useSecondStateMachine.value) {
                secondStateMachine.value
            } else {
                firstStateMachine
            }
            val binding = rememberViewModelInstanceResult(
                file,
                ViewModelSource.DefaultForArtboard(artboard).defaultInstance(),
            )
            if (binding !is Result.Success) return@setContent
            val instance = binding.value
            Rive(
                file = file,
                modifier = Modifier.fillMaxSize().testTag(RIVE_TAG),
                artboard = artboard,
                stateMachine = stateMachine,
                viewModelInstance = instance,
                fit = Fit.Fill,
            )
            SideEffect {
                shownView.set(view)
                shownInstance.set(instance)
            }
        }

        composeRule.awaitWithWallClock(
            timeoutMessage = { "Rive didn't show the mouse_buttons fixture" },
        ) {
            shownInstance.get() != null
        }
        return assertNotNull(shownInstance.get())
    }

    companion object {
        private const val RIVE_TAG = "Rive"
        private const val TIMEOUT = 5_000L
    }
}
