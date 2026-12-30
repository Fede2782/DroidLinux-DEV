/*
 * DroidLinux - Unit tests for Android KeyEvent -> Linux evdev translation.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class EvdevKeysTest {
    @Test
    fun mapsCoreDesktopAndModifierKeys() {
        assertEquals(30, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_A))
        assertEquals(46, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_C))
        assertEquals(1, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(15, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_TAB))
        assertEquals(29, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(56, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals(125, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(126, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_META_RIGHT))
        assertEquals(103, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(108, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(105, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(106, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(59, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_F1))
        assertEquals(88, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_F12))
        assertEquals(-1, EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_UNKNOWN))
    }

    @Test
    fun translatesCharsAndUnshiftsSymbols() {
        assertEquals('a'.code, EvdevKeys.unshiftedChar('A'.code))
        assertEquals('1'.code, EvdevKeys.unshiftedChar('!'.code))
        assertEquals(0, EvdevKeys.unshiftedChar('a'.code))
        assertEquals(KeyEvent.KEYCODE_C, EvdevKeys.keycodeForChar('c'.code))
        assertEquals(KeyEvent.KEYCODE_1, EvdevKeys.keycodeForChar('1'.code))
        assertEquals(KeyEvent.KEYCODE_SLASH, EvdevKeys.keycodeForChar('/'.code))
    }
}
