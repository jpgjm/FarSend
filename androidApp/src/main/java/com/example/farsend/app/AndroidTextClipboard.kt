package com.example.farsend.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.example.farsend.AppInfo
import com.example.farsend.data.TextClipboard

/**
 * Writes received text with ClipboardManager.setPrimaryClip, from the application context.
 *
 * No window focus or foreground activity is needed to write: AOSP ClipboardService.clipboardAccessAllowed
 * allows OP_WRITE_CLIPBOARD without focus ("Writing is allowed without focus."; only reading needs focus).
 * Checked against frameworks/base main @1cdfff555f4a21f71ccc978290e2e212e2f8b168 (2026-11-30).
 * So text accepted while the app is in the background (Always listen) is copied at once.
 */
internal class AndroidTextClipboard(context: Context) : TextClipboard {
    private val manager = context.applicationContext.getSystemService(ClipboardManager::class.java)

    override fun setText(text: String) {
        manager.setPrimaryClip(ClipData.newPlainText(AppInfo.NAME, text))
    }
}
