#pragma once

#include <EGL/egl.h>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <future>
#include <memory>
#include <string>

#include "helpers/rive_log.hpp"
#include "models/render_surface.hpp"
#include "rive/renderer/render_context.hpp"
#include "rive/renderer/render_target.hpp"
#if defined(RIVE_CANVAS) && defined(RIVE_ORE)
#include "rive/renderer/ore/ore_context.hpp"
#endif
#include "rive/renderer/rive_render_image.hpp"

#ifdef RIVE_VULKAN
#include "models/render_surface_vulkan.hpp"
#endif

struct ANativeWindow;

namespace rive_vkb
{
class VulkanDevice;
class VulkanFrameSyncCoordinator;
class VulkanInstance;
} // namespace rive_vkb

#ifdef RIVE_VULKAN
namespace rive
{
namespace gpu
{
class RenderContextVulkanImpl;
class VulkanContext;
} // namespace gpu
} // namespace rive
#endif

namespace rive_android
{

constexpr const char* TAG_RC = "RiveN/RenderContext";

/**
 * Result of startup, both in RenderContext initialization and CommandQueue
 * startup.
 */
struct StartupResult
{
  bool success;
  int32_t errorCode;
  std::string message;
};

/**
 * Abstract base class for native RenderContext implementations.
 * Contains the needed operations for:
 * - Initialization of resources
 * - Destruction of resources
 * - Beginning a frame (binding the context to a surface)
 * - Presenting a frame (swapping buffers)
 *
 * Also holds a pointer to the Rive RenderContext instance.
 *
 * ⚠️ This class has thread affinity. It must be initialized, used, and
 * destroyed on the thread with the backend rendering context (i.e. the command
 * server thread), though it may be created and deleted on a different thread.
 */
class RenderContext
{
public:
  virtual ~RenderContext() = default;

  /**
   * Initialize the RenderContext and its resources. Call on the render
   * thread.
   */
  virtual StartupResult initialize() = 0;

  /**
   * Starts best-effort compilation of common draw shaders on the owning
   * worker thread. Does not wait for background compilation to complete.
   */
  virtual void precompileShaders() = 0;

  /**
   * Destroy backend resources owned by this RenderContext.
   *
   * Must be called on the render thread. Implementations must tolerate being
   * called after failed or partial initialization, and must be idempotent.
   */
  virtual void destroy() = 0;

  /**
   * Whether the GPU device or context behind this RenderContext was lost.
   * Once true, it stays true.
   */
  bool isContextLost() const
  {
    return m_contextLossPhase.load(std::memory_order_acquire) !=
           ContextLossPhase::Ready;
  }

  /**
   * Record that the GPU device or context was lost, logging once. Called on
   * the command server thread when a backend call reports the loss.
   *
   * @param operation The frame operation that reported the loss.
   */
  void markContextLost(const char* operation)
  {
    auto expected = ContextLossPhase::Ready;
    if (m_contextLossPhase.compare_exchange_strong(
            expected,
            ContextLossPhase::Lost,
            std::memory_order_acq_rel))
    {
      RiveLogE(
          TAG_RC,
          "Render context lost during %s; skipping further draws",
          operation);
    }
  }

  /**
   * Returns true exactly once after the context was lost, so the loss is
   * reported to Kotlin once.
   */
  bool takeContextLostNotice()
  {
    auto expected = ContextLossPhase::Lost;
    return m_contextLossPhase.compare_exchange_strong(
        expected,
        ContextLossPhase::Reported,
        std::memory_order_acq_rel);
  }

  /**
   * Make a renderable Rive image from decoded image data.
   *
   * @param width The width of the image.
   * @param height The height of the image.
   * @param imageDataRGBA The decoded image data in RGBA format.
   * @return A renderable rive::RenderImage backed by the underlying
   *   renderer's texture type.
   */
  virtual rive::rcp<rive::RenderImage> createRenderImage(
      uint32_t width,
      uint32_t height,
      std::unique_ptr<const uint8_t[]> imageDataRGBA) = 0;

