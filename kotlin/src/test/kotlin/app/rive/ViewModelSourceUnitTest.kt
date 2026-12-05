package app.rive

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk

/**
 * Kotlin 2.2 and later compile a call such as `ViewModelSource.Named("vm").defaultInstance()` to a
 * static `-impl` method on the value class. These tests call those methods by name, the way such a
 * client links to them.
 */
class ViewModelSourceUnitTest : FunSpec({
    test("Named keeps the static helpers that Kotlin 2.2 clients call") {
        val source = ViewModelSource.Named("vm")
        val named = ViewModelSource.Named::class.java
        val string = String::class.java

        named.getMethod("blankInstance-impl", string).invoke(null, "vm") shouldBe
            ViewModelInstanceSource.Blank(source)
        named.getMethod("defaultInstance-impl", string).invoke(null, "vm") shouldBe
            ViewModelInstanceSource.Default(source)
        named.getMethod(
            "namedInstance-impl",
            string,
            string
        ).invoke(null, "vm", "instance") shouldBe
            ViewModelInstanceSource.Named(source, "instance")
    }

    test("DefaultForArtboard keeps the static helpers that Kotlin 2.2 clients call") {
        val artboard = mockk<Artboard>()
        val source = ViewModelSource.DefaultForArtboard(artboard)
        val defaultForArtboard = ViewModelSource.DefaultForArtboard::class.java
        val artboardClass = Artboard::class.java
        val string = String::class.java

        defaultForArtboard.getMethod("blankInstance-impl", artboardClass)
            .invoke(null, artboard) shouldBe ViewModelInstanceSource.Blank(source)
        defaultForArtboard.getMethod("defaultInstance-impl", artboardClass)
            .invoke(null, artboard) shouldBe ViewModelInstanceSource.Default(source)
        defaultForArtboard.getMethod("namedInstance-impl", artboardClass, string)
            .invoke(null, artboard, "instance") shouldBe
            ViewModelInstanceSource.Named(source, "instance")
    }
})
