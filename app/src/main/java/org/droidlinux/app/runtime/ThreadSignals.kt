// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

/**
 * JNI bridge to `libdlthreads.so` for pre-exec signal hygiene and CPU affinity
 * inheritance inside [GuestWorker] processes.
 */
object ThreadSignals {
    private val loaded: Boolean = runCatching {
        System.loadLibrary("dlthreads")
        true
    }.getOrDefault(false)

    /** Set disposition of [signal] to `SIG_IGN` (used for Android profiler signal 36). */
    fun ignoreSignal(signal: Int): Boolean {
        if (!loaded) return false
        return nativeIgnoreSignal(signal)
    }

    /** Read the Linux CPU affinity bitmask of [pid] (or `0` for the calling thread). */
    fun getAffinity(pid: Int): ByteArray? {
        if (!loaded || pid < 0) return null
        return nativeGetAffinity(pid)
    }

    /** Apply a Linux CPU affinity bitmask to the calling thread. */
    fun setAffinity(mask: ByteArray): Boolean {
        if (!loaded || mask.isEmpty()) return false
        return nativeSetAffinity(mask)
    }

    @JvmStatic
    private external fun nativeIgnoreSignal(signal: Int): Boolean

    @JvmStatic
    private external fun nativeGetAffinity(pid: Int): ByteArray?

    @JvmStatic
    private external fun nativeSetAffinity(mask: ByteArray): Boolean
}
