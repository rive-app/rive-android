package app.rive

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

class HeldPointerButtonsTest : FunSpec({
    test("a press of only primary doesn't keep its list") {
        val heldButtons = HeldPointerButtons()
        // This list equals PRIMARY_ONLY but isn't it, so the release returns the shared list only
        // when the press didn't keep this list.
        heldButtons.press(1, listOf(RivePointerButton.Primary))

        heldButtons.release(1) shouldBeSameInstanceAs RivePointerButton.PRIMARY_ONLY
    }

    test("a later press replaces the pointer's buttons") {
        val heldButtons = HeldPointerButtons()
        heldButtons.press(1, listOf(RivePointerButton.Secondary))
        heldButtons.press(1, listOf(RivePointerButton.Middle))
        heldButtons.press(2, listOf(RivePointerButton.Secondary))
        heldButtons.press(2, RivePointerButton.PRIMARY_ONLY)

        heldButtons.release(1) shouldBe listOf(RivePointerButton.Middle)
        heldButtons.release(2) shouldBe RivePointerButton.PRIMARY_ONLY
    }

    test("an undelivered press releases only its primary button") {
        listOf(
            listOf(RivePointerButton.Secondary) to emptyList<RivePointerButton>(),
            listOf(RivePointerButton.Middle) to emptyList(),
            listOf(RivePointerButton.Primary, RivePointerButton.Secondary) to
                listOf(RivePointerButton.Primary),
            RivePointerButton.PRIMARY_ONLY to listOf(RivePointerButton.Primary),
        ).forAll { (buttons, releasedButtons) ->
            val heldButtons = HeldPointerButtons()
            // The undelivered press replaces the buttons of an earlier right press.
            heldButtons.press(1, listOf(RivePointerButton.Secondary))
            heldButtons.pressUndelivered(1, buttons)

            withClue("press of $buttons") { heldButtons.release(1) shouldBe releasedButtons }
        }
    }

    test("a release returns the buttons of the pointer's press once") {
        val heldButtons = HeldPointerButtons()
        heldButtons.press(1, listOf(RivePointerButton.Primary, RivePointerButton.Secondary))
        heldButtons.press(2, emptyList())

        heldButtons.release(1) shouldBe
            listOf(RivePointerButton.Primary, RivePointerButton.Secondary)
        heldButtons.release(2).shouldBeEmpty()
        heldButtons.release(1) shouldBe RivePointerButton.PRIMARY_ONLY
    }

    test("forgetAll removes every pointer's buttons") {
        val heldButtons = HeldPointerButtons()
        heldButtons.press(1, listOf(RivePointerButton.Secondary))
        heldButtons.press(2, listOf(RivePointerButton.Middle))
        heldButtons.forgetAll()

        heldButtons.release(1) shouldBe RivePointerButton.PRIMARY_ONLY
        heldButtons.release(2) shouldBe RivePointerButton.PRIMARY_ONLY
    }
})
