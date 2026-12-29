package app.rive.core

import app.rive.RiveInitializationException

/**
 * Abstraction of calls to the native command queue.
 *
 * Allows for mocking in tests.
 */
interface CommandQueueBridge {
    @Throws(RiveInitializationException::class)
    fun cppConstructor(renderContextPointer: Long): Long
    fun cppDelete(pointer: Long)
    fun cppCreateListeners(pointer: Long, receiver: CommandQueue): Listeners

    fun cppPollMessages(pointer: Long)

    /** Enables worker-owned notification after the receiver is fully initialized. */
    fun cppStartMessageDelivery(pointer: Long, receiver: CommandQueue)
    fun cppSetTracingEnabled(pointer: Long, enabled: Boolean)
    fun cppSetDeferredEnabled(pointer: Long, enabled: Boolean)

    /** Queues shader warmup on the worker identified by [pointer], without awaiting completion. */
    fun cppPrecompileShaders(pointer: Long)
    fun isCurrentThreadCommandServer(pointer: Long): Boolean

    /**
     * Queues a native file import with its decoding policy fixed at submission.
     *
     * @param pointer The native command queue address.
     * @param requestID The request identifier used for the eventual load response.
     * @param bytes The exported file bytes to copy into the queue.
     * @param deferDecoding Whether eligible contents decode on first use instead of at import.
     * @return The provisional file handle, whose success is confirmed asynchronously.
     */
    fun cppLoadFile(pointer: Long, requestID: Long, bytes: ByteArray, deferDecoding: Boolean): Long

    /**
     * Like [cppLoadFile], granting the file's scripts the runtime extensions in [grantSetId].
     *
     * @param grantSetId A Rive Runtime Extension grant set the caller keeps alive until the file is
     *    deleted, then releases with [cppReleaseRuntimeExtensionGrants].
     */
    fun cppLoadFileWithRuntimeExtensionGrants(
        pointer: Long,
        requestID: Long,
        bytes: ByteArray,
        deferDecoding: Boolean,
        grantSetId: Int,
    ): Long

    fun cppDeleteFile(pointer: Long, requestID: Long, fileHandle: Long)

    /** Releases a runtime extension grant set on the command server, after earlier commands. */
    fun cppReleaseRuntimeExtensionGrants(pointer: Long, grantSetId: Int)

    fun cppGetArtboardNames(pointer: Long, requestID: Long, fileHandle: Long)

    fun cppGetFileAssets(pointer: Long, requestID: Long, fileHandle: Long)

    fun cppGetStateMachineNames(pointer: Long, requestID: Long, artboardHandle: Long)

    /** Requests the current dimensions of [artboardHandle] on [pointer] under [requestID]. */
    fun cppGetArtboardSize(pointer: Long, requestID: Long, artboardHandle: Long)

    fun cppGetArtboardVolume(pointer: Long, requestID: Long, artboardHandle: Long)

    fun cppGetDefaultViewModelInfo(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
    )

    fun cppGetViewModelNames(pointer: Long, requestID: Long, fileHandle: Long)

    fun cppGetViewModelInstanceNames(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    )

    fun cppGetViewModelProperties(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    )

    fun cppGetEnums(pointer: Long, requestID: Long, fileHandle: Long)

    fun cppCreateDefaultArtboard(pointer: Long, requestID: Long, fileHandle: Long): Long

    fun cppCreateArtboardByName(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        name: String,
    ): Long

    fun cppDeleteArtboard(pointer: Long, requestID: Long, artboardHandle: Long)

    fun cppCreateDefaultStateMachine(pointer: Long, requestID: Long, artboardHandle: Long): Long

    fun cppCreateStateMachineByName(
        pointer: Long,
        requestID: Long,
        artboardHandle: Long,
        name: String,
    ): Long

    fun cppDeleteStateMachine(pointer: Long, requestID: Long, stateMachineHandle: Long)

    fun cppAdvanceStateMachine(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        deltaTimeNs: Long,
    )

