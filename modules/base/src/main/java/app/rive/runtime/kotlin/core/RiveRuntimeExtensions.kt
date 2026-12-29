package app.rive.runtime.kotlin.core

import app.rive.runtime.kotlin.core.errors.RiveRuntimeExtensionException

/**
 * Registration entry point for Rive Runtime Extensions (AnimaScript FFI modules) on Android.
 *
 * Call [Rive.init] first (it loads `librive-android`), then register every extension before any
 * script VM starts, i.e. before loading `.riv` files:
 *
 * ```kotlin
 * Rive.init(applicationContext)
 * RiveBatteryExtension.register(applicationContext) // calls RiveRuntimeExtensions.register(...)
 * ```
 *
 * Registration only makes an extension available. Each file opts in by name when it is loaded,
 * through `runtimeExtensionGrants`:
 * - [File] (legacy): `File(bytes, rendererType, fileAssetLoader, listOf("rive.battery"))`
 * - `RiveFile.load`, `rememberRiveFile` and `CommandQueue.loadFile`:
 *   `runtimeExtensionGrants = listOf("rive.battery")`
 *
 * The grant lasts as long as the file and is released with it.
 *
 * Runtime extensions require the AnimaScript (WASM) scripting VM. Builds of rive-android without it
 * (currently every published build) throw [RiveRuntimeExtensionException] from [register] and from
 * file loads that pass a non-empty `runtimeExtensionGrants`.
 */
object RiveRuntimeExtensions {
    /** Message used whenever this build lacks the AnimaScript (WASM) scripting VM. */
    internal const val UNAVAILABLE_MESSAGE =
        "Rive Runtime Extensions require the AnimaScript (WASM) scripting VM, which this " +
            "rive-android build does not include"

    // RIVE_FFI_OK in rive/wasm/ffi_abi.h.
    private const val STATUS_OK = 0

    private external fun cppIsAvailable(): Boolean
    private external fun cppRegister(descriptorPointer: Long): Int
    private external fun cppStatusMessage(status: Int): String
    private external fun cppCreateGrantSet(names: Array<String>): Int
    private external fun cppDestroyGrantSet(grantSetId: Int)

    /**
     * Whether this rive-android build includes the AnimaScript (WASM) scripting VM that host
     * extensions run on.
     *
     * @throws RiveRuntimeExtensionException If `librive-android` is not loaded yet ([Rive.init] has
     *    not run).
     */
    val isAvailable: Boolean
        @Throws(RiveRuntimeExtensionException::class)
        get() = native { cppIsAvailable() }

    /**
     * Registers a Rive Runtime Extension with the runtime. Must run after [Rive.init] and before
     * any script VM starts.
     *
     * @param extension The extension to register.
     * @throws RiveRuntimeExtensionException If this build lacks the AnimaScript (WASM) scripting
     *    VM, `librive-android` is not loaded, the descriptor is invalid or built for another ABI
     *    version, the extension is already registered, or registration has closed.
     */
    @Throws(RiveRuntimeExtensionException::class)
    fun register(extension: RiveRuntimeExtension) {
        val label = "\"${extension.name}\""
        val status = native { cppRegister(extension.nativeDescriptorPointer()) }
        if (status == STATUS_OK) return
        // The runtime's own description (rive_ffi_status_message): unavailable
        // without the AnimaScript VM, closed, ABI mismatch, invalid descriptor,
        // duplicate name, or already registered.
        val reason = native { cppStatusMessage(status) }
        throw RiveRuntimeExtensionException("Cannot register runtime extension $label: $reason")
    }

    /**
     * Creates the grant set for a file load. Returns 0 (no grants) for an empty list.
     *
     * The caller owns the returned id and must [destroyGrantSet] it once the file is deleted.
     *
     * @throws RiveRuntimeExtensionException If [names] is non-empty and this build lacks the
     *    AnimaScript (WASM) scripting VM, or `librive-android` is not loaded.
     */
    @Throws(RiveRuntimeExtensionException::class)
    internal fun createGrantSet(names: List<String>): Int {
        if (names.isEmpty()) return 0
        return native {
            if (!cppIsAvailable()) {
                throw RiveRuntimeExtensionException(
                    "Cannot grant runtime extensions $names to a file: $UNAVAILABLE_MESSAGE"
                )
            }
            cppCreateGrantSet(names.toTypedArray())
        }
    }

    /** Releases a grant set from [createGrantSet]. No-op for 0. */
    internal fun destroyGrantSet(grantSetId: Int) {
        if (grantSetId != 0) cppDestroyGrantSet(grantSetId)
    }

    private inline fun <T> native(block: () -> T): T = try {
        block()
    } catch (e: UnsatisfiedLinkError) {
        throw RiveRuntimeExtensionException(
            "librive-android is not loaded; call Rive.init(context) before using Rive Host " +
                "Extensions (${e.message})"
        )
    }
}
