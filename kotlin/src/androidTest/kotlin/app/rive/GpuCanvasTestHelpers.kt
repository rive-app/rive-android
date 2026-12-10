package app.rive

import android.graphics.Bitmap
import android.graphics.Color
import app.rive.core.RiveWorker
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Asserts that `ore.riv` draws colored content into its GPU canvases.
 *
 * `ore.riv` renders colored meshes into three GPU canvases over a grey UI. Without a backing every
 * canvas stays black, so the frame has no saturated pixels.
 *
 * @param riveWorker The worker that owns [artboard] and [stateMachine].
 * @param artboard The default artboard of `ore.riv`.
 * @param stateMachine The state machine created from [artboard].
 */
internal fun assertOreRendersGpuCanvasContent(
    riveWorker: RiveWorker,
    artboard: Artboard,
    stateMachine: StateMachine,
) {
    SoftwareRenderBuffer(256, 256, riveWorker).use { buffer ->
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        try {
            // Canvases are sized and drawn by the script over its first frames.
            repeat(3) {
                stateMachine.advance(16.milliseconds)
                buffer.renderInto(bitmap, artboard, stateMachine)
            }
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val hsv = FloatArray(3)
            val saturated = pixels.count { pixel ->
                Color.colorToHSV(pixel, hsv)
                hsv[1] > 0.5f && hsv[2] > 0.3f
            }
            assertTrue(saturated > 0, "GPU canvases rendered no colored content")
        } finally {
            bitmap.recycle()
        }
    }
}
