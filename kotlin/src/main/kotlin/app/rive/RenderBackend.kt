package app.rive

import android.os.Build
import app.rive.core.hasKnownVulkanDriverIssue

/** The preferred GPU rendering backend to use. */
enum class RenderBackend {
    /**
     * Prefer Vulkan rendering when the device and runtime support it.
     *
     * Vulkan is only considered on Android API 29 / Android 10 and newer. API level alone
     * does not guarantee a usable Vulkan driver, so worker creation may fall back to [OpenGL]
     * when Vulkan native initialization fails, unless restricted by known compatibility issues.
     */
    Vulkan,

    /** Prefer OpenGL ES unless restricted by known compatibility issues. */
    OpenGL,
}

/**
 * Resolves the backend that should be attempted first for the current platform.
 *
 * @param renderBackend Caller-requested backend preference.
 * @param sdkInt Android API level to evaluate. Defaults to the device API level.
 * @param disableVulkan Whether a known driver defect prohibits Vulkan.
 * @return [RenderBackend.Vulkan] only when Vulkan was requested, the API level can support it,
 *    and no known Vulkan driver issue applies; otherwise [RenderBackend.OpenGL].
 */
internal fun effectiveRenderBackend(
    renderBackend: RenderBackend,
    sdkInt: Int = Build.VERSION.SDK_INT,
    disableVulkan: Boolean = hasKnownVulkanDriverIssue(sdkInt = sdkInt),
): RenderBackend = if (
    renderBackend == RenderBackend.Vulkan &&
    sdkInt >= Build.VERSION_CODES.Q &&
    !disableVulkan
) {
    RenderBackend.Vulkan
} else {
    RenderBackend.OpenGL
}
