package app.rive

import android.content.res.Resources
import androidx.annotation.RawRes as RawResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.rive.core.ArtboardHandle
import app.rive.core.CheckableAutoCloseable
import app.rive.core.CloseOnce
import app.rive.core.DefaultViewModelInfo
import app.rive.core.FileHandle
import app.rive.core.RiveWorker
import app.rive.core.SuspendLazy
import app.rive.runtime.kotlin.core.File.Enum
import app.rive.runtime.kotlin.core.RiveRuntimeExtensions
import app.rive.runtime.kotlin.core.ViewModel.Property
import app.rive.runtime.kotlin.core.errors.RiveRuntimeExtensionException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val FILE_TAG = "Rive/File"

/**
 * A Rive file which contains one or more artboards, state machines, and view model instances.
 *
 * A Rive file is created from the Rive editor and is exported as a `.riv` file.
 *
 * Create an instance of this class using [rememberRiveFile] or [RiveFile.load]. When using
 * the latter, make sure to call [close] when you are done with the file to release its resources.
 * A manually-created file holds a reference to its [RiveWorker], so releasing the worker alone is
 * not enough to purge the file or worker memory while this file remains open.
 *
 * This object can be used to query the file for its contents, such as artboard names. It can then
 * be passed to [rememberArtboardResult] to create an [Artboard], and then to [Rive] for rendering.
 *
 * Queries are cached for performance.
 *
 * @param fileHandle The handle to the file on the command server.
 * @param riveWorker The Rive worker that owns and performs operations on this file.
 */
