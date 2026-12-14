package app.rive

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.rive.core.ArtboardHandle
import app.rive.core.CommandQueue
import app.rive.core.FileHandle
import app.rive.core.RiveSurface
import app.rive.core.StateMachineHandle
import app.rive.testutil.RuntimeComposition
import app.rive.testutil.installTraceMock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

/**
 * Tests Compose resource lifetimes on the JVM using a real Composition and Recomposer.
 *
 * Teardown tests exercise [rememberRiveFile] and [rememberStateMachineResult] with real worker
 * reference counting. Explicit recomposer cancellation isolates shutdown ordering.
 *
 * Layout tests close the captured surface before [UpdateArtboardLayoutEffect] runs and verify
 * that the effect applies layout to a same-size replacement using a mocked worker.
 * Both groups mock Android tracing and run without an Activity or ComposeView.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ComposeResourceLifecycleTest : FunSpec({
    val fixture = installCommandQueueTestFixture()
    installTraceMock()

    for (cancelRecomposer in listOf(false, true)) {
        for (useKey in listOf(false, true)) {
            test("Teardown cancelRecomposer=$cancelRecomposer key=$useKey") {
                runTest {
                    val events = mutableListOf<String>()
                    val worker =
                        CommandQueue(fixture.renderContextMock, fixture.commandQueueBridgeMock)
                    val bridge = fixture.commandQueueBridgeMock
                    every { bridge.cppLoadFile(any(), any(), any(), any()) } answers {
                        worker.onFileLoaded(secondArg(), FileHandle(1))
                        1L
                    }
                    every { bridge.cppCreateDefaultStateMachine(any(), any(), any()) } answers {
                        worker.onStateMachineInstantiated(secondArg(), StateMachineHandle(1))
                        1L
                    }
                    every { bridge.cppDeleteFile(any(), any(), any()) } answers {
                        events.add("file")
                    }
                    every { bridge.cppDeleteStateMachine(any(), any(), any()) } answers {
                        events.add("state machine")
                    }
                    val composition = RuntimeComposition(this)
                    var stateMachine: StateMachine? = null
                    val source = RiveFileSource.Bytes(byteArrayOf())
                    try {
                        composition.setContent {
                            // Same synchronous reference release as rememberRiveWorker.
                            DisposableEffect(worker) {
                                onDispose {
                                    events.add("worker reference")
                                    worker.release("Test", "Compose dispose")
                                }
                            }
                            val file = rememberRiveFile(source, worker)
                            if (file is Result.Success) {
                                val artboard = remember(file.value) {
                                    Artboard(
                                        ArtboardHandle(1),
                                        worker,
                                        file.value.fileHandle,
                                        null
                                    )
                                }
                                if (useKey) {
                                    key(0) {
                                        stateMachine =
                                            (
                                                rememberStateMachineResult(
                                                    artboard
                                                ) as? Result.Success
                                                )?.value
                                    }
                                } else {
                                    stateMachine =
                                        (
                                            rememberStateMachineResult(
                                                artboard
                                            ) as? Result.Success
                                            )?.value
                                }
                            }
                        }
                        composition.runUntilIdle()
                        check(stateMachine != null) { "State machine was not composed" }
                        worker.refCount shouldBe 2

                        // Window/lifecycle shutdown can cancel effects before composition disposal.
                        if (cancelRecomposer) composition.cancelRecomposer()
                        composition.dispose()

                        stateMachine!!.closed shouldBe true
                        worker.refCount shouldBe 0
                        if (cancelRecomposer) {
                            events shouldBe listOf("worker reference", "file")
                        } else {
                            events shouldBe listOf("worker reference", "state machine", "file")
                        }
                    } finally {
                        composition.close()
                        // Do not let the native shutdown thread outlive the fixture's bridge mocks.
                        worker.awaitShutdown(5_000) shouldBe true
                    }
                }
            }
        }
    }

    context("Artboard layout") {
        test("Fit.Layout skips closed surface and resizes replacement surface") {
            runTest {
                val worker = mockk<CommandQueue>(relaxed = true)
                val artboardHandle = ArtboardHandle(1L)
                val stateMachineHandle = StateMachineHandle(2L)
                val artboard = Artboard(artboardHandle, worker, FileHandle(3L), "Test Artboard")
                val stateMachine =
                    StateMachine(stateMachineHandle, worker, artboardHandle, "Test SM")

                val staleSurface = TestRiveSurface(worker, width = 100, height = 200)
                var currentSurface by mutableStateOf<RiveSurface?>(staleSurface)
                val fit = Fit.Layout(scaleFactor = 2f)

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

                    // Only the surface identity changes, so it must restart the effect on its own.
                    val replacementSurface = TestRiveSurface(worker, width = 100, height = 200)
                    currentSurface = replacementSurface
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
                val stateMachine =
                    StateMachine(stateMachineHandle, worker, artboardHandle, "Test SM")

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
    }
})
