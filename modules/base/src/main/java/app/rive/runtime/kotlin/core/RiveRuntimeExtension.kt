package app.rive.runtime.kotlin.core

/**
 * Standard contract implemented by native Rive Runtime Extensions on Android.
 *
 * Each extension provides the address of its immortal C `rive_ffi_extension_desc*` descriptor and
 * is registered in one call via [RiveRuntimeExtensions.register].
 */
interface RiveRuntimeExtension {
    /** Canonical extension name matching `@ffi("<name>")`. */
    val name: String

    /** Native pointer to the extension's `rive_ffi_extension_desc`. */
    fun nativeDescriptorPointer(): Long
}
