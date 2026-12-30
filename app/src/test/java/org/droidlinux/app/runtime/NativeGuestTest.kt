/*
 * DroidLinux - Unit tests for NativeGuest and LinuxRuntime PRoot fallback.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

class NativeGuestTest {

    @Test
    fun relinksGuestAbsoluteSymlinksAndPreservesHostTargets() {
        val root = Files.createTempDirectory("droidlinux-relink-test").toFile()
        try {
            val binDir = File(root, "usr/bin").apply { mkdirs() }
            val libDir = File(root, "usr/lib").apply { mkdirs() }
            File(libDir, "target.so").writeText("elf")

            val guestLink = File(binDir, "app-link").toPath()
            Files.createSymbolicLink(guestLink, Paths.get("/usr/lib/target.so"))

            val hostProcLink = File(binDir, "proc-link").toPath()
            Files.createSymbolicLink(hostProcLink, Paths.get("/proc/self/fd"))

            val count = NativeGuest.relinkAbsoluteSymlinks(root, stampValue = "test-v1")
            assertEquals(1, count)
            assertEquals("../lib/target.so", Files.readSymbolicLink(guestLink).toString())
            assertEquals("/proc/self/fd", Files.readSymbolicLink(hostProcLink).toString())

            // Cached by stamp on second call
            assertEquals(0, NativeGuest.relinkAbsoluteSymlinks(root, stampValue = "test-v1"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun buildsCommandWithDdexecPrefixAndUserSessionEnvironment() {
        val root = Files.createTempDirectory("droidlinux-env-test").toFile()
        val prevLoader = NativeGuest.execLoader
        try {
            File(root, "usr/lib").mkdirs()
            File(root, "usr/lib/ld-linux-aarch64.so.1").writeBytes(ByteArray(16))
            File(root, "usr/lib/libddnatv-hook.so").writeBytes(ByteArray(16))

            NativeGuest.execLoader = "/data/app/lib/arm64/libddexec.so"
            assertTrue(NativeGuest.available(root))

            val cmd = NativeGuest.command(root, "/usr/bin/startplasma-wayland", listOf("--version"))
            assertEquals("/data/app/lib/arm64/libddexec.so", cmd[0])
            assertEquals(File(root, "usr/lib/ld-linux-aarch64.so.1").path, cmd[1])
            assertTrue(cmd.contains("--library-path"))
            assertEquals("--version", cmd.last())

            val user = GuestUserIdentity(
                username = "alex",
                fullName = "Alex Rivera",
                homeDir = "/home/alex",
                shell = "/bin/bash",
                uid = 10234,
                gid = 10234,
            )
            val userEnv = NativeGuest.sessionEnvironment(
                root = root,
                binds = listOf("/dev/mali0:/dev/mali0"),
                program = "/usr/bin/startplasma-wayland",
                user = user,
                asRoot = false,
            )
            assertEquals("app", userEnv["DDNATV_USER"])
            assertEquals("alex", userEnv["DL_USER"])
            assertEquals("/home/alex", userEnv["DL_HOME"])
            assertEquals("Alex Rivera", userEnv["DL_GECOS"])
            assertEquals("/home/alex", userEnv["HOME"])
            assertEquals("/dev/mali0:/dev/mali0", userEnv["DDNATV_BINDS"])
            assertTrue(userEnv["LD_PRELOAD"]!!.endsWith("usr/lib/libddnatv-hook.so"))

            val rootEnv = NativeGuest.sessionEnvironment(
                root = root,
                binds = emptyList(),
                program = "/usr/bin/apt-get",
                user = user,
                asRoot = true,
            )
            assertNull(rootEnv["DDNATV_USER"])
            assertEquals("root", rootEnv["USER"])
            assertEquals("/root", rootEnv["HOME"])
        } finally {
            NativeGuest.execLoader = prevLoader
            root.deleteRecursively()
        }
    }

    @Test
    fun parsesLdConfIncludesAndProotFallbackCommand() {
        val ldConf = """
            # Ubuntu default
            include /etc/ld.so.conf.d/*.conf
        """.trimIndent()
        assertTrue(NativeGuest.ldConfIncludes(ldConf, "/etc/ld.so.conf.d/zz-droidlinux-native.conf"))
        assertFalse(NativeGuest.ldConfIncludes("include /etc/other/*.conf", "/etc/ld.so.conf.d/zz-droidlinux-native.conf"))

        val binds = listOf(BindMount.parse("/data/tmp:/tmp"), BindMount.parse("/dev"))
        assertEquals("/data/tmp/socket", LinuxRuntime.hostPath(binds, "/data/rootfs", "/tmp/socket"))
        assertEquals("/data/rootfs/home/alex", LinuxRuntime.hostPath(binds, "/data/rootfs", "/home/alex"))

        val prootCmd = LinuxRuntime.prootCommand(
            prootBin = File("/app/lib/libproot.so"),
            root = File("/data/rootfs"),
            cwd = "/home/alex",
            binds = listOf("/dev", "/proc"),
            guestArgv = listOf("/bin/bash", "-l"),
            fakeRoot = true,
        )
        assertEquals("/app/lib/libproot.so", prootCmd[0])
        assertTrue(prootCmd.contains("-0"))
        assertTrue(prootCmd.contains("--link2symlink"))
        assertEquals(listOf("/bin/bash", "-l"), prootCmd.takeLast(2))
    }
}