@Stable
class RiveFile internal constructor(val fileHandle: FileHandle, val riveWorker: RiveWorker) :
    CheckableAutoCloseable {
    private val closer = CloseOnce("$fileHandle") {
        RiveLog.d(FILE_TAG) { "Deleting $fileHandle" }
        riveWorker.deleteFile(fileHandle)

        riveWorker.release(FILE_TAG, "RiveFile closed")
    }

    /** Closes this file and schedules deletion on its Rive worker. */
    override fun close() = closer.close()

    /** Whether this file has been closed. */
    override val closed: Boolean
        get() = closer.closed

    /**
     * Ensures this file has not been closed.
     *
     * @throws RiveResourceClosedException If this file has already been closed.
     */
    @Throws(RiveResourceClosedException::class)
    internal fun checkOpen() = closer.checkOpen()

    companion object {
        /**
         * Loads a [RiveFile] from the given [source].
         *
         * ⚠️ The lifetime of the [RiveFile] is managed by the caller. Make sure to call [close]
         * when you are done with the file to release its resources. The returned file holds a
         * reference to [riveWorker], so closing it is required before the worker can fully release
         * memory associated with this file.
         *
         * This is the replacement for [fromSource]. Its temporary name avoids a source-incompatible
         * overload; it will be renamed to `fromSource` in 12.0 when the result-returning API is
         * removed.
         *
         * @param source The source of the Rive file.
         * @param riveWorker The Rive worker that owns the file.
         * @param deferDecoding Lazily decode eligible artboards, animations, and view model
         *    instances when first used instead of during loading. This can reduce initial loading
         *    time, especially for large files whose contents are only partly used, but may increase
         *    latency on first use. The file bytes are still read upfront, and the first artboard is
         *    decoded during loading. Defaults to false.
         * @return The loaded Rive file.
         * @throws RiveFileException If the file cannot be loaded by the Rive worker.
         * @throws RiveResourceClosedException If [riveWorker] has been disposed.
         * @throws Resources.NotFoundException If a raw resource source cannot be found.
         * @throws IOException If a raw resource source cannot be read.
         * @throws CancellationException If the coroutine is cancelled before loading completes.
         */
        @Throws(
            RiveFileException::class,
            RiveResourceClosedException::class,
            Resources.NotFoundException::class,
            IOException::class,
            CancellationException::class
        )
        suspend fun load(
            source: RiveFileSource,
            riveWorker: RiveWorker,
            deferDecoding: Boolean = false,
        ): RiveFile = load(source, riveWorker, deferDecoding, emptyList())

        /**
         * Loads a [RiveFile] whose scripts may call the named Rive Runtime Extensions.
         *
         * Same as [load] without grants, plus [runtimeExtensionGrants]: the names of runtime
         * extensions (e.g. `"rive.battery"`, registered first with
         * [RiveRuntimeExtensions.register]) this file's scripts may call. The grant lasts until the
         * file is closed.
         *
         * @param source The source of the Rive file.
         * @param riveWorker The Rive worker that owns the file.
         * @param deferDecoding Lazily decode eligible contents on first use. Defaults to false.
         * @param runtimeExtensionGrants Runtime extension names granted to this file.
         * @return The loaded Rive file.
         * @throws RiveRuntimeExtensionException If [runtimeExtensionGrants] is non-empty and this
         *    build does not include the AnimaScript (WASM) scripting VM.
         * @throws RiveFileException If the file cannot be loaded by the Rive worker.
         * @throws RiveResourceClosedException If [riveWorker] has been disposed.
         * @throws Resources.NotFoundException If a raw resource source cannot be found.
         * @throws IOException If a raw resource source cannot be read.
         * @throws CancellationException If the coroutine is cancelled before loading completes.
         */
        @Throws(
            RiveRuntimeExtensionException::class,
            RiveFileException::class,
            RiveResourceClosedException::class,
            Resources.NotFoundException::class,
            IOException::class,
            CancellationException::class
        )
        suspend fun load(
            source: RiveFileSource,
            riveWorker: RiveWorker,
            deferDecoding: Boolean = false,
            runtimeExtensionGrants: List<String>,
        ): RiveFile {
            RiveLog.d(FILE_TAG) { "Loading Rive file from source: $source" }
            riveWorker.acquire(FILE_TAG)
            val file = try {
                val fileBytes = when (source) {
                    is RiveFileSource.Bytes -> source.data

                    is RiveFileSource.RawRes -> {
                        // Use an I/O worker to load the raw resource bytes
                        withContext(Dispatchers.IO) {
                            source.resources.openRawResource(source.resId)
                                .use { it.readBytes() }
                        }
                    }
                }
                RiveLog.v(FILE_TAG) {
                    "Loaded Rive file bytes from source: $source; sending to Rive worker"
                }
                val fileHandle = if (runtimeExtensionGrants.isEmpty()) {
                    riveWorker.loadFile(fileBytes, deferDecoding)
                } else {
                    riveWorker.loadFile(fileBytes, deferDecoding, runtimeExtensionGrants)
                }

                RiveLog.d(FILE_TAG) { "Loaded Rive file from source: $source; $fileHandle" }
                RiveFile(fileHandle, riveWorker)
            } catch (ce: CancellationException) {
                // Thrown by withContext if the coroutine is cancelled
                RiveLog.d(FILE_TAG) { "Rive file loading was cancelled: $source" }
                riveWorker.release(FILE_TAG, "Cancellation")
                // Propagate the cancellation exception, needed by callers to handle cancellation correctly
                throw ce
            } catch (e: Exception) {
                RiveLog.e(FILE_TAG, e) { "Error loading Rive file with source: $source" }
                riveWorker.release(FILE_TAG, "Load error")
                throw e
            }
            // The file now owns its own reference; release the factory's temporary load reference.
            riveWorker.release(FILE_TAG, "Load success")
            return file
        }

        /**
         * Loads a [RiveFile] from the given [source].
         *
         * ⚠️ The lifetime of a successfully loaded file is managed by the caller. Make sure to
         * call [close] when you are done with it to release its resources.
         *
         * @param source The source of the Rive file.
         * @param riveWorker The Rive worker that owns the file.
         * @return A success containing the loaded file, or an error if loading fails. The loading
         *    state is not returned by this suspending function.
         * @throws CancellationException If the coroutine is cancelled before loading completes.
         * @deprecated Use [load]. This result-returning implementation will be removed in 12.0,
         *    when [load] will be renamed to `fromSource` and return the file directly.
         */
        @Throws(CancellationException::class)
        @Deprecated(
            "Use load. This result-returning implementation will be removed in 12.0, when load " +
                "will be renamed to fromSource and return the file directly."
        )
        suspend fun fromSource(source: RiveFileSource, riveWorker: RiveWorker): Result<RiveFile> =
            try {
                Result.Success(load(source, riveWorker))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.Error(e)
            }
    }

    init {
        // Every file owns a worker reference, including files created through this constructor.
        riveWorker.acquire(FILE_TAG)
    }

    /**
     * @return A list of all exported artboard names available on this file.
     * @throws RiveResourceClosedException If this file has been closed or its Rive worker has been
     *    disposed.
     * @throws RiveFileException If the file operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getArtboardNames(): List<String> {
        closer.checkOpen()
        return artboardNamesCache.await()
    }

    private val artboardNamesCache = SuspendLazy {
        riveWorker.getArtboardNames(fileHandle)
    }

    /**
     * @return Metadata for every file asset exported in this file. Each
     *    [RiveFileAsset.registrationKey] is the exact key used to register a replacement asset.
     * @throws RiveResourceClosedException If this file has been closed or its Rive worker has been
     *    disposed.
     * @throws RiveFileException If the file operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getFileAssets(): List<RiveFileAsset> {
        closer.checkOpen()
        return fileAssetsCache.await()
    }

    private val fileAssetsCache = SuspendLazy {
        riveWorker.getFileAssets(fileHandle)
    }

    /**
     * @return A list of all view model names available on this file.
     * @throws RiveResourceClosedException If this file has been closed or its Rive worker has been
     *    disposed.
     * @throws RiveFileException If the file operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelNames(): List<String> {
        closer.checkOpen()
        return viewModelNamesCache.await()
    }

    private val viewModelNamesCache = SuspendLazy {
        riveWorker.getViewModelNames(fileHandle)
    }

    /**
     * @param viewModel The name of the view model to get instance names for.
     * @return A list of all instance names available on the given view model.
     * @throws RiveResourceClosedException If this file has been closed or its Rive worker has been
     *    disposed.
     * @throws RiveViewModelInstanceException If the file operation fails or [viewModel] does not
     *    exist.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveViewModelInstanceException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelInstanceNames(viewModel: String): List<String> {
        closer.checkOpen()
        return synchronized(instanceNamesCache) {
            instanceNamesCache.getOrPut(viewModel) {
                SuspendLazy {
                    riveWorker.getViewModelInstanceNames(fileHandle, viewModel)
                }
            }
        }.await()
    }

    private val instanceNamesCache = mutableMapOf<String, SuspendLazy<List<String>>>()

    /**
     * @param viewModel The name of the view model to get properties for.
     * @return A list of all properties available on the given view model.
     * @throws RiveResourceClosedException If this file has been closed or its Rive worker has been
     *    disposed.
     * @throws RiveFileException If the file operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     * @see [Property]
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getViewModelProperties(viewModel: String): List<Property> {
        closer.checkOpen()
        return synchronized(propertiesCache) {
            propertiesCache.getOrPut(viewModel) {
                SuspendLazy {
                    riveWorker.getViewModelProperties(fileHandle, viewModel)
                }
            }
        }.await()
    }

    private val propertiesCache = mutableMapOf<String, SuspendLazy<List<Property>>>()

    /**
     * @return A list of all enums available on this file.
     * @throws RiveResourceClosedException If this file has been closed or its Rive worker has been
     *    disposed.
     * @throws RiveFileException If the file operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     * @see [Enum]
     */
    @Throws(
        RiveFileException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getEnums(): List<Enum> {
        closer.checkOpen()
        return enumsCache.await()
    }

    private val enumsCache = SuspendLazy {
        riveWorker.getEnums(fileHandle)
    }

    /**
     * The `OrNull` suffix is temporary. This method will be renamed to
     * `getDefaultViewModelInfo` in 12.0 when the throwing method is removed.
     *
     * @param artboard The artboard to query for default view model information.
     * @return The default view model info, or null if [artboard] has no default view model.
     * @throws RiveResourceClosedException If this file or [artboard] has been closed, or if the
     *    owning Rive worker has been disposed.
     * @throws RiveIncompatibleResourceException If [artboard] was created from another file.
     * @throws RiveArtboardException If the artboard operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     */
    @Throws(
        RiveIncompatibleResourceException::class,
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    suspend fun getDefaultViewModelInfoOrNull(artboard: Artboard): DefaultViewModelInfo? {
        closer.checkOpen()
        artboard.checkOpen()
        artboard.requireFromFile(this)
        return synchronized(defaultViewModelInfoCache) {
            defaultViewModelInfoCache.getOrPut(artboard.artboardHandle) {
                SuspendLazy {
                    riveWorker.getDefaultViewModelInfoOrNull(fileHandle, artboard.artboardHandle)
                }
            }
        }.await()
    }

    /**
     * @param artboard The artboard to query for default view model information.
     * @return A [DefaultViewModelInfo] containing the view model name and view model instance
     *    name.
     * @throws RiveResourceClosedException If this file or [artboard] has been closed, or if the
     *    owning Rive worker has been disposed.
     * @throws RiveIncompatibleResourceException If [artboard] was created from another file.
     * @throws RiveArtboardException If [artboard] has no default view model, or if the artboard
     *    operation fails.
     * @throws CancellationException If the coroutine is cancelled before the operation completes.
     * @deprecated Use [getDefaultViewModelInfoOrNull]. This throwing implementation will be
     *    removed in 12.0, when [getDefaultViewModelInfoOrNull] will be renamed to
     *    `getDefaultViewModelInfo` and return null for an artboard without a default view model.
     */
    @Throws(
        RiveIncompatibleResourceException::class,
        RiveArtboardException::class,
        RiveResourceClosedException::class,
        CancellationException::class
    )
    @Deprecated(
        "Use getDefaultViewModelInfoOrNull. This throwing implementation will be removed in " +
            "12.0, when getDefaultViewModelInfoOrNull will be renamed to getDefaultViewModelInfo " +
            "and return null for an artboard without a default view model."
    )
    suspend fun getDefaultViewModelInfo(artboard: Artboard): DefaultViewModelInfo =
        getDefaultViewModelInfoOrNull(artboard) ?: throw RiveWorker.noDefaultViewModelException()

    private val defaultViewModelInfoCache =
        mutableMapOf<ArtboardHandle, SuspendLazy<DefaultViewModelInfo?>>()
}

/**
 * The source for a [RiveFile].
 * - If you have loaded the Rive file yourself, use [RiveFileSource.Bytes].
 * - If the file is included as a raw resource in your Android project, use [RiveFileSource.RawRes].
 */
sealed interface RiveFileSource {
    @JvmInline
    value class Bytes(val data: ByteArray) : RiveFileSource

    data class RawRes(@param:RawResource val resId: Int, val resources: Resources) :
        RiveFileSource {
        companion object {
            /**
             * Convenience function for Compose contexts to create a [RawRes] instance.
             *
             * Uses the current Compose [LocalContext] to obtain [Resources], avoiding the need to
             * pass it manually.
             *
             * @param resId The resource ID of the raw Rive file.
             * @return A [RawRes] instance with the given resource ID and the current [Resources].
             */
            @Composable
            fun from(@RawResource resId: Int) = RawRes(resId, LocalContext.current.resources)
        }
    }
}

/**
 * Loads a [RiveFile] from the given [source].
 *
 * The lifetime of the [RiveFile] is managed by this composable. It will release the resources
 * allocated to the file, including its reference to [riveWorker], when it falls out of scope.
 *
 * Changing [deferDecoding] from `false` to `true` retains the current file or in-progress load.
 * Eager decoding has already started or finished and can't be cancelled, so we keep that work.
 * Changing it from `true` to `false` reloads the file with a full decode, unless we're already
 * retaining an eager load. Changing the source or worker starts a new load using the current option.
 *
 * Reloading also recreates dependent artboards, state machines, and view model instances. Their
 * runtime state is not preserved automatically.
 *
 * @param source The source of the Rive file, which can be a byte array or a raw resource ID.
 * @param riveWorker The Rive worker that owns the file.
 * @param deferDecoding Lazily decode eligible artboards, animations, and view model instances
 *    when first used instead of during loading. This can reduce initial loading time, especially
 *    for large files whose contents are only partly used, but may increase latency on first use.
 *    The file bytes are still read upfront, and the first artboard is decoded during loading.
 *    Defaults to false.
 * @return The [Result] of loading the Rive file, which can be either loading, error, or success
 *    with the [RiveFile]. Changing [source] or [riveWorker] synchronously returns loading while the
 *    replacement is created.
 */
@Composable
fun rememberRiveFile(
    source: RiveFileSource,
    riveWorker: RiveWorker,
    deferDecoding: Boolean = false,
): Result<RiveFile> = rememberRiveFile(source, riveWorker, deferDecoding, emptyList())

/**
 * Loads a [RiveFile] whose scripts may call the named Rive Runtime Extensions.
 *
 * Same as [rememberRiveFile] without grants, plus [runtimeExtensionGrants]: the names of host
 * extensions (e.g. `"rive.battery"`, registered first with [RiveRuntimeExtensions.register]) this
 * file's scripts may call. Changing the list reloads the file. Loading fails with a
 * [RiveRuntimeExtensionException] in the returned error when the list is non-empty and this build
 * does not include the AnimaScript (WASM) scripting VM.
 *
 * @param source The source of the Rive file, which can be a byte array or a raw resource ID.
 * @param riveWorker The Rive worker that owns the file.
 * @param deferDecoding Lazily decode eligible contents on first use. Defaults to false.
 * @param runtimeExtensionGrants Runtime extension names granted to this file.
 * @return The [Result] of loading the Rive file.
 */
@Composable
fun rememberRiveFile(
    source: RiveFileSource,
    riveWorker: RiveWorker,
    deferDecoding: Boolean = false,
    runtimeExtensionGrants: List<String>,
): Result<RiveFile> = key(source, riveWorker, runtimeExtensionGrants) {
    // Snapshot state keeps the eager choice across recompositions without leaking changes from
    // abandoned compositions. A source or worker change resets it through the enclosing key.
    var loadDeferred by remember { mutableStateOf(deferDecoding) }
    if (!deferDecoding) loadDeferred = false
    // Capture this load's policy so the coroutine doesn't read a later mutable-state value.
    val effectiveDeferDecoding = loadDeferred
    key(effectiveDeferDecoding) {
        produceState<Result<RiveFile>>(Result.Loading) {
            val file = try {
                RiveFile.load(source, riveWorker, effectiveDeferDecoding, runtimeExtensionGrants)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                value = Result.Error(e)
                return@produceState
            }

            value = Result.Success(file)
            awaitDispose { file.close() }
        }.value
    }
}
