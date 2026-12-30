/*
 * DroidLinux - Unit tests for GuestWorkers pool, handoff environment, and cgroup checks.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GuestWorkersHandoffTest {

    @Test
    fun declaresFull128WorkerPoolAndDesktopHandoffLists() {
        assertEquals(128, GuestWorkers.workerCount())
        assertTrue("kwin_wayland" in GuestWorkers.DESKTOP_HANDOFF_PROGRAMS)
        assertTrue("plasmashell" in GuestWorkers.DESKTOP_HANDOFF_PROGRAMS)
        assertTrue("pipewire" in GuestWorkers.DESKTOP_HANDOFF_PROGRAMS)
        assertTrue("droidlinux-camd" in GuestWorkers.DESKTOP_HANDOFF_PROGRAMS)
        assertFalse(GuestWorkers.DESKTOP_HANDOFF_PROGRAMS.any { it.contains("steam", ignoreCase = true) })
    }

    @Test
    fun detectsMisplacedCgroup() {
        val misplacedCgroup = """
            2:cpuset:/top-app
            1:cpu:/foreground
        """.trimIndent()
        assertTrue(GuestWorker.misplaced(misplacedCgroup))

        val healthyCgroup = """
            2:cpuset:/top-app
            1:cpu:/top-app
        """.trimIndent()
        assertFalse(GuestWorker.misplaced(healthyCgroup))
    }

    @Test
    fun preparesHandoffEnvironmentAndSpawnArgs() {
        val root = Files.createTempDirectory("droidlinux-handoff-test").toFile()
        try {
            File(root, "usr/lib").mkdirs()
            File(root, "usr/lib/libddnatv-hook.so").writeBytes(ByteArray(8))

            val env = linkedMapOf<String, String>()
            GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/konsole", listOf("konsole"))
            assertTrue(env["LD_PRELOAD"]!!.contains("libddnatv-hook.so"))

            // Android bionic /system/bin/env must not get glibc hook injected
            val bionicEnv = linkedMapOf<String, String>()
            GuestWorkers.prepareHandoffEnvironment(
                bionicEnv,
                root,
                "/system/bin/env",
                listOf("/system/bin/env", "LD_PRELOAD=/vendor/lib.so", "/system/bin/true"),
            )
            assertFalse(bionicEnv.containsKey("LD_PRELOAD"))

            val args = GuestWorkers.spawnArgs("/home/ada", "/usr/bin/konsole", listOf("konsole", "-e", "bash"))
            assertEquals("-c", args[0])
            assertTrue(args[1].contains("trap '' 36"))
            assertTrue(args[1].contains(GuestWorker.FD_MOVES_VAR))
            assertEquals("droidlinux-spawn", args[2])
            assertEquals("/home/ada", args[3])
            assertEquals("konsole", args[4])
            assertEquals("/usr/bin/konsole", args[5])
            assertEquals(listOf("-e", "bash"), args.drop(6))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun scalesWarmWorkersByMemoryHeadroomAndTracksSessionAliases() {
        val low = GuestWorkers.MemoryHeadroom(availBytes = 512L shl 20, thresholdBytes = 256L shl 20, lowMemory = true)
        assertEquals(0, GuestWorkers.warmCapForHeadroom(low, 2))
        assertEquals(GuestWorkers.WARM_WORKERS, GuestWorkers.launchWorkersForHeadroom(low))

        val high = GuestWorkers.MemoryHeadroom(availBytes = 4L shl 30, thresholdBytes = 256L shl 20, lowMemory = false)
        assertEquals(2, GuestWorkers.warmCapForHeadroom(high, 2))
        assertEquals(GuestWorkers.LAUNCH_WORKERS, GuestWorkers.launchWorkersForHeadroom(high))

        val s1 = GuestWorkers.nextSession()
        val s2 = GuestWorkers.nextSession()
        assertTrue(s2 > s1)
        GuestWorkers.alias(999, s2)
        assertEquals(s2, GuestWorkers.ownerOf(999))
        assertEquals(s2, GuestWorkers.ownerOf(s2))
    }
}
