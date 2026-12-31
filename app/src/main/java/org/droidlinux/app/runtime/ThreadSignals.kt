// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

/**
 * JNI bridge to `libdlthreads.so` for:
 *  - Pre-exec signal hygiene & CPU affinity inheritance inside [GuestWorker] processes.
 *  - Direct-FD process spawning ([spawnWithFds] / [waitPid]) for [RootSpawner] so
 *    elevated `sudo` commands directly inherit the caller's `/dev/pts/N` PTY FDs.
 */
object ThreadSignals {
    internal val isLoaded: Boolean = runCatching {
        System.loadLibrary("dlthreads")
        true
    }.getOrDefault(false)

    /** Set disposition of [signal] to `SIG_IGN` (used for Android profiler signal 36). */
    fun ignoreSignal(signal: Int): Boolean {
        if (!isLoaded) return false
        return nativeIgnoreSignal(signal)
    }

    /** Read the Linux CPU affinity bitmask of [pid] (or `0` for the calling thread). */
    fun getAffinity(pid: Int): ByteArray? {
        if (!isLoaded || pid < 0) return null
        return nativeGetAffinity(pid)
    }

    /** Apply a Linux CPU affinity bitmask to the calling thread. */
    fun setAffinity(mask: ByteArray): Boolean {
        if (!isLoaded || mask.isEmpty()) return false
        return nativeSetAffinity(mask)
    }

    /**
     * Spawns [argv] with [envp] and working directory [cwd], directly inheriting open FDs
     * [fdIn], [fdOut], [fdErr] as stdin/stdout/stderr (`-1` binds `/dev/null`).
     * Returns the child PID, or `-1` on failure.
     */
    fun spawnWithFds(
        argv: Array<String>,
        envp: Array<String>,
        cwd: String,
        fdIn: Int,
        fdOut: Int,
        fdErr: Int,
    ): Int {
        if (!isLoaded || argv.isEmpty()) return -1
        return nativeSpawnWithFds(argv, envp, cwd, fdIn, fdOut, fdErr)
    }

    /** Waits for [pid] to exit and returns its shell exit code (`128 + signal` if signaled). */
    fun waitPid(pid: Int): Int {
        if (!isLoaded || pid <= 0) return 1
        return nativeWaitPid(pid)
    }

    @JvmStatic
    private external fun nativeIgnoreSignal(signal: Int): Boolean

    @JvmStatic
    private external fun nativeGetAffinity(pid: Int): ByteArray?

    @JvmStatic
    private external fun nativeSetAffinity(mask: ByteArray): Boolean

    @JvmStatic
    private external fun nativeSpawnWithFds(
        argv: Array<String>,
        envp: Array<String>,
        cwd: String,
        fdIn: Int,
        fdOut: Int,
        fdErr: Int,
    ): Int

    @JvmStatic
    private external fun nativeWaitPid(pid: Int): Int
}
