/*
 * DroidLinux - Unit tests for AptRepoSync (manifest parsing, SHA-256 verification,
 * atomic swap, rollback on corruption, and Pin-Priority 1001 configuration).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AptRepoSyncTest {
    private fun writeMockAptRepo(dir: File, appVersionCode: Long, debBytes: ByteArray, overrideSha: String? = null) {
        dir.mkdirs()
        val debFile = File(dir, "droidlinux-runtime_1.0+droidlinux${appVersionCode}_arm64.deb")
        debFile.writeBytes(debBytes)
        val sha = overrideSha ?: AptRepoSync.sha256Hex(debFile)
        File(dir, "Packages").writeText("Package: droidlinux-runtime\nVersion: 1.0+droidlinux$appVersionCode\n")
        File(dir, "Release").writeText("Origin: DroidLinux\nSuite: resolute\n")
        File(dir, "manifest.json").writeText(
            """
            {
              "schemaVersion": 1,
              "appVersionCode": $appVersionCode,
              "appVersionName": "0.1.$appVersionCode",
              "mesaVersion": "26.0.0-0ubuntu1+droidlinux$appVersionCode",
              "kwinVersion": "4:6.3.0-0ubuntu1+droidlinux$appVersionCode",
              "generatedAtUtc": "2026-12-30T00:00:00Z",
              "packages": [
                {
                  "package": "droidlinux-runtime",
                  "version": "1.0+droidlinux$appVersionCode",
                  "filename": "${debFile.name}",
                  "size": ${debBytes.size},
                  "sha256": "$sha"
                }
              ]
            }
            """.trimIndent()
        )
    }

    @Test
    fun syncsValidRepoAtomicallyAndWritesPriority1001Pin() {
        val tmp = Files.createTempDirectory("dl-aptsync-ok").toFile()
        try {
            val src = File(tmp, "src")
            val rootfs = File(tmp, "rootfs").apply { mkdirs() }
            writeMockAptRepo(src, appVersionCode = 104, debBytes = "mock-deb-v104".toByteArray())

            val result = AptRepoSync.syncFromDirectory(src, rootfs)
            assertTrue("Expected Synced, got $result", result is AptSyncResult.Synced)
            val synced = result as AptSyncResult.Synced
            assertEquals(104L, synced.manifest.appVersionCode)
            assertEquals("26.0.0-0ubuntu1+droidlinux104", synced.manifest.mesaVersion)

            val installed = AptRepoSync.readInstalledManifest(rootfs)
            assertNotNull(installed)
            assertEquals(104L, installed!!.appVersionCode)

            val listFile = File(rootfs, "etc/apt/sources.list.d/droidlinux.list")
            val pinFile = File(rootfs, "etc/apt/preferences.d/droidlinux-built")
            assertTrue(listFile.readText().contains("file:/var/lib/droidlinux/apt ./"))
            assertTrue(pinFile.readText().contains("Pin-Priority: 1001"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun corruptDebFailsSha256AndPreservesExistingInstalledRepo() {
        val tmp = Files.createTempDirectory("dl-aptsync-corrupt").toFile()
        try {
            val srcGood = File(tmp, "src-good")
            val srcBad = File(tmp, "src-bad")
            val rootfs = File(tmp, "rootfs").apply { mkdirs() }

            writeMockAptRepo(srcGood, appVersionCode = 100, debBytes = "valid-v100".toByteArray())
            assertTrue(AptRepoSync.syncFromDirectory(srcGood, rootfs) is AptSyncResult.Synced)

            writeMockAptRepo(
                srcBad,
                appVersionCode = 101,
                debBytes = "tampered-v101".toByteArray(),
                overrideSha = "0".repeat(64),
            )
            val badResult = AptRepoSync.syncFromDirectory(srcBad, rootfs)
            assertTrue(badResult is AptSyncResult.Failed)
            assertTrue((badResult as AptSyncResult.Failed).error.contains("SHA-256 mismatch"))

            // Previous v100 repo remains intact
            val stillInstalled = AptRepoSync.readInstalledManifest(rootfs)
            assertNotNull(stillInstalled)
            assertEquals(100L, stillInstalled!!.appVersionCode)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
