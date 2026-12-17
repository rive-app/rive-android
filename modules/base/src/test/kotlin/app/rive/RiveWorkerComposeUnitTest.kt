package app.rive

import android.opengl.EGL14
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.rive.core.RiveWorker
import app.rive.testutil.RuntimeComposition
import app.rive.testutil.installTraceMock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest

/** Verifies how the GPU Canvas worker composables report a worker that can't be created. */
@OptIn(ExperimentalDeferredRendering::class)
class RiveWorkerComposeUnitTest : FunSpec({
    installTraceMock()

    val lifecycleOwner = mockk<LifecycleOwner>(relaxed = true)

    // With no EGL display, the OpenGL render context can't be created, so neither can the worker.
    beforeTest {
        mockkStatic(EGL14::class)
        every { EGL14.eglGetDisplay(any()) } returns EGL14.EGL_NO_DISPLAY
        every { EGL14.eglGetError() } returns EGL14.EGL_NOT_INITIALIZED
    }
    afterTest { unmockkStatic(EGL14::class) }

    test("rememberDeferredRiveWorker throws with the creation error as the cause") {
        runTest {
            RuntimeComposition(this).use { composition ->
                val error = shouldThrow<RiveInitializationException> {
                    composition.setContent {
                        CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                            rememberDeferredRiveWorker()
                        }
                    }
                }
                error.message shouldBe "Failed to create Rive worker"
                error.cause.shouldBeInstanceOf<RiveInitializationException>()
                    .message shouldBe "Unable to get EGL display"
            }
        }
    }

    test("rememberDeferredRiveWorkerOrNull returns null and stores the creation error") {
        runTest {
            val errorState = mutableStateOf<Throwable?>(null)
            var composed = false
            var worker: RiveWorker? = null
            RuntimeComposition(this).use { composition ->
                composition.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                        worker = rememberDeferredRiveWorkerOrNull(errorState)
                        composed = true
                    }
                }
                composition.runUntilIdle()
            }
            composed shouldBe true
            worker.shouldBeNull()
            errorState.value.shouldBeInstanceOf<RiveInitializationException>()
                .message shouldBe "Unable to get EGL display"
        }
    }
})
