package app.rive.compose

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.rive.Alignment
import app.rive.Fit
import app.rive.Result
import app.rive.Rive
import app.rive.RiveAndroidTest
import app.rive.RiveFileSource
import app.rive.StateMachine
import app.rive.ViewModelInstance
import app.rive.ViewModelSource
import app.rive.core.CommandQueueBridge
import app.rive.core.CommandQueueJNIBridge
import app.rive.core.RenderContextGL
import app.rive.core.RiveWorker
import app.rive.rememberViewModelInstanceResult
import app.rive.runtime.kotlin.test.R
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises multi-touch input on the Compose [Rive] surface. */
@RunWith(AndroidJUnit4::class)
class MultiTouchComposeTest : RiveAndroidTest() {
    companion object {
        private const val RIVE_TAG = "Rive"
        private const val TIMEOUT = 5_000L
    }

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var stateMachine: StateMachine
    private val surfaceTag = mutableStateOf(RIVE_TAG)
    private val movedPointerIds = mutableListOf<Int>()

    /** Records moves at the JNI boundary while forwarding all commands to the native worker. */
    override fun createTestRiveWorker(): RiveWorker {
        val native = CommandQueueJNIBridge()
        val bridge = object : CommandQueueBridge by native {
            /** Records the pointer ID sent to Rive by the production pointer modifier. */
            override fun cppPointerMove(
                pointer: Long,
                stateMachineHandle: Long,
                fit: Byte,
                alignment: Byte,
                layoutScale: Float,
                surfaceWidth: Float,
                surfaceHeight: Float,
                pointerID: Int,
                x: Float,
                y: Float,
            ) {
                movedPointerIds.add(pointerID)
                native.cppPointerMove(
                    pointer, stateMachineHandle, fit, alignment, layoutScale,
                    surfaceWidth, surfaceHeight, pointerID, x, y,
                )
            }
        }
        return RiveWorker(renderContext = RenderContextGL(), bridge = bridge)
    }

    /**
     * Shows the requested fixture and returns its bound view model instance.
     *
     * @param playing Whether to advance continuously while the surface is displayed.
     * @param fit Mapping used for rendering and input.
     * @param modifier Surface sizing for the fixture.
     * @param resource Raw Rive fixture to load.
     * @param artboardName Artboard to display, or null for the default.
     */
    private fun showSurface(
        playing: Boolean = true,
        fit: Fit = Fit.Fill,
        modifier: Modifier = Modifier.fillMaxSize(),
        resource: Int = R.raw.multitouch,
        artboardName: String? = null,
    ): ViewModelInstance {
        lateinit var instance: ViewModelInstance
        composeRule.setContent {
            val resources = rememberTestRiveResources(
                RiveFileSource.RawRes.from(resource),
                riveWorker,
                artboardName,
            )
            if (resources !is Result.Success) return@setContent
            val (file, artboard, machine) = resources.value
            val binding = rememberViewModelInstanceResult(
                file,
                ViewModelSource.DefaultForArtboard(artboard).defaultInstance(),
            )
            if (binding !is Result.Success) return@setContent
            stateMachine = machine
            instance = binding.value
            Rive(
                file = file,
                playing = playing,
                modifier = modifier.testTag(surfaceTag.value),
                artboard = artboard,
                stateMachine = machine,
                viewModelInstance = instance,
                fit = fit,
            )
        }

        composeRule.waitUntil(TIMEOUT) {
            composeRule.onAllNodes(hasTestTag(surfaceTag.value)).fetchSemanticsNodes().isNotEmpty()
        }
        return instance
    }

    /** Two contacts on one target contribute independently to its occupancy. */
    @Test
    fun overlappingFingersAreCountedIndependently() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val position = boundsToTouchOffset(node.fetchSemanticsNode().boundsInRoot, 0)

