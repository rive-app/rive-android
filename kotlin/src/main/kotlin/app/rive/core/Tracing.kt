package app.rive.core

import android.os.Build
import android.os.Trace
import androidx.annotation.RequiresApi

/**
 * Runs [block] inside an Android trace section.
 *
 * `try/finally` is required so [Trace.endSection] is always called, even when [block] throws.
 * Without this, begin/end calls can become unbalanced and later work appears in the wrong section.
 */
inline fun <T> traceSection(sectionName: String, block: () -> T): T {
    Trace.beginSection(sectionName)
    return try {
        block()
    } finally {
        Trace.endSection()
    }
}

/**
 * Traces [block] across suspension and closes the section on return, failure, or cancellation.
 *
 * @param sectionName The name displayed in the trace.
 * @param cookie Identifies this section among overlapping sections with the same [sectionName].
 * @param block The work to trace.
 * @return The result of [block].
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal inline fun <T> traceAsyncSection(sectionName: String, cookie: Int, block: () -> T): T {
    Trace.beginAsyncSection(sectionName, cookie)
    return try {
        block()
    } finally {
        Trace.endAsyncSection(sectionName, cookie)
    }
}
