/*
 * DroidLinux - Host Vulkan/GPU information JNI bridge.
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

object VulkanInfo {
    @Volatile
    private var loaded: Boolean = false

    @JvmStatic
    private external fun nativeQuery(): String

    fun queryRaw(): String {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("deviceinfo")
                    loaded = true
                }
            }
        }
        return nativeQuery()
    }

    fun queryMap(): Map<String, String> = parseKeyValues(queryRaw())

    fun parseKeyValues(raw: String): Map<String, String> =
        raw
            .lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
            }
            .toMap()
}
