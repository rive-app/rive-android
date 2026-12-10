package app.rive.core

import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import app.rive.RiveInitializationException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.mockk

class RenderContextGLUnitTest : FunSpec({
    test("Create returns the created RenderContextGL without cleaning up on success") {
        val display = mockk<EGLDisplay>()
        val config = mockk<EGLConfig>()
        val context = mockk<EGLContext>()
        val expectedRenderContext = mockk<RenderContextGL>()
        var destroyCalled = false
        var terminateCalled = false

        val result = RenderContextGL.create(
            displayFactory = { display },
            configFactory = { config },
            contextFactory = { _, _ -> context },
            destroyContext = { _, _ ->
                destroyCalled = true
                true
            },
            terminateDisplay = { _ ->
                terminateCalled = true
                true
            },
            renderContextFactory = { _, _, _ -> expectedRenderContext },
        )

        result shouldBe expectedRenderContext
        destroyCalled shouldBe false
        terminateCalled shouldBe false
    }

    test("Create terminates the EGL display when choosing a config fails") {
        val display = mockk<EGLDisplay>()
        val expectedError = RiveInitializationException("Unable to find a suitable EGL config")
        var destroyCalled = false
        val terminatedDisplays = mutableListOf<EGLDisplay>()

        val failure = shouldThrow<RiveInitializationException> {
            RenderContextGL.create(
                displayFactory = { display },
                configFactory = { throw expectedError },
                contextFactory = { _, _ -> error("Should not create context") },
                destroyContext = { _, _ ->
                    destroyCalled = true
                    true
                },
                terminateDisplay = { actualDisplay ->
                    terminatedDisplays.add(actualDisplay)
                    true
                },
                renderContextFactory = { _, _, _ -> error("Should not create RenderContextGL") },
            )
        }

        failure shouldBe expectedError
        destroyCalled shouldBe false
        terminatedDisplays shouldBe listOf(display)
    }

    test("Create terminates the EGL display when creating a context fails") {
        val display = mockk<EGLDisplay>()
        val config = mockk<EGLConfig>()
        val expectedError = RiveInitializationException("Unable to create EGL context")
        var destroyCalled = false
        val terminatedDisplays = mutableListOf<EGLDisplay>()

        val failure = shouldThrow<RiveInitializationException> {
            RenderContextGL.create(
                displayFactory = { display },
                configFactory = { config },
                contextFactory = { _, _ -> throw expectedError },
                destroyContext = { _, _ ->
                    destroyCalled = true
                    true
                },
                terminateDisplay = { actualDisplay ->
                    terminatedDisplays.add(actualDisplay)
                    true
                },
                renderContextFactory = { _, _, _ -> error("Should not create RenderContextGL") },
            )
        }

        failure shouldBe expectedError
        destroyCalled shouldBe false
        terminatedDisplays shouldBe listOf(display)
    }

    test(
        "Create destroys the EGL context and terminates the display when native initialization throws"
    ) {
        val display = mockk<EGLDisplay>()
        val config = mockk<EGLConfig>()
        val context = mockk<EGLContext>()
        val expectedError = UnsatisfiedLinkError("Native library not loaded")
        val cleanupEvents = mutableListOf<Any>()

        val failure = shouldThrow<UnsatisfiedLinkError> {
            RenderContextGL.create(
                displayFactory = { display },
                configFactory = { config },
                contextFactory = { _, _ -> context },
                destroyContext = { actualDisplay, actualContext ->
                    cleanupEvents.add("destroy")
                    cleanupEvents.add(actualDisplay)
                    cleanupEvents.add(actualContext)
                    true
                },
                terminateDisplay = { actualDisplay ->
                    cleanupEvents.add("terminate")
                    cleanupEvents.add(actualDisplay)
                    true
                },
                renderContextFactory = { _, _, _ -> throw expectedError },
            )
        }

        failure shouldBe expectedError
        cleanupEvents shouldBe listOf("destroy", display, context, "terminate", display)
    }

    listOf(false, true).forEach { throwOnDestroy ->
        test(
            "Create still terminates the EGL display when destroying the EGL context fails during cleanup, throws=$throwOnDestroy"
        ) {
            val display = mockk<EGLDisplay>()
            val config = mockk<EGLConfig>()
            val context = mockk<EGLContext>()
            val startupError = UnsatisfiedLinkError("Native library not loaded")
            val cleanupError = RuntimeException("eglDestroyContext threw")
            val cleanupEvents = mutableListOf<Any>()

            val failure = shouldThrow<UnsatisfiedLinkError> {
                RenderContextGL.create(
                    displayFactory = { display },
                    configFactory = { config },
                    contextFactory = { _, _ -> context },
                    destroyContext = { actualDisplay, actualContext ->
                        cleanupEvents.add("destroy")
                        cleanupEvents.add(actualDisplay)
                        cleanupEvents.add(actualContext)
                        if (throwOnDestroy) {
                            throw cleanupError
                        }
                        false
                    },
                    terminateDisplay = { actualDisplay ->
                        cleanupEvents.add("terminate")
                        cleanupEvents.add(actualDisplay)
                        true
                    },
                    renderContextFactory = { _, _, _ -> throw startupError },
                )
            }

            failure shouldBe startupError
            cleanupEvents shouldBe listOf("destroy", display, context, "terminate", display)
            if (throwOnDestroy) {
                failure.suppressed.toList() shouldBe listOf(cleanupError)
            } else {
                failure.suppressed.shouldBeEmpty()
            }
        }
    }
})