    fun cppEnableSemantics(pointer: Long, stateMachineHandle: Long)

    fun cppDrainSemanticsDiff(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        scaleFactor: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
    )

    fun cppFireSemanticAction(
        pointer: Long,
        stateMachineHandle: Long,
        semanticNodeID: Int,
        actionType: Int,
    )

    fun cppRequestSemanticFocus(pointer: Long, stateMachineHandle: Long, semanticNodeID: Int)

    fun cppClearSemanticFocus(pointer: Long, stateMachineHandle: Long)

    fun cppMoveFocus(pointer: Long, stateMachineHandle: Long, direction: Int, requestID: Long)

    fun cppKeyInput(
        pointer: Long,
        stateMachineHandle: Long,
        key: Int,
        modifiers: Int,
        isPressed: Boolean,
        isRepeat: Boolean,
        requestID: Long,
    )

    fun cppClearFocus(pointer: Long, stateMachineHandle: Long, requestID: Long)

    fun cppRequestFocusState(pointer: Long, stateMachineHandle: Long, requestID: Long)

    fun cppRequestHasFocusNodes(pointer: Long, stateMachineHandle: Long, requestID: Long)

    fun cppNamedVMCreateBlankVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    ): Long

    fun cppDefaultVMCreateBlankVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
    ): Long

    fun cppNamedVMCreateDefaultVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    ): Long

    fun cppDefaultVMCreateDefaultVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
    ): Long

    fun cppNamedVMCreateNamedVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
        instanceName: String,
    ): Long

    fun cppDefaultVMCreateNamedVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
        instanceName: String,
    ): Long

    fun cppReferenceNestedVMI(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        path: String,
    ): Long

    fun cppReferenceListItemVMI(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        path: String,
        index: Int,
    ): Long

    fun cppGetViewModelInstanceViewModelName(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
    )

    fun cppGetViewModelInstanceName(pointer: Long, requestID: Long, viewModelInstanceHandle: Long)

    fun cppDeleteViewModelInstance(pointer: Long, requestID: Long, viewModelInstanceHandle: Long)

    /**
     * Sets the main view model instance without applying the state machine's bindings.
     *
     * @param pointer Pointer to the native command queue.
     * @param requestID ID used to associate asynchronous errors with this request.
     * @param stateMachineHandle Handle of the state machine to update.
     * @param viewModelInstanceHandle Handle of the main view model instance.
     */
    fun cppSetMainViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        viewModelInstanceHandle: Long,
    )

    /**
     * Clears the main view model instance without applying the state machine's bindings.
     *
     * @param pointer Pointer to the native command queue.
     * @param requestID ID used to associate asynchronous errors with this request.
     * @param stateMachineHandle Handle of the state machine to update.
     */
    fun cppClearMainViewModelInstance(pointer: Long, requestID: Long, stateMachineHandle: Long)

    /**
     * Sets a named global view model instance without applying the state machine's bindings.
     *
     * @param pointer Pointer to the native command queue.
     * @param requestID ID used to associate asynchronous errors with this request.
     * @param stateMachineHandle Handle of the state machine to update.
     * @param name Name of the global view model slot.
     * @param viewModelInstanceHandle Handle of the view model instance to place in the slot.
     */
    fun cppSetGlobalViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        name: String,
        viewModelInstanceHandle: Long,
    )

    /**
     * Clears a named global view model instance without applying the state machine's bindings.
     *
     * @param pointer Pointer to the native command queue.
     * @param requestID ID used to associate asynchronous errors with this request.
     * @param stateMachineHandle Handle of the state machine to update.
     * @param name Name of the global view model slot to clear.
     */
    fun cppClearGlobalViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        name: String,
    )

    /**
     * Applies the main and global view model instances currently set on a state machine.
     *
     * @param pointer Pointer to the native command queue.
     * @param requestID ID used to associate asynchronous errors with this request.
     * @param stateMachineHandle Handle of the state machine whose bindings should be applied.
     */
    fun cppBind(pointer: Long, requestID: Long, stateMachineHandle: Long)

    fun cppSetNumberProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: Float,
    )

    fun cppGetNumberProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    fun cppSetStringProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: String,
    )

    fun cppGetStringProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    fun cppSetBooleanProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: Boolean,
    )

    fun cppGetBooleanProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    fun cppSetEnumProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: String,
    )

    fun cppGetEnumProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    fun cppSetColorProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: Int,
    )

    fun cppGetColorProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    fun cppFireTriggerProperty(pointer: Long, viewModelInstanceHandle: Long, propertyPath: String)

    fun cppSubscribeToProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        propertyType: Int,
    )

    fun cppUnsubscribeFromProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        propertyType: Int,
    )

    fun cppSetImageProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        imageHandle: Long,
    )

    fun cppSetFontProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        fontHandle: Long,
    )

    /** Assigns a blob handle, or clears the property when the handle is zero. */
    fun cppSetBlobProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        blobHandle: Long,
    )

    fun cppSetArtboardProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        artboardHandle: Long,
    )

    fun cppSetViewModelInstanceProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        valueHandle: Long,
    )

    fun cppGetListSize(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    fun cppInsertToListAtIndex(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        index: Int,
        itemHandle: Long,
    )

    fun cppAppendToList(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        itemHandle: Long,
    )

    fun cppRemoveFromListAtIndex(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        index: Int,
    )

    fun cppRemoveFromList(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        itemHandle: Long,
    )

    fun cppSwapListItems(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        indexA: Int,
        indexB: Int,
    )

    fun cppDecodeImage(pointer: Long, requestID: Long, bytes: ByteArray): Long
    fun cppDeleteImage(pointer: Long, imageHandle: Long)
    fun cppRegisterImage(pointer: Long, name: String, imageHandle: Long)

    fun cppUnregisterImage(pointer: Long, name: String)
    fun cppDecodeAudio(pointer: Long, requestID: Long, bytes: ByteArray): Long
    fun cppDeleteAudio(pointer: Long, audioHandle: Long)
    fun cppRegisterAudio(pointer: Long, name: String, audioHandle: Long)

    fun cppUnregisterAudio(pointer: Long, name: String)
    fun cppDecodeFont(pointer: Long, requestID: Long, bytes: ByteArray): Long
    fun cppDeleteFont(pointer: Long, fontHandle: Long)
    fun cppRegisterFont(pointer: Long, name: String, fontHandle: Long)

    fun cppUnregisterFont(pointer: Long, name: String)

    /** Copies binary data into a blob and returns its provisional native handle. */
    fun cppDecodeBlob(pointer: Long, requestID: Long, bytes: ByteArray): Long

    /** Deletes the blob handle on the command server. */
    fun cppDeleteBlob(pointer: Long, blobHandle: Long)
    fun cppPointerMove(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
    )

    fun cppPointerDown(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
        button: Int,
    )

    fun cppPointerUp(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
        button: Int,
    )

    fun cppPointerCancel(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
    )

    fun cppPointerExit(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
    )

    fun cppCanLockPointer(pointer: Long, stateMachineHandle: Long, value: Boolean)

    fun cppPointerLockChanged(pointer: Long, stateMachineHandle: Long, locked: Boolean)

    fun cppPointerMoveRelative(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        movementX: Float,
        movementY: Float,
    )

    fun cppResizeArtboard(
        pointer: Long,
        artboardHandle: Long,
        width: Int,
        height: Int,
        scaleFactor: Float,
    )

    fun cppResetArtboardSize(pointer: Long, artboardHandle: Long)

    fun cppSetArtboardVolume(pointer: Long, requestID: Long, artboardHandle: Long, volume: Float)

    fun cppCreateDrawKey(pointer: Long): Long
    fun cppDraw(
        pointer: Long,
        renderContextPointer: Long,
        surfaceNativePointer: Long,
        drawKey: Long,
        artboardHandle: Long,
        stateMachineHandle: Long,
        width: Int,
        height: Int,
        fit: Byte,
        alignment: Byte,
        scaleFactor: Float,
        clearColor: Int,
    )

    fun cppCancelDraw(pointer: Long, drawKey: Long)

    fun cppDrawToBuffer(
        pointer: Long,
        renderContextPointer: Long,
        surfaceNativePointer: Long,
        drawKey: Long,
        artboardHandle: Long,
        stateMachineHandle: Long,
        width: Int,
        height: Int,
        fit: Byte,
        alignment: Byte,
        scaleFactor: Float,
        clearColor: Int,
        buffer: ByteArray,
    )

    fun cppRunOnCommandServer(pointer: Long, work: () -> Unit)
}

