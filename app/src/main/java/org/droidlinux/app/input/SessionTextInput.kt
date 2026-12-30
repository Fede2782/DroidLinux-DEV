/*
 * DroidLinux - Android IME (text-input-unstable-v3) & PC Extra-Keys Bar controller.
 * Supports Ctrl, Alt, Super, Shift sticky modifiers, Tab, Esc, arrows, and F1-F12.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import android.view.KeyEvent
import org.droidlinux.app.wayland.WaylandInputSink

data class ExtraKeySpec(
    val label: String,
    val evdevCode: Int,
    val isModifier: Boolean = false,
)

class SessionTextInput(private val sink: WaylandInputSink) {
    private val stickyModifiers = LinkedHashSet<Int>()

    fun activeStickyModifiers(): Set<Int> = stickyModifiers.toSet()

    fun toggleStickyModifier(evdevCode: Int): Boolean {
        val active = if (stickyModifiers.contains(evdevCode)) {
            stickyModifiers.remove(evdevCode)
            sink.sendKey(evdevCode, false, modifierMask())
            false
        } else {
            stickyModifiers.add(evdevCode)
            sink.sendKey(evdevCode, true, modifierMask())
            true
        }
        return active
    }

    fun tapKey(evdevCode: Int) {
        val mask = modifierMask()
        sink.sendKey(evdevCode, true, mask)
        sink.sendKey(evdevCode, false, mask)
        releaseStickyModifiers()
    }

    fun handleHardwareKey(keyCode: Int, pressed: Boolean): Boolean {
        val evdev = EvdevKeys.fromKeyCode(keyCode)
        if (evdev < 0) return false
        sink.sendKey(evdev, pressed, modifierMask())
        if (!pressed && evdev !in MODIFIER_CODES && stickyModifiers.isNotEmpty()) {
            releaseStickyModifiers()
        }
        return true
    }

    fun commitText(text: String) {
        if (text.isEmpty()) return
        // When sticky modifiers (e.g. Ctrl+C) are active, translate single ASCII char to evdev key
        if (stickyModifiers.isNotEmpty() && text.length == 1) {
            val ch = text[0].code
            val unshifted = EvdevKeys.unshiftedChar(ch)
            val kc = EvdevKeys.keycodeForChar(if (unshifted != 0) unshifted else ch)
            val evdev = if (kc != 0) EvdevKeys.fromKeyCode(kc) else -1
            if (evdev >= 0) {
                tapKey(evdev)
                return
            }
        }
        sink.commitText(text)
    }

    fun sendBackspace() {
        tapKey(EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_DEL))
    }

    fun releaseStickyModifiers() {
        if (stickyModifiers.isEmpty()) return
        val toRelease = stickyModifiers.toList()
        stickyModifiers.clear()
        toRelease.forEach { code -> sink.sendKey(code, false, 0) }
    }

    private fun modifierMask(): Int {
        var mask = 0
        if (EvdevKeys.KEY_LEFTSHIFT in stickyModifiers) mask = mask or 1
        if (EvdevKeys.KEY_LEFTCTRL in stickyModifiers) mask = mask or 4
        if (EvdevKeys.KEY_LEFTALT in stickyModifiers) mask = mask or 8
        if (EvdevKeys.KEY_LEFTMETA in stickyModifiers) mask = mask or 64
        return mask
    }

    companion object {
        private val MODIFIER_CODES = setOf(
            EvdevKeys.KEY_LEFTCTRL,
            EvdevKeys.KEY_LEFTALT,
            EvdevKeys.KEY_LEFTSHIFT,
            EvdevKeys.KEY_LEFTMETA,
            EvdevKeys.KEY_RIGHTMETA,
        )

        val PRIMARY_EXTRA_KEYS: List<ExtraKeySpec> = listOf(
            ExtraKeySpec("Esc", EvdevKeys.KEY_ESC),
            ExtraKeySpec("Tab", EvdevKeys.KEY_TAB),
            ExtraKeySpec("Ctrl", EvdevKeys.KEY_LEFTCTRL, isModifier = true),
            ExtraKeySpec("Alt", EvdevKeys.KEY_LEFTALT, isModifier = true),
            ExtraKeySpec("Super", EvdevKeys.KEY_LEFTMETA, isModifier = true),
            ExtraKeySpec("←", EvdevKeys.KEY_LEFT),
            ExtraKeySpec("↑", EvdevKeys.KEY_UP),
            ExtraKeySpec("↓", EvdevKeys.KEY_DOWN),
            ExtraKeySpec("→", EvdevKeys.KEY_RIGHT),
        )

        val FUNCTION_KEYS: List<ExtraKeySpec> = (1..12).map { n ->
            val evdev = if (n <= 10) 58 + n else 76 + n // F1..F10 = 59..68, F11=87, F12=88
            ExtraKeySpec("F$n", evdev)
        }
    }
}
