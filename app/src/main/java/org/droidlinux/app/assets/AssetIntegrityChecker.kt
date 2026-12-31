// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.assets

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Severity classification for a missing or corrupted runtime package artifact.
 */
enum class AssetIssueSeverity {
    /** Blocks Linux setup or terminal execution cleanly without crashing. */
    REQUIRED,

    /** Optional subsystem missing; feature is disabled with a clear warning. */
    OPTIONAL,
}

/**
 * Single verified artifact entry shown in Setup, Settings Diagnostics, or MissingAssetsScreen.
 */
data class AssetItemStatus(
    val id: String,
    val displayName: String,
    val expectedPath: String,
    val present: Boolean,
    val severity: AssetIssueSeverity,
    val detail: String,
    val expectedSha256: String? = null,
    val sizeBytes: Long? = null,
)

/**
 * Complete Milestone 1 asset verification report produced by [AssetIntegrityChecker].
 */
data class AssetCheckReport(
    val items: List<AssetItemStatus>,
    val rootfsArchiveName: String = DEFAULT_ROOTFS_ARCHIVE,
    val rootfsExpectedSha256: String? = null,
    val rootfsExpectedSizeBytes: Long? = null,
    val rootfsInstalledOnDisk: Boolean = false,
) {
    /** Missing or corrupt items that prevent starting Linux. */
    val missingRequired: List<AssetItemStatus>
        get() = items.filter { !it.present && it.severity == AssetIssueSeverity.REQUIRED }

    /** Missing optional components (e.g., PRoot fallback binaries). */
    val missingOptional: List<AssetItemStatus>
        get() = items.filter { !it.present && it.severity == AssetIssueSeverity.OPTIONAL }

    /** True when every required Milestone 1 runtime artifact is available. */
    val isReadyToRun: Boolean
        get() = missingRequired.isEmpty()

    /** True when optional PRoot fallback binaries are packaged in nativeLibraryDir. */
    val hasProotFallback: Boolean
        get() = items.firstOrNull { it.id == "proot_fallback" }?.present == true

    companion object {
        const val DEFAULT_ROOTFS_ARCHIVE = "ubuntu-26.04-base-arm64.tar.zst"
        const val MILESTONE_1_BUILD_CMD = "packages/build-packages.sh --milestone 1 --stage-for-gradle"
    }
}

/**
 * Input snapshot used by [AssetIntegrityChecker.evaluateInventory] so asset verification
 * rules can be thoroughly unit-tested on the JVM without Android instrumentation.
 */
data class AssetInventorySnapshot(
    val hasDdExecBinary: Boolean,
    val hasRootfsInstalledOnDisk: Boolean,
    val rootfsManifestJson: String?,
    val rootfsAssetExists: (archiveName: String) -> Boolean,
    val hasNativeHookAsset: Boolean,
    val hasNativeHookInstalledOnDisk: Boolean,
    val hasProotBinary: Boolean,
    val hasProotLoaderBinary: Boolean,
)

/**
 * Validates required and optional Milestone 1 runtime artifacts before Setup or Session launch.
 *
 * When a developer builds a debug APK without staging `packages/rootfs/` or `packages/nativeguest/`,
 * this checker produces a structured report so the UI can warn cleanly and stop launch rather
 * than throwing an unhandled exception.
 */
object AssetIntegrityChecker {
    const val ROOTFS_ASSET_DIR = "rootfs"
    const val ROOTFS_MANIFEST_ASSET = "rootfs/manifest.json"
    const val NATIVE_HOOK_ASSET = "nativeguest/libddnatv-hook.so"

    /**
     * Inspect APK assets, extracted nativeLibraryDir binaries, and on-disk rootfs state.
     */
    fun check(context: Context, rootDir: File): AssetCheckReport {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val hasDdExec = File(nativeDir, "libddexec.so").isFile
        val hasProot = File(nativeDir, "libproot.so").isFile
        val hasProotLoader = File(nativeDir, "libproot-loader.so").isFile

        val rootfsInstalled = File(rootDir, "usr/bin/bash").isFile || File(rootDir, "bin/bash").isFile
        val hookInstalled = File(rootDir, "usr/lib/libddnatv-hook.so").isFile

        val manifestJson = readAssetTextOrNull(context, ROOTFS_MANIFEST_ASSET)
        val hasNativeHookAsset = assetExists(context, NATIVE_HOOK_ASSET)

        val snapshot = AssetInventorySnapshot(
            hasDdExecBinary = hasDdExec,
            hasRootfsInstalledOnDisk = rootfsInstalled,
            rootfsManifestJson = manifestJson,
            rootfsAssetExists = { archiveName -> assetExists(context, "$ROOTFS_ASSET_DIR/$archiveName") },
            hasNativeHookAsset = hasNativeHookAsset,
            hasNativeHookInstalledOnDisk = hookInstalled,
            hasProotBinary = hasProot,
            hasProotLoaderBinary = hasProotLoader,
        )
        return evaluateInventory(snapshot)
    }

