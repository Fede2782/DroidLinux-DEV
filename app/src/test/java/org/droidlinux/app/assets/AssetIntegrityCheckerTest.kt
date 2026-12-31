// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.assets

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssetIntegrityCheckerTest {
    private val validManifest = """
        {
          "schemaVersion": 1,
          "package": "rootfs",
          "distro": "ubuntu-26.04.1-arm64",
          "archive": "ubuntu-26.04-base-arm64.tar.zst",
          "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
          "sizeBytes": 12345678
        }
    """.trimIndent()

    @Test
    fun readyWhenAllRequiredMilestone1AssetsPresent() {
        val report = AssetIntegrityChecker.evaluateInventory(
            AssetInventorySnapshot(
                hasDdExecBinary = true,
                hasRootfsInstalledOnDisk = false,
                rootfsManifestJson = validManifest,
                rootfsAssetExists = { it == "ubuntu-26.04-base-arm64.tar.zst" },
                hasNativeHookAsset = true,
                hasNativeHookInstalledOnDisk = false,
                hasProotBinary = false,
                hasProotLoaderBinary = false,
            ),
        )
        assertTrue(report.isReadyToRun)
        assertTrue(report.missingRequired.isEmpty())
        assertEquals(1, report.missingOptional.size)
        assertFalse(report.hasProotFallback)
    }

    @Test
    fun blocksGracefullyWhenRootfsAndHookMissingInUnstagedDebugBuild() {
        val report = AssetIntegrityChecker.evaluateInventory(
            AssetInventorySnapshot(
                hasDdExecBinary = true,
                hasRootfsInstalledOnDisk = false,
                rootfsManifestJson = null,
                rootfsAssetExists = { false },
                hasNativeHookAsset = false,
                hasNativeHookInstalledOnDisk = false,
                hasProotBinary = false,
                hasProotLoaderBinary = false,
            ),
        )
        assertFalse(report.isReadyToRun)
        assertEquals(setOf("rootfs", "native_hook"), report.missingRequired.map { it.id }.toSet())
    }

    @Test
    fun rejectsCorruptedManifestJsonGracefully() {
        val report = AssetIntegrityChecker.evaluateInventory(
            AssetInventorySnapshot(
                hasDdExecBinary = true,
                hasRootfsInstalledOnDisk = false,
                rootfsManifestJson = """{"archive":"bad.tar.zst","sha256":"not-a-sha","sizeBytes":0}""",
                rootfsAssetExists = { true },
                hasNativeHookAsset = true,
                hasNativeHookInstalledOnDisk = false,
                hasProotBinary = true,
                hasProotLoaderBinary = true,
            ),
        )
        assertFalse(report.isReadyToRun)
        assertTrue(report.missingRequired.any { it.id == "rootfs" })
        assertTrue(report.hasProotFallback)
    }

    @Test
    fun readyWhenAlreadyExtractedOnDiskEvenWithoutBundledTarball() {
        val report = AssetIntegrityChecker.evaluateInventory(
            AssetInventorySnapshot(
                hasDdExecBinary = true,
                hasRootfsInstalledOnDisk = true,
                rootfsManifestJson = null,
                rootfsAssetExists = { false },
                hasNativeHookAsset = false,
                hasNativeHookInstalledOnDisk = true,
                hasProotBinary = false,
                hasProotLoaderBinary = false,
            ),
        )
        assertTrue(report.isReadyToRun)
        assertTrue(report.rootfsInstalledOnDisk)
    }
}
