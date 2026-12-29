package app.rive.runtime.kotlin.core.errors

/**
 * Thrown when a Rive Runtime Extension cannot be registered or granted to a file.
 *
 * The message carries the reason, for example that this rive-android build does not include the
 * AnimaScript (WASM) scripting VM, that registration has closed because a script VM already
 * started, or that the extension's ABI version does not match the runtime.
 *
 * @param message A description of the issue.
 */
class RiveRuntimeExtensionException(message: String) : RiveException(message)
