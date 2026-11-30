package com.example.farsend.bridge

/**
 * Bridge implemented by the Swift service layer (iosApp/Source/).
 * BGContinuedProcessingTask, LiveContainer support, silent-audio keep-alive,
 * security-scoped bookmarks (custom save folder), UIDocumentPicker and QR scanning
 * reuse the proven Swift code; common Kotlin code only sees this interface.
 */
interface IosBridge {
    /**
     * Default device name (until the user sets one in Settings). uname() machine (a model identifier
     * like "iPad12,1"). Equivalent to Android's Build.MODEL ("F-51F").
     */
    fun deviceName(): String

    /**
     * Opens the share sheet (UIActivityViewController). Equivalent to ShareLink.
     * anchor* is the "Share" button rect (window coordinates, pt). On iPad the popover is
     * anchored there. anchorWidth <= 0 means unknown, shown centered.
     */
    fun shareText(text: String, anchorX: Double, anchorY: Double, anchorWidth: Double, anchorHeight: Double)

    /** One-line runtime summary ("LiveContainer (guest)" / "normal install"). For the startup log. */
    fun runtimeSummary(): String

    // ---- Save folders (Swift SaveFolders). "Save to" itself is the shared SaveDestController ----

    /** Real path of the default save folder (Documents/<app display name>, created if missing). */
    fun defaultSaveFolderPath(): String

    /** Whether running as a LiveContainer guest (RuntimeEnvironment.isLiveContainer; labels the default folder). */
    fun runsInLiveContainer(): Boolean

    /**
     * Opens the Files folder picker. The callback gets the token for the picked folder
     * (a security-scoped bookmark, base64) or null when cancelled or the bookmark couldn't be made.
     */
    fun pickSaveFolder(callback: (String?) -> Unit)

    /**
     * Resolves a token from [pickSaveFolder] and keeps its security scope open until [releaseSaveFolder].
     * null if the bookmark can't be resolved at all (the folder is gone).
     */
    fun resolveSaveFolder(token: String): IosSaveFolder?

    /** Closes the security scope of a token that is no longer the custom save folder. */
    fun releaseSaveFolder(token: String)

    /** Opens a folder in the Files app (shareddocuments:// scheme). */
    fun openFolderInFilesApp(path: String)

    // ---- "Send" pickers (Swift SendPickers) ----

    /**
     * kind: "files" (UIDocumentPicker, multiple) / "folder" (recursively expanded) /
     *       "photos" (PHPicker images only; Live Photo = still + paired video) / "videos" (PHPicker videos only).
     * null if nothing chosen. Swift holds security scopes and temp files until endSendBatch(batchId).
     */
    fun pickSendItems(kind: String, callback: (IosSendBatch?) -> Unit)

    /** Ends a send batch (success, failure, cancel). Releases scopes and deletes temp files. */
    fun endSendBatch(batchId: String)

    /** Returns the clipboard (UIPasteboard) image as a temp PNG file, or null. */
    fun clipboardImage(): IosSendBatch?

    // ---- Local notifications (UNUserNotificationCenter) ----
    // the 8 per-kind functions (notifyIncomingOffer / notifyTextAccepted / notifyFilesAutoAccepted /
    // notifyPairingRequest / notifyUnpaired and 3 clear*) merged into 2: post / clear.
    // Title, body and ID are built in Kotlin (IosNotifications, FsText); Swift only displays.

    /**
     * Posts a local notification only in the background (the foreground has in-app dialogs).
     * @param category category for buttons (IosNotifications.category*). null = no buttons
     * @param token token used to route a button decision back to IosApp.decideOffer / decidePairing
     * @param logLabel short name for logs
     * The parameter isn't named id because it clashes with the Objective-C id type and may be renamed in Swift.
     */
    fun postNotification(notificationId: String, title: String, body: String, category: String?, token: String?, logLabel: String)

    /** Removes a notification (decided, timed out, or closed in the app). */
    fun clearNotification(notificationId: String)

    // ---- QR scanning (AVFoundation) ----

    fun scanQr(callback: (String?) -> Unit)

    // ---- Keep-alive (UIApplication.isIdleTimerDisabled / silent audio) ----

    fun applyKeepScreenOn(on: Boolean)
    fun applyKeepAliveAudio(on: Boolean)

    // ---- Background protection for transfers (8 BGContinuedProcessingTask slots + LiveContainer support) ----

    /** Call on the main thread. null if no slot is free (that transfer proceeds unprotected). */
    fun beginTransferGuard(title: String, subtitle: String, onExpire: () -> Unit): IosTransferGuardHandle?
}

interface IosTransferGuardHandle {
    fun update(subtitle: String, percent: Int)
    fun end(success: Boolean)
}

/** A resolved custom save folder ([IosBridge.resolveSaveFolder]). */
data class IosSaveFolder(
    /** Folder name (known even without access). */
    val name: String,
    /** Real path, or null when there is no access (scope refused, or the folder is no longer a directory). */
    val path: String?,
    /** A recreated token when the bookmark was stale (save it in place of the old one), otherwise null. */
    val refreshedToken: String?,
)

/** One file to send (created by the Swift picker). path is a readable real path (scope acquired, or a temp file). */
data class IosSendFile(val relPath: String, val path: String, val size: Long, val mtime: Long)

/** Picker result. batchId is the key for cleanup via endSendBatch. */
data class IosSendBatch(val batchId: String, val files: List<IosSendFile>)