/** Concrete JNI bridge implementation of [CommandQueueBridge]. */
internal class CommandQueueJNIBridge : CommandQueueBridge {
    external override fun cppConstructor(renderContextPointer: Long): Long

    external override fun cppPrecompileShaders(pointer: Long)
    external override fun cppDelete(pointer: Long)
    external override fun cppCreateListeners(pointer: Long, receiver: CommandQueue): Listeners

    external override fun cppPollMessages(pointer: Long)
    external override fun cppStartMessageDelivery(pointer: Long, receiver: CommandQueue)
    external override fun cppSetTracingEnabled(pointer: Long, enabled: Boolean)
    external override fun cppSetDeferredEnabled(pointer: Long, enabled: Boolean)
    external override fun isCurrentThreadCommandServer(pointer: Long): Boolean

    external override fun cppLoadFile(
        pointer: Long,
        requestID: Long,
        bytes: ByteArray,
        deferDecoding: Boolean,
    ): Long
    external override fun cppLoadFileWithRuntimeExtensionGrants(
        pointer: Long,
        requestID: Long,
        bytes: ByteArray,
        deferDecoding: Boolean,
        grantSetId: Int,
    ): Long

    external override fun cppDeleteFile(pointer: Long, requestID: Long, fileHandle: Long)
    external override fun cppReleaseRuntimeExtensionGrants(pointer: Long, grantSetId: Int)

