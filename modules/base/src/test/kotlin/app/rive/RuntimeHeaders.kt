package app.rive

import java.io.File

/** Mirrors the runtime location branch in `modules/base/src/main/cpp/CMakeLists.txt`. */
private val RUNTIME_ROOTS = listOf("packages/runtime", "submodules/rive-runtime")

/**
 * Finds a file of the C++ runtime, such as `include/rive/pointer_button.hpp`. Gradle's working
 * directory for unit tests is not contractual, so this searches every directory above it.
 */
internal fun findRuntimeHeader(path: String): File {
    var directory: File? = File(".").absoluteFile
    while (directory != null) {
        RUNTIME_ROOTS.forEach { root ->
            val candidate = File(directory, "$root/$path")
            if (candidate.isFile) return candidate
        }
        directory = directory.parentFile
    }
    error("Could not find $path under any of $RUNTIME_ROOTS above ${File(".").absolutePath}")
}

/**
 * Reads the C++ `enum class` [enumName] in [header] as name to value pairs, in declaration order.
 * Fails on an entry it cannot read.
 */
internal fun parseCppEnum(header: String, enumName: String): List<Pair<String, Int>> {
    val withoutComments = header.replace(Regex("""//[^\r\n]*|/\*[\s\S]*?\*/"""), "")
    val body = Regex("""enum\s+class\s+$enumName\b[^{]*\{([^}]*)}""")
        .find(withoutComments)?.groupValues?.get(1)
        ?: error("Could not find enum class $enumName")
    val entryPattern = Regex("""(\w+)\s*=\s*(\d+)""")

    return body.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { entry ->
            val match = entryPattern.matchEntire(entry)
                ?: error("Unsupported $enumName entry: $entry")
            match.groupValues[1] to match.groupValues[2].toInt()
        }
}
