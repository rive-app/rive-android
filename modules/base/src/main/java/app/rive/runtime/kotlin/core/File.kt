package app.rive.runtime.kotlin.core

import androidx.annotation.OpenForTesting
import androidx.annotation.VisibleForTesting
import app.rive.runtime.kotlin.core.errors.ArtboardException
import app.rive.runtime.kotlin.core.errors.RiveException
import app.rive.runtime.kotlin.core.errors.RiveRuntimeExtensionException
import app.rive.runtime.kotlin.core.errors.ViewModelException
import java.util.concurrent.locks.ReentrantLock

/**
 * [File]s are created in the Rive editor.
 *
 * This object has a counterpart in C++, which implements much of its functionality. The base
 * class's [cppPointer] keeps track of this relationship.
 *
 * You can export .riv from the editor and use this class to load them. [File]s may contain multiple
 * artboards.
 *
 * If the given file cannot be loaded this will throw a [RiveException]. The Rive [File] format is
 * evolving, and while we attempt to keep backwards (and forwards) compatibility where possible,
 * there are times when this is not possible.
 *
 * The Rive editor will always export your file in the latest runtime format.
 *
 * ⚠️ Important: If you create a [File] yourself using this constructor, you are responsible for
 * calling [release] when you are done with it, otherwise it will leak memory.
 *
 * @param bytes The bytes of the .riv file.
 * @param rendererType The [RendererType] to use when rendering this file. This defaults to
 *    [Rive.defaultRendererType], which is [RendererType.Rive].
 * @param fileAssetLoader An optional [FileAssetLoader] to use when loading external assets (images,
 *    fonts, audio) referenced by this file. If it is not provided you will not be able to load
 *    external assets.
 * @param runtimeExtensionGrants Names of the Rive Runtime Extensions (e.g. `"rive.battery"`) this
 *    file's scripts may call. Extensions must be registered first with
 *    [RiveRuntimeExtensions.register]. The grant is released together with this file.
 * @throws RiveRuntimeExtensionException If [runtimeExtensionGrants] is non-empty and this build
 *    does not include the AnimaScript (WASM) scripting VM.
 */
