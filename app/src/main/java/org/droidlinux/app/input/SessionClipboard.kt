/*
 * DroidLinux - Bidirectional Android <-> Wayland (wlr-data-control) clipboard bridge
 * with echo-loop suppression.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import org.droidlinux.app.wayland.WaylandCompositor
import org.droidlinux.app.wayland.WaylandInputSink

/**
 * Pure clipboard sync controller with echo-loop suppression so setting Android's clipboard
 * from Linux does not re-broadcast the identical text back into Linux.
 */
class ClipboardSyncController(
    private val sink: WaylandInputSink,
    private val writeAndroidClipboard: (String) -> Unit,
) {
    @Volatile
    private var lastSyncedText: String? = null

    fun onAndroidClipboardChanged(text: String?) {
        if (text.isNullOrEmpty() || text == lastSyncedText) return
        lastSyncedText = text
        sink.setClipboard(text.toByteArray(Charsets.UTF_8))
    }

    fun onGuestClipboardReceived(utf8: ByteArray) {
        val text = String(utf8, Charsets.UTF_8)
        if (text.isEmpty() || text == lastSyncedText) return
        lastSyncedText = text
        writeAndroidClipboard(text)
    }
}

class SessionClipboard(
    context: Context,
    sink: WaylandInputSink,
) {
    private val manager = context.applicationContext.getSystemService(ClipboardManager::class.java)
    private val controller = ClipboardSyncController(sink) { text ->
        manager?.setPrimaryClip(ClipData.newPlainText("DroidLinux", text))
    }

    private val androidListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = manager?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
        controller.onAndroidClipboardChanged(text)
    }

    fun start() {
        manager?.addPrimaryClipChangedListener(androidListener)
        WaylandCompositor.setClipboardListener { utf8 ->
            controller.onGuestClipboardReceived(utf8)
        }
        // Push initial Android clipboard on session start
        val clip = manager?.primaryClip
        val initial = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
        controller.onAndroidClipboardChanged(initial)
    }

    fun stop() {
        manager?.removePrimaryClipChangedListener(androidListener)
        WaylandCompositor.setClipboardListener(null)
    }
}