        node.performTouchInput { down(0, position) }
        instance.awaitDownCounts(1)
        node.performTouchInput { down(1, position) }
        instance.awaitDownCounts(2)
        node.performTouchInput { up(1) }
        instance.awaitDownCounts(1)
        node.performTouchInput { up(0) }
        instance.awaitDownCounts(0)
    }

    /** Releasing the second finger on the Compose Rive surface must leave the first target down. */
    @Test
    fun composeHeldTargetSurvivesSecondFingerRelease() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val first = "Target 1/Down"
        val second = "Target 2/Down"

        composeRule.awaitProperty(first, instance::getBooleanFlow, false)
        node.performTouchInput { down(0, boundsToTouchOffset(bounds, 0)) }
        composeRule.awaitProperty(first, instance::getBooleanFlow, true)
        node.performTouchInput { down(1, boundsToTouchOffset(bounds, 1)) }
        composeRule.awaitProperty(second, instance::getBooleanFlow, true)

        node.performTouchInput { up(1) }
        // Wait for the release to reach Rive before reading the still-held target.
        composeRule.awaitProperty(second, instance::getBooleanFlow, false)
        composeRule.awaitProperty(first, instance::getBooleanFlow, true)

        node.performTouchInput { up(0) }
        composeRule.awaitProperty(first, instance::getBooleanFlow, false)
    }

    /** Another contact's press and release must not generate moves for a stationary finger. */
    @Test
    fun stationaryFingerReceivesNoMoveOnSecondFingerPressOrRelease() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val first = boundsToTouchOffset(bounds, 0)
        val second = boundsToTouchOffset(bounds, 1)
        node.performTouchInput { down(0, first) }
        composeRule.awaitProperty("Target 1/Down", instance::getBooleanFlow, true)

        // A real move establishes that the recorder sees this finger at the JNI boundary.
        node.performTouchInput { moveTo(0, first + Offset(8f, 0f)) }
        val heldId = composeRule.runOnIdle { movedPointerIds.last() }
        composeRule.runOnIdle { movedPointerIds.clear() }
        node.performTouchInput { down(1, second) }
        composeRule.awaitProperty("Target 2/Down", instance::getBooleanFlow, true)
        val onPress = composeRule.runOnIdle { movedPointerIds.count { it == heldId } }
        composeRule.runOnIdle { movedPointerIds.clear() }
        node.performTouchInput { up(1) }
        composeRule.awaitProperty("Target 2/Down", instance::getBooleanFlow, false)
        val onRelease = composeRule.runOnIdle { movedPointerIds.count { it == heldId } }
        node.performTouchInput { up(0) }

        assertEquals(
            listOf(0, 0),
            listOf(onPress, onRelease),
            "Moves for the held finger on press and release",
        )
    }

    /** Held contacts can leave the surface and re-enter over each other's original targets. */
    @Test
    fun fingersCanLeaveAndReenterOnDifferentTargets() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val first = boundsToTouchOffset(bounds, 0)
        val second = boundsToTouchOffset(bounds, 1)
        val outside = Offset(-100f, -100f)

        node.performTouchInput {
            down(0, first)
            down(1, second)
        }
        instance.awaitDownCounts(1, 1)
        node.performTouchInput { moveTo(0, outside) }
        instance.awaitDownCounts(0, 1)
        node.performTouchInput { moveTo(1, outside) }
        instance.awaitDownCounts(0, 0)
        node.performTouchInput { moveTo(0, second) }
        instance.awaitDownCounts(0, 1)
        node.performTouchInput { moveTo(1, first) }
        instance.awaitDownCounts(1, 1)
        node.performTouchInput {
            up(0)
            up(1)
        }
        instance.awaitDownCounts(0, 0)
    }

    /** Moving each finger into the next occupied column transfers exactly one contact. */
    @Test
    fun cyclingFiveFingersUpdatesEachTargetsCount() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val counts = IntArray(5) { 1 }

        node.performTouchInput {
            for (id in counts.indices) down(id, boundsToTouchOffset(bounds, id))
        }
        instance.awaitDownCounts(*counts)
        for (id in counts.indices) {
            val next = (id + 1) % counts.size
            node.performTouchInput { moveTo(id, boundsToTouchOffset(bounds, next)) }
            counts[id]--
            counts[next]++
            instance.awaitDownCounts(*counts)
        }
        node.performTouchInput { for (id in counts.indices) up(id) }
        instance.awaitDownCounts(0, 0, 0, 0, 0)
    }

    /** Exit alone leaves a scroll constraint active even if the contact never moved. */
    @Test
    fun cancelReleasesScrollConstraint() {
        // A held scroll keeps Compose busy. Advance only on input so cancel can be injected.
        val instance =
            showSurface(playing = false, resource = R.raw.pointer_cancel, artboardName = "Scroll")
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        node.performTouchInput { down(center) }
        composeRule.awaitProperty("active", instance::getBooleanFlow, true)
        node.performTouchInput { cancel() }
        composeRule.awaitProperty("active", instance::getBooleanFlow, false)
    }

    /** Sticky event flags distinguish cancellation from a subsequent successful tap. */
    @Test
    fun cancelExitsWithoutReleasingOnTargetOrClicking() {
        val instance = showSurface(resource = R.raw.pointer_cancel, artboardName = "Target")
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        node.performTouchInput { down(center) }
        composeRule.awaitProperty("down", instance::getBooleanFlow, true)
        node.performTouchInput { cancel() }
        composeRule.awaitProperty("exit", instance::getBooleanFlow, true)
        composeRule.awaitProperty("exitX", instance::getNumberFlow, "center") { it in 249f..251f }
        composeRule.awaitProperty("up", instance::getBooleanFlow, false)
        composeRule.awaitProperty("click", instance::getBooleanFlow, false)

        node.performTouchInput {
            down(center)
            up()
        }
        composeRule.awaitProperty("up", instance::getBooleanFlow, true)
        composeRule.awaitProperty("click", instance::getBooleanFlow, true)
    }

    /** Contain leaves a strip to the left of the right-aligned square artboard. */
    @Test
    fun cancelAccountsForContainAlignment() {
        val instance = showSurface(
            fit = Fit.Contain(Alignment.CenterRight),
            modifier = Modifier.size(180.dp, 120.dp),
            resource = R.raw.pointer_cancel,
            artboardName = "Target",
        )
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        node.performTouchInput { down(Offset(width - height / 2f, height / 2f)) }
        composeRule.awaitProperty("down", instance::getBooleanFlow, true)
        node.performTouchInput { cancel() }
        composeRule.awaitProperty("exitX", instance::getNumberFlow, "artboard center") {
            it in 249f..251f
        }
    }

    /** Cover crops the left of the square, so surface center is not artboard center. */
    @Test
    fun cancelAccountsForCoverCrop() {
        val instance = showSurface(
            fit = Fit.Cover(Alignment.CenterRight),
            modifier = Modifier.size(120.dp, 180.dp),
            resource = R.raw.pointer_cancel,
            artboardName = "Target",
        )
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        node.performTouchInput { down(center) }
        composeRule.awaitProperty("down", instance::getBooleanFlow, true)
        node.performTouchInput { cancel() }
        // The center is two thirds of the way across the 500-unit artboard.
        composeRule.awaitProperty("exitX", instance::getNumberFlow, "cropped center") {
            it in 332f..335f
        }
    }

    /** Layout uses an explicit scale rather than fitting the authored bounds. */
    @Test
    fun cancelAccountsForLayoutScale() {
        val instance = showSurface(
            fit = Fit.Layout(scaleFactor = 2f),
            resource = R.raw.pointer_cancel,
            artboardName = "Target",
        )
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        node.performTouchInput { down(Offset(200f, 200f)) }
        composeRule.awaitProperty("down", instance::getBooleanFlow, true)
        node.performTouchInput { cancel() }
        composeRule.awaitProperty("exitX", instance::getNumberFlow, "scaled position") {
            it in 99f..101f
        }
    }

    /** Cancelling a drag inside the target must not activate its release listeners. */
    @Test
    fun cancelDuringDragExitsWithoutActivatingTarget() {
        val instance = showSurface(resource = R.raw.pointer_cancel, artboardName = "Target")
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        node.performTouchInput {
            down(center)
            moveTo(center.copy(x = width * 0.3f))
        }
        composeRule.awaitProperty("drag", instance::getBooleanFlow, true)
        node.performTouchInput { cancel() }
        composeRule.awaitProperty("exit", instance::getBooleanFlow, true)
        composeRule.awaitProperty("exitX", instance::getNumberFlow, "drag endpoint") {
            it in
                149f..151f
        }
        composeRule.awaitProperty("up", instance::getBooleanFlow, false)
        composeRule.awaitProperty("click", instance::getBooleanFlow, false)
    }

    /** A single cancel clears all five held contacts after the surface modifier recomposes. */
    @Test
    fun cancelAfterRecompositionClearsEveryHeldTarget() {
        val instance = showSurface()
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val bounds = node.fetchSemanticsNode().boundsInRoot
        node.performTouchInput {
            for (id in 0 until 5) down(id, boundsToTouchOffset(bounds, id))
        }
        instance.awaitDownCounts(1, 1, 1, 1, 1)

        // Change the modifier on the same surface while all fingers stay down.
        composeRule.runOnIdle { surfaceTag.value = "Recomposed surface" }
        composeRule.onNodeWithTag("Recomposed surface").performTouchInput { cancel() }
        instance.awaitDownCounts(0, 0, 0, 0, 0)
    }

    /** Cancellation after state machine disposal must complete without calling the closed owner. */
    @Test
    fun cancelAfterStateMachineClosesCompletesTeardown() {
        val instance = showSurface(playing = false)
        val node = composeRule.onNodeWithTag(RIVE_TAG)
        val position = boundsToTouchOffset(node.fetchSemanticsNode().boundsInRoot, 0)
        node.performTouchInput { down(0, position) }
        instance.awaitDownCounts(1)

        // Force the teardown ordering where cancellation arrives after resource disposal.
        composeRule.runOnIdle { stateMachine.close() }
        node.performTouchInput { cancel() }
    }

    /**
     * Waits for the fixture's DownCount bindings, starting at Target 1.
     *
     * @param expected Number of held contacts on each successive target.
     */
    private fun ViewModelInstance.awaitDownCounts(vararg expected: Int) {
        expected.forEachIndexed { index, count ->
            composeRule.awaitProperty(
                "Target ${index + 1}/DownCount",
                ::getNumberFlow,
                count.toFloat(),
            )
        }
    }

    /** Returns the center of the zero-based target column in the five-column multitouch fixture. */
    private fun boundsToTouchOffset(bounds: Rect, index: Int): Offset =
        Offset(bounds.width / 5f * (index + 0.5f), bounds.height / 2f)
}
