// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NativeGuestTest {
    @Test
    fun relinksAbsoluteSymlinksAndRerunsWhenDpkgStatusChanges() {
        val root = Files.createTempDirectory("dl-native-relink").toFile()
        try {
            val usrBin = File(root, "usr/bin").apply { mkdirs() }
            val binDir = File(root, "bin").apply { mkdirs() }
            File(binDir, "dash").writeText("binary")
            File(root, "var/lib/dpkg").mkdirs()
            val dpkgStatus = File(root, "var/lib/dpkg/status")
            dpkgStatus.writeText("Package: dash\nStatus: install ok installed\n")

            // Absolute guest symlink (must be converted to relative) + host symlink (must stay untouched).
            val shLink = File(usrBin, "sh").toPath()
            val mtabLink = File(root, "etc/mtab").apply { parentFile?.mkdirs() }.toPath()
            Files.createSymbolicLink(shLink, File("/bin/dash").toPath())
            Files.createSymbolicLink(mtabLink, File("/proc/self/mounts").toPath())

            val firstCount = NativeGuest.relinkAbsoluteSymlinks(root)
            assertEquals(1, firstCount)
            assertEquals("../../bin/dash", Files.readSymbolicLink(shLink).toString())
            assertEquals("/proc/self/mounts", Files.readSymbolicLink(mtabLink).toString())

            // Cached when dpkg/status is unchanged.
            assertEquals(0, NativeGuest.relinkAbsoluteSymlinks(root))

            // Simulate apt-get installing a new package with a new absolute symlink.
            val awkLink = File(usrBin, "awk").toPath()
            Files.createSymbolicLink(awkLink, File("/usr/bin/mawk").toPath())
            dpkgStatus.appendText("\nPackage: mawk\nStatus: install ok installed\n")
            assertTrue(dpkgStatus.setLastModified(dpkgStatus.lastModified() + 5000L))

            val secondCount = NativeGuest.relinkAbsoluteSymlinks(root)
            assertEquals(1, secondCount)
            assertEquals("mawk", Files.readSymbolicLink(awkLink).toString())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stagesNameServiceSymlinkAndResolvesUnpackedLocalesSafely() {
        val root = Files.createTempDirectory("dl-native-nss-locale").toFile()
        try {
            val hook = File(root, NativeGuest.HOOK_REL_PATH).apply { parentFile?.mkdirs() }
            hook.writeText("fake-hook")

            NativeGuest.prepareNameService(root)
            val nss = File(root, "usr/lib/libnss_droiddeck_android.so.2").toPath()
            assertTrue(Files.isSymbolicLink(nss))
            assertEquals("libddnatv-hook.so", Files.readSymbolicLink(nss).toString())

            // Before any unpacked locale exists, falls back cleanly to C.UTF-8.
            assertEquals("C.UTF-8", NativeGuest.resolveAvailableNativeLocale(root, "fr_FR.UTF-8"))

            // With unpacked en_US.utf8 present, falls back to en_US.UTF-8 until fr_FR.utf8 is generated.
            File(root, "usr/lib/locale/en_US.utf8/LC_CTYPE").apply { parentFile?.mkdirs(); writeText("ok") }
            assertEquals("en_US.UTF-8", NativeGuest.resolveAvailableNativeLocale(root, "fr_FR.UTF-8"))

            // Once unpacked fr_FR.utf8 exists, resolves fr_FR.UTF-8 directly.
            File(root, "usr/lib/locale/fr_FR.utf8/LC_CTYPE").apply { parentFile?.mkdirs(); writeText("ok") }
            assertEquals("fr_FR.UTF-8", NativeGuest.resolveAvailableNativeLocale(root, "fr_FR.UTF-8"))
        } finally {
            root.deleteRecursively()
        }
    }
}
