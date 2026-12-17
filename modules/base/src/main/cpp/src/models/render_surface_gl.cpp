#include "models/render_surface_gl.hpp"

namespace rive_android
{

RenderSurfaceGL::RenderSurfaceGL(
    EGLSurface surface,
    uint32_t requestedWidth,
    uint32_t requestedHeight)
    : RenderSurface(requestedWidth, requestedHeight)
    , m_surface(surface)
{}

RenderSurfaceGL::RenderSurfaceGL(
    ANativeWindow* window,
    EGLConfig config,
    uint32_t width,
    uint32_t height)
    : RenderSurface(width, height)
    , m_window(window)
    , m_config(config)
{}

RenderSurfaceGL::~RenderSurfaceGL()
{
  if (m_window != nullptr)
  {
    ANativeWindow_release(m_window);
  }
}

EGLSurface RenderSurfaceGL::getOrCreateEGLSurface(EGLDisplay display)
{
  if (m_surface == EGL_NO_SURFACE && m_window != nullptr)
  {
    // Cross-thread window creation on Android's emulator can publish a
    // transparent first buffer even though eglSwapBuffers succeeds.
    m_surface = eglCreateWindowSurface(display, m_config, m_window, nullptr);
  }
  return m_surface;
}

EGLSurface RenderSurfaceGL::eglSurface() const { return m_surface; }

} // namespace rive_android