  /**
   * Create a render target for a backend-specific surface.
   *
   * Width and height are requested dimensions supplied by the runtime.
   * Backends may adjust or ignore them when the final drawable extent is
   * defined by prepared surface resources.
   *
   * @param surface Backend-specific surface pointer.
   * @param width Requested render target width in pixels.
   * @param height Requested render target height in pixels.
   * @return The created render target, or nullptr if the backend cannot
   * create a compatible target.
   */
  virtual rive::gpu::RenderTarget* createRenderTarget(
      RenderSurface* surface,
      uint32_t width,
      uint32_t height) = 0;

  // Frame rendering calls these in sequence:
  // beginFrame(), flush(), present().

  /**
   * Prepare a backend surface for drawing and return its concrete render
   * target.
   *
   * @param surface Backend-specific surface pointer.
   * @return The concrete render target for this frame, or nullptr if drawing
   * cannot proceed.
   */
  virtual rive::gpu::RenderTarget* beginFrame(RenderSurface* surface) = 0;
  /** Command buffer and frame numbers of the frame beginFrame() opened. */
  virtual rive::gpu::RenderContext::FlushResources frameFlushResources(
      RenderSurface* surface)
  {
    return {};
  }
#if defined(RIVE_CANVAS) && defined(RIVE_ORE)
  /**
   * What scripts see of the frame's render target, which they may draw
   * into under Rive's content. Zero width where the backend cannot wrap it.
   *
   * @param renderTarget The target beginFrame() returned.
   */
  virtual rive::ore::Context::TargetDesc oreTarget(
      rive::gpu::RenderTarget* renderTarget) const
  {
    return {};
  }
#endif
  /**
   * Flush backend-specific render commands to the surface's current target.
   *
   * @param surface Backend-specific surface pointer.
   * @return true if the frame was flushed.
   */
  virtual bool flush(RenderSurface* surface) = 0;
  /**
   * Present the frame by swapping buffers on the provided surface.
   *
   * @param surface Backend-specific surface pointer.
   * @return true if the frame was presented.
   */
  virtual bool present(RenderSurface* surface) = 0;

  /**
   * Read pixels from the current render target into an RGBA buffer.
   *
   * @param surface Backend-specific surface pointer.
   * @param width Width to read in pixels.
   * @param height Height to read in pixels.
   * @param pixels Destination RGBA buffer.
   * @return true if pixels were read into the destination buffer.
   */
  virtual bool readPixels(
      RenderSurface* surface,
      uint32_t width,
      uint32_t height,
      uint8_t* pixels) = 0;

  std::unique_ptr<rive::gpu::RenderContext> riveContext;

private:
  /** Whether the context is lost, and whether Kotlin was told. */
  enum class ContextLossPhase : uint8_t
  {
    Ready,
    Lost,
    Reported,
  };

  std::atomic<ContextLossPhase> m_contextLossPhase{ContextLossPhase::Ready};
};

/** Native RenderContext implementation for EGL/OpenGL ES. */
struct RenderContextGL : RenderContext
{
  RenderContextGL(EGLDisplay eglDisplay, EGLContext eglContext);
  ~RenderContextGL() override = default;

  StartupResult initialize() override;
  /** Starts common shader warmup on the owning worker thread. */
  void precompileShaders() override;
  void destroy() override;

  /**
   * Destroys a surface on the owning worker thread, first switching to the
   * background pbuffer if the surface is current for drawing or reading.
   * Keeps the EGL context current for subsequent GL resource cleanup. If the
   * switch fails, unbinds the context, destroys the surface anyway, and makes
   * the pbuffer current again if the context still works. If that also fails,
   * marks the context lost.
   * @param surface The window or capture pbuffer surface to destroy.
   * @return EGL_SUCCESS, or the EGL error from destruction.
   */
  EGLint destroySurface(EGLSurface surface);

  rive::rcp<rive::RenderImage> createRenderImage(
      uint32_t width,
      uint32_t height,
      std::unique_ptr<const uint8_t[]> imageDataRGBA) override;

  rive::gpu::RenderTarget* createRenderTarget(
      RenderSurface*,
      uint32_t width,
      uint32_t height) override;

  rive::gpu::RenderTarget* beginFrame(RenderSurface* surface) override;
  bool flush(RenderSurface* surface) override;
  bool present(RenderSurface* surface) override;

