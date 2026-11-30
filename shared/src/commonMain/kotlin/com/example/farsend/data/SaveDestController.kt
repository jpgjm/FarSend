package com.example.farsend.data

import com.example.farsend.AppInfo
import com.example.farsend.log.FsLog
import com.example.farsend.proto.DownloadTargets
import com.example.farsend.proto.SinkResult
import com.example.farsend.text.FsText
import com.example.farsend.ui.SaveDestHooks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "${AppInfo.NAME}/SaveDest"

/**
 * Platform access to the save folders (Android: Download/FarSend + SAF tree, desktop: Downloads\FarSend + a path,
 * iOS: Documents/FarSend + a folder picked in Files).
 * The custom folder is identified by a token (Android: SAF tree URI, desktop: folder path,
 * iOS: security-scoped bookmark in base64).
 */
interface SaveFolderAccess {
    /** Real path of the default folder (shown under "Default"). */
    val defaultPath: String

    /** Label of the default row (iOS says whether it runs inside LiveContainer). */
    val defaultLabel: String get() = FsText.saveDestDefault

    /** Where files go when "Default" is selected. */
    fun defaultTargets(): DownloadTargets

    /** Real path of the custom folder, or null when it can't be used (permission lost, folder gone). */
    fun customPath(token: String): String?

    /** Folder name of the custom folder (shown when it can't be used). */
    fun customName(token: String): String

    /** Where files go in the custom folder, or null when it can't be used. */
    fun customTargets(token: String): DownloadTargets?

    /** A new custom folder was picked (Android: keep the new permission, release the old one; iOS: close the old scope). */
    fun onCustomReplaced(oldToken: String?, newToken: String) {}
}

/**
 * "Save to" on every platform: files go to `<folder>/<peer name>/<remote path>`. When "Custom" is selected
 * but can't be used, [create] returns [SinkResult.Unavailable]: the receive fails with that reason (shown in
 * History) and the Settings card shows the folder as "can't access" until it is picked again or Default is chosen.
 * Nothing is saved to Default silently.
 */
class SaveDestController(
    private val settings: Settings,
    private val access: SaveFolderAccess,
) : DownloadTargets {
    private val _state = MutableStateFlow(buildState())
    val state: StateFlow<SaveDestHooks.State> = _state.asStateFlow()

    private fun buildState(): SaveDestHooks.State {
        val token = settings.saveDestToken.value
        return SaveDestHooks.State(
            kind = settings.saveDestKind.value,
            appPath = access.defaultPath,
            defaultLabel = access.defaultLabel,
            customName = token?.let { access.customName(it) },
            customPath = token?.let { access.customPath(it) },
        )
    }

    /** Re-reads the folders (for example after the app comes back to the front). */
    fun refresh() {
        _state.value = buildState()
    }

    fun selectApp() {
        settings.setSaveDestKind(Settings.SAVE_DEST_APP)
        refresh()
    }

    /** Switches to the already picked custom folder (only when it can be used). */
    fun selectCustom() {
        settings.setSaveDestKind(Settings.SAVE_DEST_CUSTOM)
        refresh()
    }

    /** A folder was picked: remember it and switch to it. */
    fun setCustomFolder(token: String) {
        access.onCustomReplaced(settings.saveDestToken.value, token)
        settings.setSaveDestToken(token)
        settings.setSaveDestKind(Settings.SAVE_DEST_CUSTOM)
        refresh()
        FsLog.i(TAG, "custom save folder: ${_state.value.customPath ?: access.customName(token)}")
    }

    override fun create(peerName: String, remotePath: String): SinkResult {
        if (settings.saveDestKind.value != Settings.SAVE_DEST_CUSTOM) {
            return access.defaultTargets().create(peerName, remotePath)
        }
        val token = settings.saveDestToken.value
            ?: return SinkResult.Unavailable(FsText.saveDestNotPicked).also { FsLog.w(TAG, "custom selected but no folder") }
        val targets = access.customTargets(token)
        if (targets == null) {
            FsLog.w(TAG, "custom folder unusable: ${access.customName(token)}")
            refresh()
            return SinkResult.Unavailable(FsText.saveDestUnusable(access.customName(token)))
        }
        return targets.create(peerName, remotePath)
    }

    /**
     * The [SaveDestHooks] for the UI. Picking and opening a folder need the platform's UI
     * (Android: the activity, desktop: Swing, iOS: UIDocumentPicker), so they are passed in.
     */
    fun hooks(
        openLabel: String,
        pick: (current: String?, onResult: (String?) -> Unit) -> Unit,
        open: (SaveDestHooks.State) -> Unit,
    ): SaveDestHooks = object : SaveDestHooks {
        override val state: StateFlow<SaveDestHooks.State> = this@SaveDestController.state
        override val openLabel = openLabel

        override fun selectApp() = this@SaveDestController.selectApp()

        override fun selectCustom() = this@SaveDestController.selectCustom()

        override fun pickCustomFolder(onDone: (Boolean) -> Unit) {
            pick(settings.saveDestToken.value) { token ->
                if (token == null) {
                    FsLog.d(TAG, "save folder picker cancelled")
                    onDone(false)
                } else {
                    setCustomFolder(token)
                    onDone(_state.value.customPath != null)
                }
            }
        }

        override fun openInFilesApp() = open(_state.value)
    }
}
