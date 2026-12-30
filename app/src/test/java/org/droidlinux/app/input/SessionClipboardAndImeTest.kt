/*
 * DroidLinux - Unit tests for bidirectional clipboard echo-loop suppression
 * and SessionTextInput sticky modifiers / IME text commit / PC extra keys.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionClipboardAndImeTest {
    @Test
    fun clipboardSyncSuppressesEchoLoopInBothDirections() {
        val sink = RecordingWaylandInputSink()
        val androidClipboardWrites = mutableListOf<String>()
        val controller = ClipboardSyncController(sink) { androidClipboardWrites += it }

        // Android -> Linux
        controller.onAndroidClipboardChanged("hello from android")
        assertEquals(listOf("clip:hello from android"), sink.events)

        // Linux echoes the same clipboard back -> suppressed
        controller.onGuestClipboardReceived("hello from android".toByteArray(Charsets.UTF_8))
        assertTrue(androidClipboardWrites.isEmpty())

        // Linux copies new text -> written to Android
        controller.onGuestClipboardReceived("copied in kde".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("copied in kde"), androidClipboardWrites)

        // Android listener fires for the write we just made -> suppressed
        sink.events.clear()
        controller.onAndroidClipboardChanged("copied in kde")
        assertTrue(sink.events.isEmpty())
    }

    @Test
    fun stickyCtrlTranslatesImeCharToEvdevKeyAndAutoReleases() {
        val sink = RecordingWaylandInputSink()
        val ime = SessionTextInput(sink)

        assertTrue(ime.toggleStickyModifier(EvdevKeys.KEY_LEFTCTRL))
        ime.commitText("c")

        assertEquals(
            listOf(
                "key:${EvdevKeys.KEY_LEFTCTRL}:true:4",
                "key:46:true:4",
                "key:46:false:4",
                "key:${EvdevKeys.KEY_LEFTCTRL}:false:0",
            ),
            sink.events,
        )
        assertTrue(ime.activeStickyModifiers().isEmpty())
    }

    @Test
    fun plainImeCommitPassesThroughToTextInputV3AndFunctionKeysAreComplete() {
        val sink = RecordingWaylandInputSink()
        val ime = SessionTextInput(sink)

        ime.commitText("Ubuntu 26.04")
        assertEquals(listOf("text:Ubuntu 26.04"), sink.events)

        assertEquals(12, SessionTextInput.FUNCTION_KEYS.size)
        assertEquals(59, SessionTextInput.FUNCTION_KEYS.first().evdevCode)
        assertEquals(88, SessionTextInput.FUNCTION_KEYS.last().evdevCode)
    }
}
