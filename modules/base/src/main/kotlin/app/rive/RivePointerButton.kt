package app.rive

import android.view.MotionEvent
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import app.rive.core.RiveWorker

/**
 * The mouse button of a pointer press or release. State machine listeners can respond to a
 * specific button.
 *
 * [Rive] and [RiveCanvasSession] map the [MotionEvent.BUTTON_PRIMARY],
 * [MotionEvent.BUTTON_SECONDARY], and [MotionEvent.BUTTON_TERTIARY] buttons of a mouse or touchpad
 * to [Primary], [Secondary], and [Middle], with one press for each button held. Touchscreen,
 * stylus, and eraser presses are always [Primary]. Custom integrations can follow the same mapping
 * when they call [RiveWorker.pointerDown] and [RiveWorker.pointerUp].
 */
enum class RivePointerButton(internal val nativeMapping: Int) {
    /** The left mouse button, or any touchscreen, stylus, or eraser press. */
    Primary(0),

    /** The right mouse button. */
    Secondary(1),

    /** The middle mouse button. */
    Middle(2),
    ;

    internal companion object {
        /**
         * The buttons of a press of only [Primary]. It's shared, so touch input doesn't allocate
         * lists.
         */
        val PRIMARY_ONLY: List<RivePointerButton> = listOf(Primary)

        /**
         * Returns the buttons pressed by an Android [MotionEvent], in declaration order.
         * Returns [PRIMARY_ONLY] when no button other than [Primary] maps.
         *
         * @param toolType The [MotionEvent.getToolType] of the pointer.
         * @param buttonState The [MotionEvent.getButtonState] of the event.
         */
        fun fromMotionEvent(toolType: Int, buttonState: Int): List<RivePointerButton> {
            if (toolType == MotionEvent.TOOL_TYPE_STYLUS ||
                toolType == MotionEvent.TOOL_TYPE_ERASER
            ) {
                return PRIMARY_ONLY
            }
            return pressed(
                primary = buttonState and MotionEvent.BUTTON_PRIMARY != 0,
                secondary = buttonState and MotionEvent.BUTTON_SECONDARY != 0,
                tertiary = buttonState and MotionEvent.BUTTON_TERTIARY != 0,
            )
        }

        /**
         * Returns the buttons pressed by a Compose pointer event, in declaration order.
         * Returns [PRIMARY_ONLY] when no button other than [Primary] maps.
         *
         * @param type The [PointerType] of the pointer.
         * @param buttons The [PointerButtons] of the event.
         */
        fun fromCompose(type: PointerType, buttons: PointerButtons): List<RivePointerButton> {
            // Compose folds the stylus barrel buttons into these flags, so check the type first.
            if (type == PointerType.Stylus || type == PointerType.Eraser) {
                return PRIMARY_ONLY
            }
            return pressed(
                primary = buttons.isPrimaryPressed,
                secondary = buttons.isSecondaryPressed,
                tertiary = buttons.isTertiaryPressed,
            )
        }

        private fun pressed(
            primary: Boolean,
            secondary: Boolean,
            tertiary: Boolean,
        ): List<RivePointerButton> {
            // A touch maps no button, and a left click maps only Primary.
            if (!secondary && !tertiary) return PRIMARY_ONLY
            return listOfNotNull(
                Primary.takeIf { primary },
                Secondary.takeIf { secondary },
                Middle.takeIf { tertiary },
            )
        }
    }
}
