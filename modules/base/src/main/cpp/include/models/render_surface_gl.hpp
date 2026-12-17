#pragma once

#include <EGL/egl.h>
#include <android/native_window.h>
#include <cstdint>

#include "models/render_surface.hpp"

namespace rive_android
{

/**
 * Native wrapper for an EGL surface and its lazy Rive render target.
 *
 * Capture pbuffers are supplied by Kotlin. Window surfaces acquire a native
 * window at construction and connect EGL on the rendering thread at first use.
 */
class RenderSurfaceGL : public RenderSurface
{
public:
  RenderSurfaceGL(
      EGLSurface surface,
      uint32_t requestedWidth,
      uint32_t requestedHeight);

  /** Takes ownership of the reference returned by ANativeWindow_fromSurface. */
  RenderSurfaceGL(
      ANativeWindow* window,
      EGLConfig config,
      uint32_t width,
      uint32_t height);
  ~RenderSurfaceGL() override;

  /** Connects a window on the worker that will swap its buffers. Retries on
   * failure. */
  EGLSurface getOrCreateEGLSurface(EGLDisplay display);

  /** @return The EGL handle, or EGL_NO_SURFACE before the first window draw. */
  EGLSurface eglSurface() const;

private:
  EGLSurface m_surface = EGL_NO_SURFACE;
  ANativeWindow* m_window = nullptr;
  EGLConfig m_config = nullptr;
};

} // namespace rive_android