    external override fun cppGetArtboardNames(pointer: Long, requestID: Long, fileHandle: Long)

    external override fun cppGetFileAssets(pointer: Long, requestID: Long, fileHandle: Long)

    external override fun cppGetStateMachineNames(
        pointer: Long,
        requestID: Long,
        artboardHandle: Long,
    )

    external override fun cppGetArtboardSize(pointer: Long, requestID: Long, artboardHandle: Long)

    external override fun cppGetArtboardVolume(pointer: Long, requestID: Long, artboardHandle: Long)

    external override fun cppGetDefaultViewModelInfo(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
    )

    external override fun cppGetViewModelNames(pointer: Long, requestID: Long, fileHandle: Long)

    external override fun cppGetViewModelInstanceNames(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    )

    external override fun cppGetViewModelProperties(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    )

    external override fun cppGetEnums(pointer: Long, requestID: Long, fileHandle: Long)

    external override fun cppCreateDefaultArtboard(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
    ): Long

    external override fun cppCreateArtboardByName(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        name: String,
    ): Long

    external override fun cppDeleteArtboard(pointer: Long, requestID: Long, artboardHandle: Long)

    external override fun cppCreateDefaultStateMachine(
        pointer: Long,
        requestID: Long,
        artboardHandle: Long,
    ): Long

    external override fun cppCreateStateMachineByName(
        pointer: Long,
        requestID: Long,
        artboardHandle: Long,
        name: String,
    ): Long

    external override fun cppDeleteStateMachine(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
    )

    external override fun cppAdvanceStateMachine(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        deltaTimeNs: Long,
    )

    external override fun cppEnableSemantics(pointer: Long, stateMachineHandle: Long)

