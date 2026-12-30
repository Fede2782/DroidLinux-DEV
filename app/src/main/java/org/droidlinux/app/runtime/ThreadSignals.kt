/*
 * DroidLinux - Native signal & CPU affinity JNI helpers for GuestWorkers.
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

object ThreadSignals {
    @Volatile
    private var loaded: Boolean = false

    fun prepare() {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("sighelper")
                    loaded = true
                }
            }
        }
    }

    @JvmStatic
    external fun tgkill(tgid: Int, tid: Int, signal: Int): Int

    @JvmStatic
    external fun ignoreSignal(signal: Int): Int

    @JvmStatic
    external fun setAffinity(mask: ByteArray): Int
}