  bool readPixels(
      RenderSurface* surface,
      uint32_t width,
      uint32_t height,
      uint8_t* pixels) override;

  EGLDisplay eglDisplay;
  EGLContext eglContext;

private:
  /** A 1x1 PBuffer to bind to the context (some devices do not support
   * surface-less bindings).
   * We must have a valid binding for `MakeContext` to succeed. */
  EGLSurface pBuffer;
};

#ifdef RIVE_VULKAN

/** Native RenderContext implementation for Vulkan. */
struct RenderContextVulkan : RenderContext
{
  /**
   * @param enableDebugNames Whether optional Vulkan object names may be
   * assigned by the shared renderer.
   */
  explicit RenderContextVulkan(bool enableDebugNames);
  ~RenderContextVulkan() override;

  /**
   * Sets the directory that persists compiled pipelines across launches, so
   * later contexts skip most shader compilation. Empty disables it. PowerVR
   * GPUs don't use it.
   */
  static void SetPipelineCacheDir(std::string dir);

  StartupResult initialize() override;
  /**
   * Starts common shader warmup on the owning worker thread. Does nothing on
   * PowerVR GPUs.
   */
  void precompileShaders() override;
  void destroy() override;

  RenderSurfaceVulkan* createWindowSurface(
      ANativeWindow* nativeWindow,
      int width,
      int height);

  RenderSurfaceVulkan* createImageSurface(int width, int height);

  rive::rcp<rive::RenderImage> createRenderImage(
      uint32_t width,
      uint32_t height,
      std::unique_ptr<const uint8_t[]> imageDataRGBA) override;

  rive::gpu::RenderTarget* createRenderTarget(
      RenderSurface* nativeSurface,
      uint32_t width,
      uint32_t height) override;

  rive::gpu::RenderTarget* beginFrame(RenderSurface* nativeSurface) override;
  rive::gpu::RenderContext::FlushResources frameFlushResources(
      RenderSurface* nativeSurface) override;
#if defined(RIVE_CANVAS) && defined(RIVE_ORE)
  rive::ore::Context::TargetDesc oreTarget(
      rive::gpu::RenderTarget* renderTarget) const override;
#endif
  bool flush(RenderSurface* nativeSurface) override;
  bool present(RenderSurface* nativeSurface) override;

  bool readPixels(
      RenderSurface* nativeSurface,
      uint32_t width,
      uint32_t height,
      uint8_t* pixels) override;

private:
  [[nodiscard]] rive::gpu::RenderContextVulkanImpl* impl() const;
  [[nodiscard]] rive::gpu::VulkanContext* vk() const;
  bool ensureFrameSurface(RenderSurfaceVulkan* surface);
  bool ensureSwapchain(
      RenderSurfaceVulkan* surface,
      VulkanWindowSurface& window);
  bool ensureHeadlessFrameSynchronizer(
      RenderSurfaceVulkan* surface,
      VulkanImageSurface& image);
  bool pipelineCacheGrew() const;
  bool pipelineCacheSaveRunning() const;
  /**
   * Merges the pipeline cache into its file. Runs off the worker too, so it
   * must not log through RiveLog, which attaches the thread to the JVM and
   * aborts when the thread exits.
   */
  void savePipelineCache();

  std::unique_ptr<rive_vkb::VulkanInstance> m_instance;
  std::unique_ptr<rive_vkb::VulkanDevice> m_device;
  std::unique_ptr<rive_vkb::VulkanFrameSyncCoordinator> m_frameSyncCoordinator;
  const bool m_enableDebugNames;
  bool m_precompileShaders = false;
  // Some PowerVR drivers crash compiling pipelines that shader warmup builds,
  // and corrupt the pipeline cache when it's read during compilation, which
  // crashes them then or in a later launch. Until the renderer avoids both,
  // PowerVR GPUs skip warmup and the pipeline cache file.
  bool m_isPowerVR = false;
  std::string m_pipelineCachePath;
  size_t m_savedPipelineCacheSize = 0;
  std::chrono::steady_clock::time_point m_nextPipelineCacheSave;
  std::future<void> m_pipelineCacheSave;
};

#endif

} // namespace rive_android