    external override fun cppDrainSemanticsDiff(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        scaleFactor: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
    )

    external override fun cppFireSemanticAction(
        pointer: Long,
        stateMachineHandle: Long,
        semanticNodeID: Int,
        actionType: Int,
    )

    external override fun cppRequestSemanticFocus(
        pointer: Long,
        stateMachineHandle: Long,
        semanticNodeID: Int,
    )

    external override fun cppClearSemanticFocus(pointer: Long, stateMachineHandle: Long)

    external override fun cppMoveFocus(
        pointer: Long,
        stateMachineHandle: Long,
        direction: Int,
        requestID: Long,
    )

    external override fun cppKeyInput(
        pointer: Long,
        stateMachineHandle: Long,
        key: Int,
        modifiers: Int,
        isPressed: Boolean,
        isRepeat: Boolean,
        requestID: Long,
    )

    external override fun cppClearFocus(pointer: Long, stateMachineHandle: Long, requestID: Long)

    external override fun cppRequestFocusState(
        pointer: Long,
        stateMachineHandle: Long,
        requestID: Long,
    )

    external override fun cppRequestHasFocusNodes(
        pointer: Long,
        stateMachineHandle: Long,
        requestID: Long,
    )

    external override fun cppNamedVMCreateBlankVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    ): Long

    external override fun cppDefaultVMCreateBlankVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
    ): Long

    external override fun cppNamedVMCreateDefaultVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
    ): Long

    external override fun cppDefaultVMCreateDefaultVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
    ): Long

    external override fun cppNamedVMCreateNamedVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        viewModelName: String,
        instanceName: String,
    ): Long

    external override fun cppDefaultVMCreateNamedVMI(
        pointer: Long,
        requestID: Long,
        fileHandle: Long,
        artboardHandle: Long,
        instanceName: String,
    ): Long

    external override fun cppReferenceNestedVMI(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        path: String,
    ): Long

    external override fun cppReferenceListItemVMI(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        path: String,
        index: Int,
    ): Long

    external override fun cppGetViewModelInstanceViewModelName(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
    )

    external override fun cppGetViewModelInstanceName(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
    )

    external override fun cppDeleteViewModelInstance(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
    )

    external override fun cppSetMainViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        viewModelInstanceHandle: Long,
    )

    external override fun cppClearMainViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
    )

    external override fun cppSetGlobalViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        name: String,
        viewModelInstanceHandle: Long,
    )

    external override fun cppClearGlobalViewModelInstance(
        pointer: Long,
        requestID: Long,
        stateMachineHandle: Long,
        name: String,
    )

    external override fun cppBind(pointer: Long, requestID: Long, stateMachineHandle: Long)

    external override fun cppSetNumberProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: Float,
    )

    external override fun cppGetNumberProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppSetStringProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: String,
    )

    external override fun cppGetStringProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppSetBooleanProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: Boolean,
    )

    external override fun cppGetBooleanProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppSetEnumProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: String,
    )

    external override fun cppGetEnumProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppSetColorProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        value: Int,
    )

    external override fun cppGetColorProperty(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppFireTriggerProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppSubscribeToProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        propertyType: Int,
    )

    external override fun cppUnsubscribeFromProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        propertyType: Int,
    )

    external override fun cppSetImageProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        imageHandle: Long,
    )

    external override fun cppSetFontProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        fontHandle: Long,
    )

    /** Assigns a blob handle, or clears the property when the handle is zero. */
    external override fun cppSetBlobProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        blobHandle: Long,
    )

    external override fun cppSetArtboardProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        artboardHandle: Long,
    )

    external override fun cppSetViewModelInstanceProperty(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        valueHandle: Long,
    )

    external override fun cppGetListSize(
        pointer: Long,
        requestID: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
    )

    external override fun cppInsertToListAtIndex(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        index: Int,
        itemHandle: Long,
    )

    external override fun cppAppendToList(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        itemHandle: Long,
    )

    external override fun cppRemoveFromListAtIndex(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        index: Int,
    )

    external override fun cppRemoveFromList(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        itemHandle: Long,
    )

    external override fun cppSwapListItems(
        pointer: Long,
        viewModelInstanceHandle: Long,
        propertyPath: String,
        indexA: Int,
        indexB: Int,
    )

    external override fun cppDecodeImage(pointer: Long, requestID: Long, bytes: ByteArray): Long
    external override fun cppDeleteImage(pointer: Long, imageHandle: Long)
    external override fun cppRegisterImage(pointer: Long, name: String, imageHandle: Long)

    external override fun cppUnregisterImage(pointer: Long, name: String)
    external override fun cppDecodeAudio(pointer: Long, requestID: Long, bytes: ByteArray): Long
    external override fun cppDeleteAudio(pointer: Long, audioHandle: Long)
    external override fun cppRegisterAudio(pointer: Long, name: String, audioHandle: Long)

    external override fun cppUnregisterAudio(pointer: Long, name: String)
    external override fun cppDecodeFont(pointer: Long, requestID: Long, bytes: ByteArray): Long
    external override fun cppDeleteFont(pointer: Long, fontHandle: Long)
    external override fun cppRegisterFont(pointer: Long, name: String, fontHandle: Long)

    external override fun cppUnregisterFont(pointer: Long, name: String)

    /** Copies binary data into a blob and returns its provisional native handle. */
    external override fun cppDecodeBlob(pointer: Long, requestID: Long, bytes: ByteArray): Long

    /** Deletes the blob handle on the command server. */
    external override fun cppDeleteBlob(pointer: Long, blobHandle: Long)
    external override fun cppPointerMove(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
    )

    external override fun cppPointerDown(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
        button: Int,
    )

    external override fun cppPointerUp(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
        button: Int,
    )

    external override fun cppPointerCancel(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
    )

    external override fun cppPointerExit(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        x: Float,
        y: Float,
    )

    external override fun cppCanLockPointer(pointer: Long, stateMachineHandle: Long, value: Boolean)

    external override fun cppPointerLockChanged(
        pointer: Long,
        stateMachineHandle: Long,
        locked: Boolean,
    )

    external override fun cppPointerMoveRelative(
        pointer: Long,
        stateMachineHandle: Long,
        fit: Byte,
        alignment: Byte,
        layoutScale: Float,
        surfaceWidth: Float,
        surfaceHeight: Float,
        pointerID: Int,
        movementX: Float,
        movementY: Float,
    )

    external override fun cppResizeArtboard(
        pointer: Long,
        artboardHandle: Long,
        width: Int,
        height: Int,
        scaleFactor: Float,
    )

    external override fun cppResetArtboardSize(pointer: Long, artboardHandle: Long)

    external override fun cppSetArtboardVolume(
        pointer: Long,
        requestID: Long,
        artboardHandle: Long,
        volume: Float,
    )

    external override fun cppCreateDrawKey(pointer: Long): Long
    external override fun cppDraw(
        pointer: Long,
        renderContextPointer: Long,
        surfaceNativePointer: Long,
        drawKey: Long,
        artboardHandle: Long,
        stateMachineHandle: Long,
        width: Int,
        height: Int,
        fit: Byte,
        alignment: Byte,
        scaleFactor: Float,
        clearColor: Int,
    )

    external override fun cppCancelDraw(pointer: Long, drawKey: Long)

    external override fun cppDrawToBuffer(
        pointer: Long,
        renderContextPointer: Long,
        surfaceNativePointer: Long,
        drawKey: Long,
        artboardHandle: Long,
        stateMachineHandle: Long,
        width: Int,
        height: Int,
        fit: Byte,
        alignment: Byte,
        scaleFactor: Float,
        clearColor: Int,
        buffer: ByteArray,
    )

    external override fun cppRunOnCommandServer(pointer: Long, work: () -> Unit)
}