    /**
     * Pure deterministic evaluator turning an [AssetInventorySnapshot] into an [AssetCheckReport].
     */
    fun evaluateInventory(snapshot: AssetInventorySnapshot): AssetCheckReport {
        val items = mutableListOf<AssetItemStatus>()

        // 1. libddexec.so is mandatory on Android 15-17 (targetSdk >= 29 noexec bypass).
        items += AssetItemStatus(
            id = "ddexec",
            displayName = "ELF Execution Loader (libddexec.so)",
            expectedPath = "jniLibs/arm64-v8a/libddexec.so",
            present = snapshot.hasDdExecBinary,
            severity = AssetIssueSeverity.REQUIRED,
            detail = if (snapshot.hasDdExecBinary) {
                "Ready (16 KiB aligned static PIE loader)"
            } else {
                "Missing from nativeLibraryDir. Rebuild native NDK targets."
            },
        )

        // 2. Ubuntu 26.04 LTS base rootfs (either already extracted on disk or staged in APK assets).
        var archiveName = AssetCheckReport.DEFAULT_ROOTFS_ARCHIVE
        var expectedSha: String? = null
        var expectedSize: Long? = null
        var manifestValid = false
        var manifestDetail = "Missing assets/$ROOTFS_MANIFEST_ASSET"

        if (snapshot.rootfsManifestJson != null) {
            val parsed = parseRootfsManifest(snapshot.rootfsManifestJson)
            if (parsed != null) {
                archiveName = parsed.archive
                expectedSha = parsed.sha256
                expectedSize = parsed.sizeBytes
                manifestValid = true
                manifestDetail = "Manifest valid (${parsed.distro}, ${parsed.archive})"
            } else {
                manifestDetail = "Corrupted or invalid JSON in assets/$ROOTFS_MANIFEST_ASSET"
            }
        }

        val archiveInAssets = manifestValid && snapshot.rootfsAssetExists(archiveName)
        val rootfsAvailable = snapshot.hasRootfsInstalledOnDisk || archiveInAssets
        val rootfsDetail = when {
            snapshot.hasRootfsInstalledOnDisk -> "Extracted and ready on device storage"
            archiveInAssets -> "Staged in APK ($archiveName)"
            manifestValid -> "Archive missing: assets/$ROOTFS_ASSET_DIR/$archiveName"
            else -> manifestDetail
        }

        items += AssetItemStatus(
            id = "rootfs",
            displayName = "Ubuntu 26.04 LTS Rootfs",
            expectedPath = "assets/$ROOTFS_ASSET_DIR/$archiveName",
            present = rootfsAvailable,
            severity = AssetIssueSeverity.REQUIRED,
            detail = rootfsDetail,
            expectedSha256 = expectedSha,
            sizeBytes = expectedSize,
        )

        // 3. Execution engine: Native Userland hook (preferred) or PRoot fallback.
        val hasNativeHook = snapshot.hasNativeHookAsset || snapshot.hasNativeHookInstalledOnDisk
        val hasProot = snapshot.hasProotBinary && snapshot.hasProotLoaderBinary
        val nativeHookSeverity = if (hasProot) AssetIssueSeverity.OPTIONAL else AssetIssueSeverity.REQUIRED

        items += AssetItemStatus(
            id = "native_hook",
            displayName = "Native Userland Hook (libddnatv-hook.so)",
            expectedPath = "assets/$NATIVE_HOOK_ASSET",
            present = hasNativeHook,
            severity = nativeHookSeverity,
            detail = when {
                snapshot.hasNativeHookInstalledOnDisk -> "Staged in guest /usr/lib/libddnatv-hook.so"
                snapshot.hasNativeHookAsset -> "Bundled in APK assets"
                hasProot -> "Not bundled; PRoot fallback will be used"
                else -> "Missing. Run packages/nativeguest/build.sh to enable Native Userland."
            },
        )

        // 4. Optional PRoot fallback engine.
        items += AssetItemStatus(
            id = "proot_fallback",
            displayName = "PRoot Fallback Engine",
            expectedPath = "jniLibs/arm64-v8a/libproot.so + libproot-loader.so",
            present = hasProot,
            severity = AssetIssueSeverity.OPTIONAL,
            detail = if (hasProot) {
                "Available as fallback execution engine in Settings"
            } else {
                "Not bundled (optional; Native Userland is primary)"
            },
        )

        return AssetCheckReport(
            items = items,
            rootfsArchiveName = archiveName,
            rootfsExpectedSha256 = expectedSha,
            rootfsExpectedSizeBytes = expectedSize,
            rootfsInstalledOnDisk = snapshot.hasRootfsInstalledOnDisk,
        )
    }

    /**
     * Compute lowercase hexadecimal SHA-256 of an [InputStream] without closing it.
     */
    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private data class RootfsManifest(
        val distro: String,
        val archive: String,
        val sha256: String,
        val sizeBytes: Long,
    )

    private fun parseRootfsManifest(rawJson: String): RootfsManifest? {
        return try {
            val obj = JSONObject(rawJson)
            val archive = obj.optString("archive", "").trim()
            val sha256 = obj.optString("sha256", "").trim().lowercase()
            val sizeBytes = obj.optLong("sizeBytes", -1L)
            val distro = obj.optString("distro", "ubuntu-26.04-arm64")
            if (archive.isEmpty() || !SHA256_REGEX.matches(sha256) || sizeBytes <= 0L) {
                null
            } else {
                RootfsManifest(distro = distro, archive = archive, sha256 = sha256, sizeBytes = sizeBytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readAssetTextOrNull(context: Context, assetPath: String): String? {
        return try {
            context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    private fun assetExists(context: Context, assetPath: String): Boolean {
        return try {
            context.assets.open(assetPath).use { true }
        } catch (_: Exception) {
            false
        }
    }

    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
}
