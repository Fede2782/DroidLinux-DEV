// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GuestWorkersTest {
    @Test
    fun buildsSpawnArgsWithPlaceFdsAndArgv0Preservation() {
        val withFile = GuestWorkers.spawnArgs("/home/marco", "/usr/bin/apt-get", listOf("apt-get", "update"))
        assertEquals("-c", withFile[0])
        assertTrue(withFile[1].contains("trap '' 36;"))
        assertTrue(withFile[1].contains(GuestWorker.FD_MOVES_VAR))
        assertTrue(withFile[1].contains("unset DDH_WRAPPER"))
        assertTrue(withFile[1].contains("exec -a"))
        assertEquals("/home/marco", withFile[3])
        assertEquals("apt-get", withFile[4])
        assertEquals("/usr/bin/apt-get", withFile[5])
        assertEquals("update", withFile[6])

        val withoutFile = GuestWorkers.spawnArgs("/", "", listOf("/usr/bin/python3", "-V"))
        assertEquals("-c", withoutFile[0])
        assertTrue(withoutFile[1].contains(GuestWorker.FD_MOVES_VAR))
        assertEquals("/", withoutFile[3])
        assertEquals("/usr/bin/python3", withoutFile[4])
        assertEquals("-V", withoutFile[5])
    }

    @Test
    fun restoresLdPreloadHookWhenClearedByGuest() {
        val root = File("/data/user/0/org.droidlinux.app/files/rootfs")
        val env = linkedMapOf<String, String>()
        GuestWorkers.prepareHandoffEnvironment(env, root)
        assertEquals(File(root, NativeGuest.HOOK_REL_PATH).path, env["LD_PRELOAD"])

        // Does not duplicate when already present.
        val existing = linkedMapOf("LD_PRELOAD" to "/custom/path/libddnatv-hook.so:/other.so")
        GuestWorkers.prepareHandoffEnvironment(existing, root)
        assertEquals("/custom/path/libddnatv-hook.so:/other.so", existing["LD_PRELOAD"])
    }

    @Test
    fun mapsApplicationExitInfoToPosixWaitStatus() {
        assertEquals(0, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_EXIT_SELF, 0))
        assertEquals(42 shl 8, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_EXIT_SELF, 42))
        assertEquals(9, GuestWorkers.waitStatus(ApplicationExitInfo.REASON_SIGNALED, 9))
        assertNull(GuestWorkers.waitStatus(ApplicationExitInfo.REASON_OTHER, 0))

        assertEquals("exit 0", GuestWorkers.endCode(0))
        assertEquals("exit 2", GuestWorkers.endCode(2 shl 8))
        assertEquals("signal 15", GuestWorkers.endCode(15))
        assertEquals("status unknown", GuestWorkers.endCode(-1))
    }
}
