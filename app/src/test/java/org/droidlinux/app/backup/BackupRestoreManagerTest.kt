/*
 * DroidLinux - Round-trip & security unit tests for BackupRestoreManager (.dlbak):
 *  - Mode 1 (FULL) unencrypted & Argon2id + chunked AES-256-GCM encrypted
 *  - Mode 2 (USERDATA_PKGS) onto a fresh rootfs + user package list replay
 *  - Wrong passphrase rejection, ciphertext tampering, header AAD tampering,
 *    stream truncation, and unencrypted SHA-256 corruption detection
 *  - Passphrase zeroization & atomic restore safety (existing rootfs preserved on failure)
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class BackupRestoreManagerTest {
    private fun sampleSettings() = BackupSettingsSnapshot(
        username = "ada",
        fullName = "Ada Lovelace",
        sudoPasswordRequired = false,
        gpuBackend = "hybrid_malibridge_panvk",
        executionEngine = "native",
        audioLatencyMode = "standard",
        micEnabled = true,
        cameraEnabled = true,
        cameraLens = "front",
        cameraProfile = "1080p30",
        v4l2ShimEnabled = true,
        touchMode = "direct_touch",
        desktopScalePercent = 150,
        floatingOverlayVisible = true,
        themeMode = "dark",
        autoUpgradeOnAppUpdate = true,
    )

    private fun buildSampleRootfs(root: File, largePayloadBytes: ByteArray = ByteArray(0)) {
        File(root, "home/ada/Documents").mkdirs()
        File(root, "home/ada/Documents/notes.txt").writeText("Hello Ubuntu 26.04 + KDE Plasma 6!\n")
        if (largePayloadBytes.isNotEmpty()) {
            File(root, "home/ada/Documents/blob.bin").writeBytes(largePayloadBytes)
        }
        File(root, "home/ada/.cache").mkdirs()
        File(root, "home/ada/.cache/transient.tmp").writeText("should be excluded")

        File(root, "home/ada/.local/share/droidlinux/apt").mkdirs()
        File(root, "home/ada/.local/share/droidlinux/apt/packages.txt").writeText("git\nneovim\nripgrep\n")

        File(root, "etc/droidlinux").mkdirs()
        File(root, "etc/droidlinux/user.conf").writeText("USER=ada\nHOME=/home/ada\n")
        File(root, "etc/droidlinux/sudo-policy").writeText("require_password=0\n")
        File(root, "etc/apt/sources.list.d").mkdirs()
        File(root, "etc/apt/sources.list.d/custom.list").writeText("deb https://example.org/apt resolute main\n")
        File(root, "etc/passwd").writeText("ada:x:1000:1000:Ada Lovelace:/home/ada:/bin/bash\n")
        File(root, "etc/shadow").writeText("ada:\$6\$salt\$hash:19900:0:99999:7:::\n")

        File(root, "usr/bin").mkdirs()
        File(root, "usr/bin/system-tool").writeText("#!/bin/sh\necho ok\n")
        Files.createSymbolicLink(
            File(root, "home/ada/latest-notes").toPath(),
            Path.of("Documents/notes.txt"),
        )

        // Transient paths that MUST be excluded from FULL backups
        File(root, "proc").mkdirs()
        File(root, "proc/stat").writeText("cpu 0 0 0 0\n")
        File(root, "var/cache/apt/archives").mkdirs()
        File(root, "var/cache/apt/archives/cached.deb").writeText("deb-cache")
    }

    @Test
    fun fullModeUnencryptedRoundTripPreservesFilesSymlinksAndExcludesTransients() {
        val tmp = Files.createTempDirectory("dlbak-full-plain").toFile()
        try {
            val srcRoot = File(tmp, "src-rootfs").apply { mkdirs() }
            buildSampleRootfs(srcRoot)

            val out = ByteArrayOutputStream()
            val backupRes = BackupRestoreManager.createBackup(
                rootfsDir = srcRoot,
                mode = BackupMode.FULL,
                settings = sampleSettings(),
                appVersionCode = 105L,
                outputStream = out,
                encrypted = false,
            )
            val dlbakBytes = out.toByteArray()
            assertFalse(backupRes.encrypted)
            assertEquals(BackupMode.FULL, backupRes.mode)

            val inspected = BackupRestoreManager.inspectHeader(ByteArrayInputStream(dlbakBytes))
            assertEquals(BackupMode.FULL, inspected.mode)
            assertFalse(inspected.encrypted)
            assertEquals("ada", inspected.username)

            val dstRoot = File(tmp, "dst-rootfs").apply { mkdirs() }
            File(dstRoot, "stale-old-file").writeText("should be replaced")
            var repatched = false
            val restoreRes = BackupRestoreManager.restoreBackup(
                inputStream = ByteArrayInputStream(dlbakBytes),
                rootfsDir = dstRoot,
                onPostRestoreRepatch = { repatched = true },
            )

            assertTrue(repatched)
            assertEquals(sampleSettings(), restoreRes.settings)
            assertEquals("Hello Ubuntu 26.04 + KDE Plasma 6!\n", File(dstRoot, "home/ada/Documents/notes.txt").readText())
            assertEquals("#!/bin/sh\necho ok\n", File(dstRoot, "usr/bin/system-tool").readText())
            assertTrue(Files.isSymbolicLink(File(dstRoot, "home/ada/latest-notes").toPath()))
            assertEquals("Documents/notes.txt", Files.readSymbolicLink(File(dstRoot, "home/ada/latest-notes").toPath()).toString())
            assertFalse("Stale file should be removed by FULL atomic swap", File(dstRoot, "stale-old-file").exists())
            assertFalse("/proc must be excluded", File(dstRoot, "proc/stat").exists())
            assertFalse("apt archive cache must be excluded", File(dstRoot, "var/cache/apt/archives/cached.deb").exists())
            assertFalse("home .cache must be excluded", File(dstRoot, "home/ada/.cache/transient.tmp").exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun fullModeEncryptedArgon2idAes256GcmMultiChunkRoundTripAndZeroizesPassphrase() {
        val tmp = Files.createTempDirectory("dlbak-full-enc").toFile()
        try {
            val srcRoot = File(tmp, "src-rootfs").apply { mkdirs() }
            // 192 KiB pseudo-random incompressible payload to exercise multiple 64 KiB AES-GCM chunks
            val randomBlob = DlbakCrypto.randomBytes(192 * 1024)
            buildSampleRootfs(srcRoot, largePayloadBytes = randomBlob)

            val encPass = "correct-horse-battery-staple".toCharArray()
            val out = ByteArrayOutputStream()
            BackupRestoreManager.createBackup(
                rootfsDir = srcRoot,
                mode = BackupMode.FULL,
                settings = sampleSettings(),
                appVersionCode = 106L,
                outputStream = out,
                encrypted = true,
                passphrase = encPass,
                // Keep Argon2id fast in JVM CI while still exercising full RFC 9106 Argon2id
                kdfMemKiB = 8192,
                kdfIter = 2,
                kdfParallelism = 1,
            )
            // Verify passphrase buffer was zeroized
            assertTrue(encPass.all { it == '\u0000' })

            val dlbakBytes = out.toByteArray()
            val header = BackupRestoreManager.inspectHeader(ByteArrayInputStream(dlbakBytes))
            assertTrue(header.encrypted)
            assertEquals("argon2id", header.kdf?.alg)
            assertEquals("aes-256-gcm", header.cipher?.alg)

            val dstRoot = File(tmp, "dst-rootfs").apply { mkdirs() }
            val decPass = "correct-horse-battery-staple".toCharArray()
            val restoreRes = BackupRestoreManager.restoreBackup(
                inputStream = ByteArrayInputStream(dlbakBytes),
                rootfsDir = dstRoot,
                passphrase = decPass,
            )
            assertTrue(decPass.all { it == '\u0000' })
            assertTrue(restoreRes.encrypted)
            assertArrayEquals(randomBlob, File(dstRoot, "home/ada/Documents/blob.bin").readBytes())
            assertEquals(sampleSettings(), restoreRes.settings)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun userdataAndPackagesModeOverlaysFreshBaseRootfsAndReturnsPackagesToReplay() {
        val tmp = Files.createTempDirectory("dlbak-userdata").toFile()
        try {
            val srcRoot = File(tmp, "src-rootfs").apply { mkdirs() }
            buildSampleRootfs(srcRoot)

            val out = ByteArrayOutputStream()
            BackupRestoreManager.createBackup(
                rootfsDir = srcRoot,
                mode = BackupMode.USERDATA_PKGS,
                settings = sampleSettings(),
                appVersionCode = 107L,
                outputStream = out,
                encrypted = true,
                passphrase = "user-secret".toCharArray(),
                kdfMemKiB = 8192,
                kdfIter = 2,
                kdfParallelism = 1,
            )

            // Fresh base rootfs with a newer system binary that USERDATA_PKGS must preserve
            val freshRoot = File(tmp, "fresh-rootfs").apply { mkdirs() }
            File(freshRoot, "usr/bin").mkdirs()
            File(freshRoot, "usr/bin/fresh-base-tool").writeText("new-ubuntu-26.04-binary")

            val restoreRes = BackupRestoreManager.restoreBackup(
                inputStream = ByteArrayInputStream(out.toByteArray()),
                rootfsDir = freshRoot,
                passphrase = "user-secret".toCharArray(),
            )

            assertEquals(BackupMode.USERDATA_PKGS, restoreRes.mode)
            assertEquals(listOf("git", "neovim", "ripgrep"), restoreRes.userPackagesToReplay)
            assertEquals("new-ubuntu-26.04-binary", File(freshRoot, "usr/bin/fresh-base-tool").readText())
            assertFalse("USERDATA_PKGS must not pack /usr/bin", File(freshRoot, "usr/bin/system-tool").exists())
            assertEquals("Hello Ubuntu 26.04 + KDE Plasma 6!\n", File(freshRoot, "home/ada/Documents/notes.txt").readText())
            assertEquals(
                "deb https://example.org/apt resolute main\n",
                File(freshRoot, "etc/apt/sources.list.d/custom.list").readText(),
            )
            assertNotNull(restoreRes.settings)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun wrongPassphraseTamperedChunkTamperedHeaderAndTruncationAreAllRejectedSafely() {
        val tmp = Files.createTempDirectory("dlbak-tamper").toFile()
        try {
            val srcRoot = File(tmp, "src-rootfs").apply { mkdirs() }
            buildSampleRootfs(srcRoot, largePayloadBytes = DlbakCrypto.randomBytes(96 * 1024))

            val encOut = ByteArrayOutputStream()
            BackupRestoreManager.createBackup(
                rootfsDir = srcRoot,
                mode = BackupMode.FULL,
                settings = sampleSettings(),
                appVersionCode = 108L,
                outputStream = encOut,
                encrypted = true,
                passphrase = "right-pass".toCharArray(),
                kdfMemKiB = 8192,
                kdfIter = 2,
                kdfParallelism = 1,
            )
            val validEnc = encOut.toByteArray()

            // Existing live rootfs that MUST remain intact after any failed restore
            val liveRoot = File(tmp, "live-rootfs").apply { mkdirs() }
            File(liveRoot, "sentinel.txt").writeText("untouched-live-data")

            // 1. Wrong passphrase
            try {
                BackupRestoreManager.restoreBackup(
                    inputStream = ByteArrayInputStream(validEnc),
                    rootfsDir = liveRoot,
                    passphrase = "wrong-pass".toCharArray(),
                )
                fail("Expected BackupAuthenticationException for wrong passphrase")
            } catch (_: BackupAuthenticationException) {
                // expected
            }
            assertEquals("untouched-live-data", File(liveRoot, "sentinel.txt").readText())

            // 2. Corrupted ciphertext byte
            val flippedCipher = validEnc.copyOf()
            flippedCipher[flippedCipher.size - 20] = (flippedCipher[flippedCipher.size - 20].toInt() xor 0xFF).toByte()
            try {
                BackupRestoreManager.restoreBackup(
                    inputStream = ByteArrayInputStream(flippedCipher),
                    rootfsDir = liveRoot,
                    passphrase = "right-pass".toCharArray(),
                )
                fail("Expected BackupAuthenticationException for tampered ciphertext")
            } catch (_: BackupAuthenticationException) {
                // expected
            }

            // 3. Tampered Header JSON (same length, changes "ada" -> "bob" -> AAD mismatch!)
            val headerLen = java.nio.ByteBuffer.wrap(validEnc, 6, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            val headerStr = String(validEnc, 10, headerLen, Charsets.UTF_8)
            val idx = headerStr.indexOf("\"ada\"")
            assertTrue("Expected username in header JSON: $headerStr", idx >= 0)
            val tamperedHeader = validEnc.copyOf()
            tamperedHeader[10 + idx + 1] = 'b'.code.toByte()
            try {
                BackupRestoreManager.restoreBackup(
                    inputStream = ByteArrayInputStream(tamperedHeader),
                    rootfsDir = liveRoot,
                    passphrase = "right-pass".toCharArray(),
                )
                fail("Expected BackupAuthenticationException for tampered header JSON AAD")
            } catch (_: BackupAuthenticationException) {
                // expected
            }

            // 4. Truncated encrypted archive
            val truncatedEnc = validEnc.copyOf(validEnc.size - 40)
            try {
                BackupRestoreManager.restoreBackup(
                    inputStream = ByteArrayInputStream(truncatedEnc),
                    rootfsDir = liveRoot,
                    passphrase = "right-pass".toCharArray(),
                )
                fail("Expected BackupAuthenticationException for truncated encrypted archive")
            } catch (_: BackupAuthenticationException) {
                // expected
            }

            // 5. Corrupted unencrypted archive (SHA-256 trailer mismatch)
            val plainOut = ByteArrayOutputStream()
            BackupRestoreManager.createBackup(
                rootfsDir = srcRoot,
                mode = BackupMode.FULL,
                settings = sampleSettings(),
                appVersionCode = 108L,
                outputStream = plainOut,
                encrypted = false,
            )
            val corruptedPlain = plainOut.toByteArray()
            corruptedPlain[corruptedPlain.size - 1] = (corruptedPlain[corruptedPlain.size - 1].toInt() xor 0x01).toByte()
            try {
                BackupRestoreManager.restoreBackup(
                    inputStream = ByteArrayInputStream(corruptedPlain),
                    rootfsDir = liveRoot,
                )
                fail("Expected BackupAuthenticationException for corrupted unencrypted SHA-256 trailer")
            } catch (_: BackupAuthenticationException) {
                // expected
            }
            assertEquals("untouched-live-data", File(liveRoot, "sentinel.txt").readText())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
