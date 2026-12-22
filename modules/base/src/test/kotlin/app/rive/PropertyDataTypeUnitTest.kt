package app.rive

import app.rive.runtime.kotlin.core.ViewModel.PropertyDataType
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** `input` and `any` are converter markers, never reported for a view model property. */
private val SENTINEL_CPP_VALUES = setOf(99, 100)

/**
 * Guards [PropertyDataType] against drift from the C++ header, which JNI feeds into the non-null
 * `ViewModel.Property.type` via `fromInt`, so an unmirrored value fails property listing.
 *
 * Values, not names: `rive::DataType` is serialized into `.riv`, so upstream can only append,
 * never renumber. Mirroring the names would add a third copy of this list for no extra coverage.
 */
class PropertyDataTypeUnitTest : FunSpec({
    test("Mirrors every rive::DataType that can be reported for a property") {
        val header = findRuntimeHeader("include/rive/data_bind/data_values/data_type.hpp")
        val cppValues = parseCppEnum(header.readText(), enumName = "DataType").toMap()
            .filterValues { it !in SENTINEL_CPP_VALUES }
        val kotlinValues = PropertyDataType.entries.map { it.value }.toSet()

        withClue("PropertyDataType drifted from ${header.path}, which declares $cppValues") {
            kotlinValues shouldBe cppValues.values.toSet()
        }
    }

    test("Assigns a distinct value to every entry") {
        // fromInt is backed by associateBy, so a duplicated value silently shadows an entry.
        val values = PropertyDataType.entries.map { it.value }

        values.distinct() shouldBe values
        PropertyDataType.entries.forEach { dataType ->
            PropertyDataType.fromInt(dataType.value) shouldBe dataType
        }
    }
})