@OpenForTesting
class File(
    bytes: ByteArray,
    val rendererType: RendererType,
    fileAssetLoader: FileAssetLoader?,
    runtimeExtensionGrants: List<String>,
) : NativeObject(NULL_POINTER) {
    /**
     * Loads a file without runtime extension grants.
     *
     * @param bytes The bytes of the .riv file.
     * @param rendererType The [RendererType] to use when rendering this file.
     * @param fileAssetLoader An optional [FileAssetLoader] for external assets.
     */
    constructor(
        bytes: ByteArray,
        rendererType: RendererType = Rive.defaultRendererType,
        fileAssetLoader: FileAssetLoader? = null,
    ) : this(bytes, rendererType, fileAssetLoader, emptyList())

    /**
     * Grant set from [RiveRuntimeExtensions.createGrantSet]; 0 when none. Released in [cppDelete].
     */
    private var runtimeExtensionGrantSet: Int = 0

    init {
        // Set the correct renderer type and make sure we make this a dependency.
        // In fact, when importing a file, the FileAssetLoader rcp is incremented and Kotlin
        // should do the same.
        fileAssetLoader?.let {
            it.setRendererType(rendererType)
            it.acquire()
            dependencies.add(it)
        }

        val grantSet = RiveRuntimeExtensions.createGrantSet(runtimeExtensionGrants)
        cppPointer = try {
            import(
                bytes,
                bytes.size,
                rendererType.value,
                fileAssetLoader?.cppPointer ?: NULL_POINTER,
                grantSet
            )
        } catch (e: Throwable) {
            RiveRuntimeExtensions.destroyGrantSet(grantSet)
            throw e
        }
        runtimeExtensionGrantSet = grantSet
        refs.incrementAndGet()
    }

    /**
     * Serializes access to native objects that belong to this file.
     *
     * The legacy runtime can touch a file's artboards, state machines, and view model instances
     * from both the main thread and the Rive worker thread. Wrappers created from this file use this
     * same lock so native mutations and frame advancement cannot overlap. Artboard factories hold
     * it while running script initialization and registering the child for release with this file.
     */
    internal val fileLock = ReentrantLock()

    /**
     * Public compatibility alias for [fileLock].
     *
     * Low-level integrations may use this lock to group custom native access, but must do so with
     * `synchronized(file.lock)`. Do not call [ReentrantLock.lock] or [ReentrantLock.unlock]
     * directly; those APIs do not coordinate with the monitor used by `synchronized`.
     */
    val lock: ReentrantLock
        get() = fileLock

    /** One [ViewModel] per native view model pointer, guarded by [fileLock]. */
    private val viewModels = mutableMapOf<Long, ViewModel>()

    private external fun import(
        bytes: ByteArray,
        length: Int,
        rendererType: Int,
        fileAssetLoaderPointer: Long,
        runtimeExtensionGrantSet: Int,
    ): Long

    private external fun cppArtboardByName(cppPointer: Long, name: String): Long

    @Suppress("ProtectedInFinal")
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    protected external fun cppArtboardByIndex(cppPointer: Long, index: Int): Long
    private external fun cppArtboardNameByIndex(cppPointer: Long, index: Int): String
    private external fun cppArtboardCount(cppPointer: Long): Int
    private external fun cppCreateBindableArtboardByName(cppPointer: Long, name: String): Long
    private external fun cppCreateDefaultBindableArtboard(cppPointer: Long): Long
    private external fun cppEnums(cppPointer: Long): List<Enum>
    private external fun cppViewModelCount(cppPointer: Long): Int
    private external fun cppViewModelByIndex(cppPointer: Long, viewModelIdx: Int): Long

    @Suppress("ProtectedInFinal")
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    protected external fun cppViewModelByName(cppPointer: Long, viewModelName: String): Long
    private external fun cppDefaultViewModelForArtboard(
        cppPointer: Long,
        artboardPointer: Long,
    ): Long

    private external fun cppDeleteFile(pointer: Long)

    override fun cppDelete(pointer: Long) {
        cppDeleteFile(pointer)
        // Scripts look grants up while they run, so release them only after the file is gone.
        RiveRuntimeExtensions.destroyGrantSet(runtimeExtensionGrantSet)
        runtimeExtensionGrantSet = 0
    }

    /**
     * Get the first (i.e. the default) artboard in the file.
     *
     * Each access creates a new artboard instance that stays alive until this [File] is released.
     * Reuse the returned [Artboard] instead of reading this repeatedly.
     */
    val firstArtboard: Artboard
        @Throws(RiveException::class)
        get() = artboard(0)

    /**
     * Get the artboard called [name] in the file.
     *
     * If multiple [Artboard]s have the same [name] it will return the first match.
     *
     * Each call creates a new artboard instance that stays alive until this [File] is released.
     * Reuse the returned [Artboard] instead of calling this repeatedly.
     */
    @Throws(RiveException::class)
    fun artboard(name: String): Artboard = synchronized(fileLock) {
        val artboardPointer = cppArtboardByName(cppPointer, name)
        if (artboardPointer == NULL_POINTER) {
            throw ArtboardException(
                "Artboard \"$name\" not found. " +
                    "Available Artboards: ${artboardNames.map { "\"$it\"" }}"
            )
        }

        Artboard(artboardPointer, fileLock, this).also { dependencies.add(it) }
    }

    /**
     * Get the artboard at a given [index] in the [File].
     *
     * This starts at 0.
     *
     * Each call creates a new artboard instance that stays alive until this [File] is released.
     * Reuse the returned [Artboard] instead of calling this repeatedly.
     */
    @Throws(RiveException::class)
    fun artboard(index: Int): Artboard = synchronized(fileLock) {
        val artboardPointer = cppArtboardByIndex(cppPointer, index)
        if (artboardPointer == NULL_POINTER) {
            throw ArtboardException("No Artboard found at index $index.")
        }
        Artboard(artboardPointer, fileLock, this).also { dependencies.add(it) }
    }

    /**
     * Create a [BindableArtboard] by name. This is can then be bound to a
     * [ViewModelArtboardProperty].
     *
     * ⚠️ Important: The bindable artboard can outlive this [File] instance, but in order to do so
     * it has an extra reference count. You need to call [BindableArtboard.release] when you are
     * done with it, otherwise it will leak memory.
     *
     * @param name The name of the artboard in the Rive file to create.
     * @param viewModelInstance The view model instance to apply to the artboard when bound.
     * @return A new [BindableArtboard] instance.
     * @throws ArtboardException If no artboard with the given name exists.
     */
    fun createBindableArtboardByName(
        name: String,
        viewModelInstance: ViewModelInstance? = null,
    ): BindableArtboard = synchronized(fileLock) {
        val artboardPointer = cppCreateBindableArtboardByName(cppPointer, name)
        if (artboardPointer == NULL_POINTER) {
            throw ArtboardException("No BindableArtboard found with name $name.")
        }
        BindableArtboard(artboardPointer, viewModelInstance).also { dependencies.add(it) }
    }

    /**
     * Create the default [BindableArtboard], as marked in the Rive file. This is can then be bound
     * to a [ViewModelArtboardProperty].
     *
     * ⚠️ Important: The bindable artboard can outlive this [File] instance, but in order to do so
     * it has an extra reference count. You need to call [BindableArtboard.release] when you are
     * done with it, otherwise it will leak memory.
     *
     * @param viewModelInstance The view model instance to apply to the artboard when bound.
     * @return A new [BindableArtboard] instance.
     * @throws ArtboardException If no default artboard exists.
     */
    fun createDefaultBindableArtboard(
        viewModelInstance: ViewModelInstance? = null,
    ): BindableArtboard = synchronized(fileLock) {
        val artboardPointer = cppCreateDefaultBindableArtboard(cppPointer)
        if (artboardPointer == NULL_POINTER) {
            throw ArtboardException("No default BindableArtboard.")
        }
        BindableArtboard(artboardPointer, viewModelInstance).also { dependencies.add(it) }
    }

    /** Get the number of artboards in the file. Useful for index-based iteration. */
    val artboardCount: Int
        get() = cppArtboardCount(cppPointer)

    /** Get the names of the artboards in the file. */
    val artboardNames: List<String>
        get() = (0 until artboardCount).map {
            val name = cppArtboardNameByIndex(cppPointer, it)
            name
        }

    /** The available [enums][Enum] in the file. */
    val enums: List<Enum>
        get() = cppEnums(cppPointer)

    /** The number of [ViewModel]s in the file. Useful for index-based iteration. */
    val viewModelCount: Int
        get() = cppViewModelCount(cppPointer)

    /**
     * Get the [ViewModel] definition from the file.
     *
     * This [File] owns the returned [ViewModel] and releases it when the file is released. Every
     * lookup of a view model returns the same object, so don't call [ViewModel.release] on it
     * unless you called [ViewModel.acquire] first.
     *
     * @param viewModelIdx The Rive file 0-based index of the ViewModel.
     * @return The [ViewModel] definition.
     * @throws ViewModelException If the ViewModel is not found.
     */
    fun getViewModelByIndex(viewModelIdx: Int): ViewModel = synchronized(fileLock) {
        val vmPointer = cppViewModelByIndex(cppPointer, viewModelIdx)
        if (vmPointer == NULL_POINTER) {
            throw ViewModelException("No ViewModel found at index $viewModelIdx.")
        }
        viewModel(vmPointer)
    }

    /**
     * Get the [ViewModel] definition from the file.
     *
     * This [File] owns the returned [ViewModel] and releases it when the file is released. Every
     * lookup of a view model returns the same object, so don't call [ViewModel.release] on it
     * unless you called [ViewModel.acquire] first.
     *
     * @param viewModelName The Rive file name of the ViewModel.
     * @return The [ViewModel] definition.
     * @throws ViewModelException If the ViewModel is not found.
     */
    fun getViewModelByName(viewModelName: String): ViewModel = synchronized(fileLock) {
        val vmPointer = cppViewModelByName(cppPointer, viewModelName)
        if (vmPointer == NULL_POINTER) {
            throw ViewModelException("No ViewModel found with name $viewModelName.")
        }
        viewModel(vmPointer)
    }

    /**
     * Get the default [ViewModel] for an [Artboard]. Usually this will be the ViewModel intended
     * for use with this artboard.
     *
     * This [File] owns the returned [ViewModel] and releases it when the file is released. Every
     * lookup of a view model returns the same object, so don't call [ViewModel.release] on it
     * unless you called [ViewModel.acquire] first.
     *
     * @param artboard The artboard to get the default ViewModel for.
     * @return The default ViewModel for the artboard.
     * @throws ViewModelException If the default ViewModel is not found.
     */
    fun defaultViewModelForArtboard(artboard: Artboard): ViewModel = synchronized(fileLock) {
        val vmPointer = cppDefaultViewModelForArtboard(cppPointer, artboard.cppPointer)
        if (vmPointer == NULL_POINTER) {
            throw ViewModelException("No default ViewModel found for artboard ${artboard.name}.")
        }
        viewModel(vmPointer)
    }

    /**
     * Returns the [ViewModel] this file tracks for [pointer], creating it on the first lookup.
     *
     * The native file returns the same pointer for a view model on every lookup and keeps it until
     * the file is destroyed, so the pointer identifies the view model. The file holds the
     * [ViewModel]'s initial reference and releases it on disposal. Call while holding [fileLock].
     */
    private fun viewModel(pointer: Long): ViewModel =
        viewModels.getOrPut(pointer) { ViewModel(pointer, fileLock).also { dependencies.add(it) } }

    /**
     * Releases this File's reference to [artboard], an instance it created, and stops tracking it.
     * The artboard is disposed if nothing else holds a reference to it.
     */
    internal fun releaseArtboard(artboard: Artboard) = synchronized(fileLock) {
        if (dependencies.remove(artboard)) {
            artboard.release()
        }
    }

    override fun release(): Int {
        // `super.release()` is already @Synchronized, but wrap this in the file lock.
        synchronized(fileLock) { return super.release() }
    }

    /** The name and values of an enum, whether system or user defined. */
    data class Enum(val name: String, val values: List<String>)
}
