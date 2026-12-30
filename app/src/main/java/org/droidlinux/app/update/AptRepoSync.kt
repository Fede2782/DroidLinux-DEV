/*
 * DroidLinux - Embedded local APT repository manifest parser & atomic SHA-256 sync.
 * Syncs assets/apt-repo/ into <rootfs>/var/lib/droidlinux/apt with Pin-Priority 1001
 * so custom Mesa, KWin, Xwayland, camera, and runtime packages upgrade seamlessly.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.update

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

data class AptDebEntry(
    val packageName: String,
    val version: String,
    val filename: String,
    val size: Long,
    val sha256: String,
)

data class AptRepoManifest(
    val schemaVersion: Int,
    val appVersionCode: Long,
    val appVersionName: String,
    val mesaVersion: String,
    val kwinVersion: String,
    val generatedAtUtc: String,
    val packages: List<AptDebEntry>,
) {
    companion object {
        fun parse(jsonText: String): AptRepoManifest {
            val obj = JSONObject(jsonText)
            val schema = obj.optInt("schemaVersion", 0)
            require(schema == 1) { "Unsupported APT manifest schemaVersion: $schema" }
            val arr = obj.optJSONArray("packages")
            val pkgs = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        add(
                            AptDebEntry(
                                packageName = item.getString("package"),
                                version = item.getString("version"),
                                filename = item.getString("filename"),
                                size = item.getLong("size"),
                                sha256 = item.getString("sha256").lowercase(),
                            )
                        )
                    }
                }
            }
            return AptRepoManifest(
                schemaVersion = schema,
                appVersionCode = obj.getLong("appVersionCode"),
                appVersionName = obj.optString("appVersionName", ""),
                mesaVersion = obj.optString("mesaVersion", ""),
                kwinVersion = obj.optString("kwinVersion", ""),
                generatedAtUtc = obj.optString("generatedAtUtc", ""),
                packages = pkgs,
            )
        }
    }
}

sealed class AptSyncResult {
    data class Synced(val manifest: AptRepoManifest, val syncedFiles: Int) : AptSyncResult()
    data class Skipped(val reason: String) : AptSyncResult()
    data class Failed(val error: String) : AptSyncResult()
}

object AptRepoSync {
    const val ASSET_APT_REPO_DIR = "apt-repo"
    const val GUEST_APT_DIR = "var/lib/droidlinux/apt"

    private const val DROIDLINUX_APT_LIST =
        "deb [trusted=yes lang=none] file:/var/lib/droidlinux/apt ./\n"

    private const val DROIDLINUX_APT_PIN =
        "Package: *\nPin: version /\\+droidlinux/\nPin-Priority: 1001\n"

    /**
     * Syncs a staged APT repository directory (extracted from APK assets or a local test directory)
     * into `<rootfs>/var/lib/droidlinux/apt`, verifying every `.deb` SHA-256 against `manifest.json`
     * before atomically swapping `apt.new` -> `apt`.
     */
    fun syncFromDirectory(sourceDir: File, rootfsDir: File): AptSyncResult {
        val manifestFile = File(sourceDir, "manifest.json")
        if (!manifestFile.isFile) {
            return AptSyncResult.Skipped("No bundled APT repo manifest at ${manifestFile.absolutePath}")
        }

        val manifest = runCatching {
            AptRepoManifest.parse(manifestFile.readText(StandardCharsets.UTF_8))
        }.getOrElse { err ->
            return AptSyncResult.Failed("Invalid APT manifest: ${err.message}")
        }

        for (requiredMeta in listOf("Packages", "Release")) {
            if (!File(sourceDir, requiredMeta).isFile) {
                return AptSyncResult.Failed("Bundled APT repo missing $requiredMeta")
            }
        }

        val targetDir = File(rootfsDir, GUEST_APT_DIR)
        val stagingDir = File(targetDir.parentFile!!, "apt.new")
        val backupDir = File(targetDir.parentFile!!, "apt.prev")
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        var copiedCount = 0
        try {
            // Copy metadata files
            for (meta in listOf("manifest.json", "Packages", "Release")) {
                Files.copy(
                    File(sourceDir, meta).toPath(),
                    File(stagingDir, meta).toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                copiedCount++
            }

            // Copy & SHA-256 verify every .deb listed in manifest.json
            for (pkg in manifest.packages) {
                val srcDeb = File(sourceDir, pkg.filename)
                if (!srcDeb.isFile) {
                    stagingDir.deleteRecursively()
                    return AptSyncResult.Failed("Missing .deb referenced by manifest: ${pkg.filename}")
                }
                val dstDeb = File(stagingDir, pkg.filename)
                Files.copy(srcDeb.toPath(), dstDeb.toPath(), StandardCopyOption.REPLACE_EXISTING)
                val actualSha = sha256Hex(dstDeb)
                if (actualSha != pkg.sha256) {
                    stagingDir.deleteRecursively()
                    return AptSyncResult.Failed(
                        "SHA-256 mismatch for ${pkg.filename}: expected ${pkg.sha256}, got $actualSha"
                    )
                }
                copiedCount++
            }

            // Atomic directory swap (apt -> apt.prev, apt.new -> apt, delete apt.prev)
            backupDir.deleteRecursively()
            if (targetDir.exists()) {
                if (!targetDir.renameTo(backupDir)) {
                    stagingDir.deleteRecursively()
                    return AptSyncResult.Failed("Could not rotate existing ${targetDir.absolutePath}")
                }
            }
            if (!stagingDir.renameTo(targetDir)) {
                if (backupDir.exists()) backupDir.renameTo(targetDir)
                stagingDir.deleteRecursively()
                return AptSyncResult.Failed("Could not swap staged APT repo into ${targetDir.absolutePath}")
            }
            backupDir.deleteRecursively()

            ensureGuestAptConfig(rootfsDir)
            return AptSyncResult.Synced(manifest, copiedCount)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            return AptSyncResult.Failed("APT sync I/O failure: ${t.message}")
        }
    }

    /**
     * Extracts bundled files from `assets/apt-repo/` into a temp directory and runs [syncFromDirectory].
     */
    fun syncFromApkAssets(context: Context, rootfsDir: File): AptSyncResult {
        val assetList = runCatching { context.assets.list(ASSET_APT_REPO_DIR) }.getOrNull()
        if (assetList.isNullOrEmpty()) {
            return AptSyncResult.Skipped("APK contains no assets/$ASSET_APT_REPO_DIR entries")
        }

        val tmpExtract = File(context.cacheDir, "apt-repo-extract").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            for (name in assetList) {
                context.assets.open("$ASSET_APT_REPO_DIR/$name").use { input ->
                    File(tmpExtract, name).outputStream().use { out ->
                        input.copyTo(out)
                    }
                }
            }
            syncFromDirectory(tmpExtract, rootfsDir)
        } catch (t: Throwable) {
            AptSyncResult.Failed("Failed extracting assets/$ASSET_APT_REPO_DIR: ${t.message}")
        } finally {
            tmpExtract.deleteRecursively()
        }
    }

    fun ensureGuestAptConfig(rootfsDir: File) {
        val sourcesDir = File(rootfsDir, "etc/apt/sources.list.d").apply { mkdirs() }
        File(sourcesDir, "droidlinux.list").writeText(DROIDLINUX_APT_LIST, StandardCharsets.UTF_8)

        val prefsDir = File(rootfsDir, "etc/apt/preferences.d").apply { mkdirs() }
        File(prefsDir, "droidlinux-built").writeText(DROIDLINUX_APT_PIN, StandardCharsets.UTF_8)
    }

    fun readInstalledManifest(rootfsDir: File): AptRepoManifest? {
        val f = File(rootfsDir, "$GUEST_APT_DIR/manifest.json")
        if (!f.isFile) return null
        return runCatching { AptRepoManifest.parse(f.readText(StandardCharsets.UTF_8)) }.getOrNull()
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
