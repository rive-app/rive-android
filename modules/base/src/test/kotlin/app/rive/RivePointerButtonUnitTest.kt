package app.rive

import android.view.MotionEvent
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

class RivePointerButtonUnitTest : FunSpec({
    test("Mirrors rive::PointerButton by name and value") {
        val header = findRuntimeHeader("include/rive/pointer_button.hpp")
        val cppPairs = parseCppEnum(header.readText(), enumName = "PointerButton")
        val kotlinPairs = RivePointerButton.entries.map { it.name.lowercase() to it.nativeMapping }

        kotlinPairs shouldBe cppPairs
    }

    test("Header parser fails on an entry it cannot read") {
        shouldThrow<IllegalStateException> {
            parseCppEnum(
                header = "enum class PointerButton : int { primary = 0, secondary, };",
                enumName = "PointerButton",
            )
        }.message shouldBe "Unsupported PointerButton entry: secondary"
    }

    test("fromMotionEvent maps tool type and button state") {
        listOf(
            (MotionEvent.TOOL_TYPE_MOUSE to MotionEvent.BUTTON_PRIMARY) to
                listOf(RivePointerButton.Primary),
            (MotionEvent.TOOL_TYPE_MOUSE to MotionEvent.BUTTON_SECONDARY) to
                listOf(RivePointerButton.Secondary),
            (MotionEvent.TOOL_TYPE_MOUSE to MotionEvent.BUTTON_TERTIARY) to
                listOf(RivePointerButton.Middle),
            (
                MotionEvent.TOOL_TYPE_MOUSE to
                    (MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY)
                ) to listOf(RivePointerButton.Primary, RivePointerButton.Secondary),
            (
                MotionEvent.TOOL_TYPE_MOUSE to
                    (MotionEvent.BUTTON_BACK or MotionEvent.BUTTON_PRIMARY)
                ) to listOf(RivePointerButton.Primary),
            // Touchpad right click.
            (MotionEvent.TOOL_TYPE_FINGER to MotionEvent.BUTTON_SECONDARY) to
                listOf(RivePointerButton.Secondary),
            (MotionEvent.TOOL_TYPE_FINGER to 0) to listOf(RivePointerButton.Primary),
            (MotionEvent.TOOL_TYPE_STYLUS to MotionEvent.BUTTON_STYLUS_PRIMARY) to
                listOf(RivePointerButton.Primary),
            (MotionEvent.TOOL_TYPE_STYLUS to MotionEvent.BUTTON_SECONDARY) to
                listOf(RivePointerButton.Primary),
            (MotionEvent.TOOL_TYPE_ERASER to 0) to listOf(RivePointerButton.Primary),
        ).forAll { (input, expected) ->
            withClue("tool type ${input.first}, button state ${input.second}") {
                RivePointerButton.fromMotionEvent(input.first, input.second) shouldBe expected
            }
        }
    }

    test("fromCompose maps pointer type and buttons") {
        listOf(
            (PointerType.Mouse to MotionEvent.BUTTON_SECONDARY) to
                listOf(RivePointerButton.Secondary),
            (PointerType.Mouse to MotionEvent.BUTTON_TERTIARY) to
                listOf(RivePointerButton.Middle),
            (PointerType.Touch to MotionEvent.BUTTON_SECONDARY) to
                listOf(RivePointerButton.Secondary),
            (PointerType.Touch to 0) to listOf(RivePointerButton.Primary),
            (PointerType.Stylus to MotionEvent.BUTTON_STYLUS_SECONDARY) to
                listOf(RivePointerButton.Primary),
            (PointerType.Eraser to 0) to listOf(RivePointerButton.Primary),
        ).forAll { (input, expected) ->
            withClue("pointer type ${input.first}, buttons ${input.second}") {
                RivePointerButton.fromCompose(input.first, PointerButtons(input.second)) shouldBe
                    expected
            }
        }
    }

    test("Presses of only primary return the shared list") {
        listOf(
            "finger" to RivePointerButton.fromMotionEvent(MotionEvent.TOOL_TYPE_FINGER, 0),
            "left click" to RivePointerButton.fromMotionEvent(
                MotionEvent.TOOL_TYPE_MOUSE,
                MotionEvent.BUTTON_PRIMARY,
            ),
            "stylus" to RivePointerButton.fromMotionEvent(
                MotionEvent.TOOL_TYPE_STYLUS,
                MotionEvent.BUTTON_SECONDARY,
            ),
            "Compose touch" to RivePointerButton.fromCompose(PointerType.Touch, PointerButtons(0)),
            "Compose stylus" to RivePointerButton.fromCompose(
                PointerType.Stylus,
                PointerButtons(MotionEvent.BUTTON_SECONDARY),
            ),
        ).forAll { (case, buttons) ->
            withClue(case) { buttons shouldBeSameInstanceAs RivePointerButton.PRIMARY_ONLY }
        }
    }
})
