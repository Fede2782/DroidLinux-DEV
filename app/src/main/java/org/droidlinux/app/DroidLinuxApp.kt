// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app

import android.app.Application
import org.droidlinux.app.runtime.GuestWorker
import org.droidlinux.app.runtime.NativeGuest
import org.droidlinux.app.runtime.RootSpawner

/**
 * Application entry point for DroidLinux.
 *
 * Worker processes (`:g0`..`:g127`) return immediately so they stay lightweight
 * until [GuestWorker] execs a handed-off Linux program in place.
 */
class DroidLinuxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val processName = getProcessName()
        if (GuestWorker.isWorkerProcess(this, processName)) {
            return
        }

        // Locate libddexec.so in nativeLibraryDir for targetSdk >= 29 noexec bypass.
        NativeGuest.init(this)

        // Start the UID-verified RootSpawner socket for guest sudo/elevation requests.
        RootSpawner.start(this)
    }
}
