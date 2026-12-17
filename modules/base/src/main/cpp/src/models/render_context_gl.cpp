#include <GLES3/gl3.h>
// gl2ext.h needs the GL types from gl3.h.
#include <GLES2/gl2ext.h>
#include <cstring>
#include <vector>

#include "helpers/egl_error.hpp"
#include "helpers/rive_log.hpp"
#include "models/egl_result.hpp"
#include "models/render_context.hpp"
#include "models/render_surface_gl.hpp"
#include "rive/gpu_texture_format.hpp"
#include "rive/renderer/gl/render_context_gl_impl.hpp"
#include "rive/renderer/gl/render_target_gl.hpp"
#include "rive/renderer/ore/ore_context_gl.hpp"

namespace rive_android
{
namespace
{
std::string errorString(int32_t errorCode)
{
  return EGLErrorString(static_cast<EGLint>(errorCode));
}

EGLSurface createPBufferSurface(EGLDisplay eglDisplay, EGLContext eglContext)
{
  RiveLogD(TAG_RC, "Creating 1x1 PBuffer surface for EGL context");

  EGLint configID = 0;
  eglQueryContext(eglDisplay, eglContext, EGL_CONFIG_ID, &configID);

  EGLConfig config;
  EGLint configCount = 0;
  EGLint configAttributes[] = {EGL_CONFIG_ID, configID, EGL_NONE};
  eglChooseConfig(eglDisplay, configAttributes, &config, 1, &configCount);

  if (configCount == 1)
  {
    EGLint pBufferAttributes[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    auto surface = eglCreatePbufferSurface(
        eglDisplay,
        config,
        pBufferAttributes);
    if (surface != EGL_NO_SURFACE)
    {
      RiveLogD(TAG_RC, "Successfully created PBuffer surface");
      return surface;
    }

    RiveLogE(
        TAG_RC,
        "Failed to create PBuffer surface. Error: %s",
        errorString(eglGetError()).c_str());
    return EGL_NO_SURFACE;
  }

  RiveLogE(TAG_RC, "Failed to choose EGL config for PBuffer surface");
  return EGL_NO_SURFACE;
}

/**
 * GL ES reports eight error codes (five core, plus the KHR_debug stack errors
 * and KHR_robustness context loss), and glGetError() clears one recorded
 * error per call. A driver that keeps one flag per code has at most this many
 * pending.
 */
constexpr static int GL_ES_ERROR_CODE_COUNT = 8;

/** Whether an EGL error means this context can no longer be used. */
bool isContextLostEGLError(EGLint error)
{
  switch (error)
  {
    case EGL_CONTEXT_LOST:
    case EGL_BAD_CONTEXT:
    case EGL_BAD_DISPLAY:
    case EGL_NOT_INITIALIZED:
      return true;
    default:
      return false;
  }
}
} // namespace

RenderContextGL::RenderContextGL(EGLDisplay eglDisplay, EGLContext eglContext)
    : RenderContext()
    , eglDisplay(eglDisplay)
    , eglContext(eglContext)
    , pBuffer(createPBufferSurface(eglDisplay, eglContext))
{}

StartupResult RenderContextGL::initialize()
{
  if (pBuffer == EGL_NO_SURFACE)
  {
    auto error = eglGetError();
    RiveLogE(
        TAG_RC,
        "Failed to create PBuffer surface. Error: %s",
        errorString(eglGetError()).c_str());
    return {false, error, "Failed to create PBuffer surface"};
  }

  RiveLogD(TAG_RC, "Making EGL context current with PBuffer surface");
  auto contextCurrentSuccess = eglMakeCurrent(
      eglDisplay,
      pBuffer,
      pBuffer,
      eglContext);
  if (!contextCurrentSuccess)
  {
    auto error = eglGetError();
    RiveLogE(
        TAG_RC,
        "Failed to make EGL context current. Error: %s",
        errorString(eglGetError()).c_str());
    return {false, error, "Failed to make EGL context current"};
  }

  RiveLogD(TAG_RC, "Creating Rive RenderContextGL");
  riveContext = rive::gpu::RenderContextGLImpl::MakeContext();
  if (!riveContext)
  {
    auto error = eglGetError();
    RiveLogE(
        TAG_RC,
        "Failed to create Rive RenderContextGL. Error: %s",
        errorString(eglGetError()).c_str());
    return {false, error, "Failed to create Rive RenderContextGL"};
  }

  return {true, EGL_SUCCESS, "RenderContextGL initialized successfully"};
}

void RenderContextGL::precompileShaders()
{
  // The worker keeps this EGL context current, including before any window
  // exists. Match the default frame options used by Android's draw path.
  riveContext->static_impl_cast<rive::gpu::RenderContextGLImpl>()
      ->tryStartAsyncUbershaderCreation(riveContext->selectInterlockMode({}));
}

void RenderContextGL::destroy()
{
  RiveLogD(TAG_RC, "Destroying Rive render context and its GL resources");
  // Resetting this unique_ptr destroys the Rive render context and its GL
  // resources. Their destructors issue GL calls, so the worker's EGL context
  // must remain current until reset() returns.
  riveContext.reset();

  RiveLogD(TAG_RC, "Releasing EGL context and surface bindings");
  eglMakeCurrent(eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

  if (pBuffer != EGL_NO_SURFACE)
  {
    RiveLogD(TAG_RC, "Destroying PBuffer surface");
    eglDestroySurface(eglDisplay, pBuffer);
    pBuffer = EGL_NO_SURFACE;
    if (auto error = eglGetError(); error != EGL_SUCCESS)
    {
      RiveLogE(
          TAG_RC,
          "Failed to destroy PBuffer surface. Error: %s",
          errorString(error).c_str());
    }
  }
}

EGLint RenderContextGL::destroySurface(EGLSurface surface)
{
  if (surface == EGL_NO_SURFACE)
  {
    RiveLogE(TAG_RC, "Cannot destroy EGL_NO_SURFACE");
    return EGL_BAD_SURFACE;
  }
  if (surface == pBuffer)
  {
    RiveLogE(
        TAG_RC,
        "Cannot destroy the worker's background PBuffer through "
        "destroySurface");
    return EGL_BAD_SURFACE;
  }
  bool unboundContext = false;
  if (eglGetCurrentSurface(EGL_DRAW) == surface ||
      eglGetCurrentSurface(EGL_READ) == surface)
  {
    if (eglGetCurrentContext() != eglContext)
    {
      RiveLogE(
          TAG_RC,
          "Cannot destroy EGL surface: surface is current on a "
          "different EGL context");
      return EGL_BAD_CONTEXT;
    }
    RiveLogD(
        TAG_RC,
        "Switching to background PBuffer before destroying EGL surface");
    // EGL defers destruction while a surface is current. Bind the
    // background pbuffer for both drawing and reading, keeping the same EGL
    // context. For window surfaces, this lets EGL clean up before the
    // Kotlin caller releases the Surface and SurfaceTexture (or closes the
    // ImageReader).
    if (!eglMakeCurrent(eglDisplay, pBuffer, pBuffer, eglContext))
    {
      const EGLint error = consume_egl_error_or_default(
          EGL_BAD_CONTEXT,
          TAG_RC);
      RiveLogE(
          TAG_RC,
          "Failed to make background PBuffer current before "
          "destroying EGL surface. Error: %s",
          errorString(error).c_str());
      if (isContextLostEGLError(error))
      {
        markContextLost("eglMakeCurrent before destroying a surface");
      }
      // Destroy the surface anyway, so a failed switch does not leak it and
      // the Android window behind it. Unbinding lets EGL destroy it now.
      unboundContext = eglMakeCurrent(
          eglDisplay,
          EGL_NO_SURFACE,
          EGL_NO_SURFACE,
          EGL_NO_CONTEXT);
      if (!unboundContext)
      {
        const EGLint unbindError = consume_egl_error_or_default(
            EGL_BAD_CONTEXT,
            TAG_RC);
        RiveLogE(
            TAG_RC,
            "Failed to unbind EGL context before destroying EGL surface. "
            "Error: %s",
            errorString(unbindError).c_str());
      }
    }
  }
  const bool destroyed = eglDestroySurface(eglDisplay, surface);
  const EGLint destroyError = destroyed ? EGL_SUCCESS
                                        : consume_egl_error_or_default(
                                              EGL_BAD_SURFACE,
                                              TAG_RC);
  if (!destroyed)
  {
    RiveLogE(
        TAG_RC,
        "eglDestroySurface failed. Error: %s",
        errorString(destroyError).c_str());
  }
  // A context that is still usable needs to be current again, so later GL
  // cleanup on this thread still has a context. Nothing retries a failed
  // switch, so any error here marks the context lost.
  if (unboundContext && !isContextLost() &&
      !eglMakeCurrent(eglDisplay, pBuffer, pBuffer, eglContext))
  {
    RiveLogE(
        TAG_RC,
        "Failed to make background PBuffer current after destroying EGL "
        "surface. Error: %s",
        errorString(consume_egl_error_or_default(EGL_BAD_CONTEXT, TAG_RC))
            .c_str());
    markContextLost("eglMakeCurrent after destroying a surface");
  }
  return destroyError;
}

rive::rcp<rive::RenderImage> RenderContextGL::createRenderImage(
    uint32_t width,
    uint32_t height,
    std::unique_ptr<const uint8_t[]> imageDataRGBA)
{
  auto mipLevelCount = rive::math::msb(height | width);
  RiveLogD(TAG_RC, "Creating RiveRenderImage");
  // Android ImageDecoder gives us only the base RGBA level; the renderer must
  // generate the remaining mips instead of reading a full mip chain.
  auto texture = riveContext->impl()->makeImageTexture(
      width,
      height,
      mipLevelCount,
      rive::GPUTextureFormat::rgba32,
      imageDataRGBA.get(),
      /*blockWidth=*/1,
      /*blockHeight=*/1,
      /*srgb=*/false,
      /*generateRemainingMips=*/true);
  return rive::make_rcp<rive::RiveRenderImage>(texture);
}

rive::gpu::RenderTarget* RenderContextGL::createRenderTarget(
    RenderSurface*,
    uint32_t width,
    uint32_t height)
{
  // GL render target creation only needs the requested dimensions. The
  // surface parameter is present for the shared RenderContext interface,
  // where Vulkan needs it to read prepared frame metadata.
  GLint actualSampleCount = 1;
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  glGetIntegerv(GL_SAMPLES, &actualSampleCount);
  RiveLogD(
      TAG_RC,
      "Creating GL render target (sample count: %d)",
      actualSampleCount);
  return new rive::gpu::FramebufferRenderTargetGL(
      width,
      height,
      0,
      actualSampleCount);
}

rive::gpu::RenderTarget* RenderContextGL::beginFrame(RenderSurface* surface)
{
  auto* glSurface = static_cast<RenderSurfaceGL*>(surface);
  auto eglSurface = glSurface->getOrCreateEGLSurface(eglDisplay);
  if (eglSurface == EGL_NO_SURFACE)
  {
    const EGLint error = eglGetError();
    RiveLogE(
        TAG_RC,
        "Failed to create EGL window surface: %s",
        errorString(error).c_str());
    if (isContextLostEGLError(error))
    {
      markContextLost("eglCreateWindowSurface");
    }
    return nullptr;
  }

  // Capture the old drawable before eglMakeCurrent(), after which querying
  // EGL_DRAW would necessarily return eglSurface. Although FBOs belong to
  // the EGLContext rather than its drawable, Android emulator drivers can
  // report GL_FRAMEBUFFER_UNSUPPORTED when an Ore scratch FBO survives an
  // ImageReader EGLSurface replacement. Comparing the opaque EGLSurface IDs
  // lets stable surfaces retain the cache while transitions discard it.
  const EGLSurface previousEglSurface = eglGetCurrentSurface(EGL_DRAW);
  if (!eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext))
  {
    const EGLint error = eglGetError();
    RiveLogE(
        TAG_RC,
        "Failed to make EGL context current for render target. Error: %s",
        errorString(error).c_str());
    if (isContextLostEGLError(error))
    {
      markContextLost("eglMakeCurrent");
    }
    return nullptr;
  }
  if (previousEglSurface != eglSurface)
  {
    auto* oreContext = static_cast<rive::ore::ContextGL*>(riveContext->ore());
    oreContext->invalidateScratchFramebuffers();
  }
  return glSurface->getOrCreateRenderTarget(this);
}

bool RenderContextGL::flush(RenderSurface* surface)
{
  auto* renderTarget = surface->renderTarget();
  if (renderTarget == nullptr)
  {
    return false;
  }
  riveContext->flush({
      .renderTarget = renderTarget,
  });
  return true;
}

bool RenderContextGL::present(RenderSurface* surface)
{
  auto* glSurface = static_cast<RenderSurfaceGL*>(surface);
  auto eglSurface = glSurface->eglSurface();
  if (!eglSwapBuffers(eglDisplay, eglSurface))
  {
    const EGLint error = eglGetError();
    RiveLogE(
        TAG_RC,
        "Failed to swap EGL buffers in present. Error: %s",
        errorString(error).c_str());
    if (isContextLostEGLError(error))
    {
      markContextLost("eglSwapBuffers");
    }
    return false;
  }
  return true;
}

bool RenderContextGL::readPixels(
    RenderSurface*,
    uint32_t width,
    uint32_t height,
    uint8_t* pixels)
{
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  glFinish();
  // Clear errors left by earlier GL calls, so the check below only covers this
  // readback, but still catch a lost context they report. If errors remain
  // after GL_ES_ERROR_CODE_COUNT calls, the check below reports the readback
  // as failed rather than returning pixels that may be wrong.
  for (int i = 0; i < GL_ES_ERROR_CODE_COUNT; ++i)
  {
    const GLenum earlierError = glGetError();
    if (earlierError == GL_NO_ERROR)
    {
      break;
    }
    if (earlierError == GL_CONTEXT_LOST_KHR)
    {
      markContextLost("GL work before glReadPixels");
      return false;
    }
  }
  glPixelStorei(GL_PACK_ALIGNMENT, 1);
  glReadPixels(
      0,
      0,
      static_cast<GLsizei>(width),
      static_cast<GLsizei>(height),
      GL_RGBA,
      GL_UNSIGNED_BYTE,
      pixels);
  const GLenum readError = glGetError();
  if (readError != GL_NO_ERROR)
  {
    if (readError == GL_CONTEXT_LOST_KHR)
    {
      markContextLost("glReadPixels");
    }
    RiveLogE(TAG_RC, "Failed to read GL pixels. Error: 0x%04x", readError);
    return false;
  }

  auto rowBytes = static_cast<size_t>(width) * 4;
  std::vector<uint8_t> row(rowBytes);
  auto* data = pixels;
  for (uint32_t y = 0; y < height / 2; ++y)
  {
    auto* top = data + (static_cast<size_t>(y) * rowBytes);
    auto* bottom = data + (static_cast<size_t>(height - 1 - y) * rowBytes);
    std::memcpy(row.data(), top, rowBytes);
    std::memcpy(top, bottom, rowBytes);
    std::memcpy(bottom, row.data(), rowBytes);
  }
  return true;
}

} // namespace rive_android
