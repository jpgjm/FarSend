package com.example.farsend.data

/**
 * Writes received text straight to the system clipboard, without going through the UI.
 *
 * Why this exists: the Compose UI only receives state while its lifecycle is STARTED or above
 * (collectAsStateWithLifecycle). On desktop a minimized window is CREATED
 * (Compose Multiplatform ComposeContainer.desktop.kt: `isDetached || isMinimized -> State.CREATED`),
 * so text that arrived while the window was minimized was not copied until the window came back.
 * Writing from the data layer copies it the moment it is accepted.
 *
 * Platforms:
 *  - Android: ClipboardManager.setPrimaryClip. Writing needs no window focus
 *    (AOSP ClipboardService.clipboardAccessAllowed, case OP_WRITE_CLIPBOARD: "Writing is allowed without focus.").
 *  - Desktop: java.awt Toolkit system clipboard (works whether the window is shown, minimized or in the tray).
 *  - iOS: not provided (writing UIPasteboard in the background is not verified), so the UI copies as before.
 *
 * [setText] throws when the clipboard can't be written (desktop: IllegalStateException while another
 * program holds the Windows clipboard open). [Incoming] retries and then falls back to the UI copy.
 */
fun interface TextClipboard {
    fun setText(text: String)
}
