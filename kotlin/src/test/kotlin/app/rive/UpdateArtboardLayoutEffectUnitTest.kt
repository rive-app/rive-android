package app.rive

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.rive.core.ArtboardHandle
import app.rive.core.CommandQueue
import app.rive.core.FileHandle
import app.rive.core.RiveSurface
import app.rive.core.StateMachineHandle
import app.rive.testutil.RuntimeComposition
import app.rive.testutil.installTraceMock
import io.kotest.core.spec.style.FunSpec
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

/**
 * Tests [UpdateArtboardLayoutEffect] closed-surface handling on the JVM.
 *
 * Uses a real Composition and Recomposer with mocked worker calls and Android tracing to exercise
 * surface closure before a scheduled layout effect runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateArtboardLayoutEffectUnitTest : FunSpec({
    installCommandQueueTestFixture()
    installTraceMock()

    test("Fit.Layout skips closed surface and resizes replacement surface") {
        runTest {
            val worker = mockk<CommandQueue>(relaxed = true)
            val artboardHandle = ArtboardHandle(1L)
            val stateMachineHandle = StateMachineHandle(2L)
            val artboard = Artboard(artboardHandle, worker, FileHandle(3L), "Test Artboard")
            val stateMachine = StateMachine(stateMachineHandle, worker, artboardHandle, "Test SM")

            val staleSurface = TestRiveSurface(worker, width = 100, height = 200)
            var currentSurface by mutableStateOf<RiveSurface?>(staleSurface)
            var surfaceWidth by mutableIntStateOf(100)
            var surfaceHeight by mutableIntStateOf(200)
            val fit = Fit.Layout(scaleFactor = 2f)

            RuntimeComposition(this).use { composition ->
                composition.setContent {
                    UpdateArtboardLayoutEffect(
                        riveWorker = worker,
                        artboard = artboard,
                        stateMachine = stateMachine,
                        fit = fit,
                        surface = currentSurface,
                        surfaceWidth = surfaceWidth,
                        surfaceHeight = surfaceHeight,
                    )
                }

                // Close the captured surface before the scheduled LaunchedEffect runs, reproducing
                // onSurfaceTextureDestroyed closing the old RiveSurface before Compose cancels it.
                staleSurface.close()
                composition.runUntilIdle()

                verify(exactly = 0) {
                    worker.resizeArtboard(any(), any(), any())
                }
                verify(exactly = 0) {
                    worker.unsettleStateMachine(any())
                }

                val replacementSurface = TestRiveSurface(worker, width = 300, height = 400)
                currentSurface = replacementSurface
                surfaceWidth = 300
                surfaceHeight = 400
                composition.runUntilIdle()

                verify(exactly = 1) {
                    worker.resizeArtboard(artboardHandle, replacementSurface, 2f)
                }
                verify(exactly = 1) {
                    worker.unsettleStateMachine(stateMachineHandle)
                }
            }
        }
    }

    test("Non-Layout fit skips closed surface and resets on replacement surface") {
        runTest {
            val worker = mockk<CommandQueue>(relaxed = true)
            val artboardHandle = ArtboardHandle(10L)
            val stateMachineHandle = StateMachineHandle(20L)
            val artboard = Artboard(artboardHandle, worker, FileHandle(30L), "Test Artboard")
            val stateMachine = StateMachine(stateMachineHandle, worker, artboardHandle, "Test SM")

            val staleSurface = TestRiveSurface(worker, width = 100, height = 200)
            var currentSurface by mutableStateOf<RiveSurface?>(staleSurface)
            val fit = Fit.Contain()

            RuntimeComposition(this).use { composition ->
                composition.setContent {
                    UpdateArtboardLayoutEffect(
                        riveWorker = worker,
                        artboard = artboard,
                        stateMachine = stateMachine,
                        fit = fit,
                        surface = currentSurface,
                        surfaceWidth = 100,
                        surfaceHeight = 200,
                    )
                }

                staleSurface.close()
                composition.runUntilIdle()

                verify(exactly = 0) {
                    worker.resetArtboardSize(any())
                }
                verify(exactly = 0) {
                    worker.unsettleStateMachine(any())
                }

                currentSurface = TestRiveSurface(worker, width = 100, height = 200)
                composition.runUntilIdle()

                verify(exactly = 1) {
                    worker.resetArtboardSize(artboardHandle)
                }
                verify(exactly = 1) {
                    worker.unsettleStateMachine(stateMachineHandle)
                }
            }
        }
    }
})
