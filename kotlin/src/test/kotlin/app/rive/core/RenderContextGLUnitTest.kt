package app.rive.core

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import app.rive.RiveInitializationException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder

class RenderContextGLUnitTest : FunSpec({
    lateinit var display: EGLDisplay
    lateinit var config: EGLConfig
    lateinit var context: EGLContext

    beforeTest {
        mockkStatic(EGL14::class)
        display = mockk()
        config = mockk()
        context = mockk()
        every { EGL14.eglGetDisplay(any()) } returns display
        every { EGL14.eglInitialize(display, any(), any(), any(), any()) } returns true
        every {
            EGL14.eglChooseConfig(display, any(), any(), any(), any(), any(), any(), any())
        } answers {
            arg<Array<EGLConfig?>>(3)[0] = config
            arg<IntArray>(6)[0] = 1
            true
        }
        every { EGL14.eglGetConfigAttrib(any(), any(), any(), any(), any()) } returns true
        every { EGL14.eglCreateContext(display, config, any(), any(), any()) } returns context
        every { EGL14.eglDestroyContext(display, context) } returns true
        every { EGL14.eglTerminate(display) } returns true
        every { EGL14.eglGetError() } returns EGL14.EGL_NOT_INITIALIZED
    }

    afterTest { unmockkStatic(EGL14::class) }

    test("Create returns the created RenderContextGL without cleaning up on success") {
        val expectedRenderContext = mockk<RenderContextGL>()

        val result = RenderContextGL.create { _, _, _ -> expectedRenderContext }

        result shouldBe expectedRenderContext
        verify(exactly = 0) { EGL14.eglDestroyContext(any(), any()) }
        verify(exactly = 0) { EGL14.eglTerminate(any()) }
    }

    test("Create does not clean up EGL when initializing the display fails") {
        every { EGL14.eglInitialize(display, any(), any(), any(), any()) } returns false

        shouldThrow<RiveInitializationException> {
            RenderContextGL.create { _, _, _ -> error("Should not create RenderContextGL") }
        }

        verify(exactly = 0) { EGL14.eglDestroyContext(any(), any()) }
        verify(exactly = 0) { EGL14.eglTerminate(any()) }
    }

    test("Create terminates the EGL display when choosing a config fails") {
        every {
            EGL14.eglChooseConfig(display, any(), any(), any(), any(), any(), any(), any())
        } returns false

        shouldThrow<RiveInitializationException> {
            RenderContextGL.create { _, _, _ -> error("Should not create RenderContextGL") }
        }

        verify(exactly = 0) { EGL14.eglDestroyContext(any(), any()) }
        verify(exactly = 1) { EGL14.eglTerminate(display) }
    }

    test("Create terminates the EGL display when creating a context fails") {
        every {
            EGL14.eglCreateContext(display, config, any(), any(), any())
        } returns EGL14.EGL_NO_CONTEXT

        shouldThrow<RiveInitializationException> {
            RenderContextGL.create { _, _, _ -> error("Should not create RenderContextGL") }
        }

        verify(exactly = 0) { EGL14.eglDestroyContext(any(), any()) }
        verify(exactly = 1) { EGL14.eglTerminate(display) }
    }

    test(
        "Create destroys the EGL context and terminates the display when native initialization throws"
    ) {
        val expectedError = UnsatisfiedLinkError("Native library not loaded")

        val failure = shouldThrow<UnsatisfiedLinkError> {
            RenderContextGL.create { _, _, _ -> throw expectedError }
        }

        failure shouldBe expectedError
        verifyOrder {
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    test(
        "Create terminates the EGL display when destroying the EGL context returns false during cleanup"
    ) {
        val expectedError = UnsatisfiedLinkError("Native library not loaded")
        every { EGL14.eglDestroyContext(display, context) } returns false

        val failure = shouldThrow<UnsatisfiedLinkError> {
            RenderContextGL.create { _, _, _ -> throw expectedError }
        }

        failure shouldBe expectedError
        failure.suppressed.shouldBeEmpty()
        verifyOrder {
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    test(
        "Create terminates the EGL display and suppresses the error when destroying the EGL context throws"
    ) {
        val expectedError = UnsatisfiedLinkError("Native library not loaded")
        val cleanupError = RuntimeException("eglDestroyContext threw")
        every { EGL14.eglDestroyContext(display, context) } throws cleanupError

        val failure = shouldThrow<UnsatisfiedLinkError> {
            RenderContextGL.create { _, _, _ -> throw expectedError }
        }

        failure shouldBe expectedError
        failure.suppressed.toList() shouldBe listOf(cleanupError)
        verifyOrder {
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }
})
