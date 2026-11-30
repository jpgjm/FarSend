package com.example.farsend.desktop

import com.example.farsend.data.TextClipboard
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/**
 * Writes received text to the system clipboard through AWT. Works from any thread and whether the
 * window is shown, minimized or hidden in the tray (unlike the Compose UI, which stops while minimized).
 *
 * Clipboard.setContents throws IllegalStateException when the clipboard is unavailable
 * (on Windows: another program has it open); Incoming retries and then leaves the text for the UI.
 */
internal class AwtTextClipboard : TextClipboard {
    override fun setText(text: String) {
        val selection = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
    }
}
