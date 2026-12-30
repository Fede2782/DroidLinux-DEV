/*
 * DroidLinux - Unit tests for PackageUpdateManager (app-update detection, full-upgrade
 * vs custom-only modes, post-upgrade NativeGuest re-patch, failure stamp safety, and
 * curated Ubuntu package list hygiene).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PackageUpdateManagerTest {
    private class InMemoryStampStore(
        private var lastCode: Long = 0L,
        private var pending: Boolean = false,
    ) : UpdateStampStore {
        override fun getLastSyncedAppVersionCode(): Long = lastCode
        override fun setLastSyncedAppVersionCode(versionCode: Long) { lastCode = versionCode }
        override fun isPendingCustomUpgrade(): Boolean = pending
        override fun setPendingCustomUpgrade(pending: Boolean) { this.pending = pending }
    }

    private fun sampleManifest(code: Long) = AptRepoManifest(
        schemaVersion = 1,
        appVersionCode = code,
        appVersionName = "0.1.$code",
        mesaVersion = "26.0.0-0ubuntu1+droidlinux$code",
        kwinVersion = "4:6.3.0-0ubuntu1+droidlinux$code",
        generatedAtUtc = "2026-12-30T00:00:00Z",
        packages = listOf(
            AptDebEntry("droidlinux-runtime", "1.0+droidlinux$code", "droidlinux-runtime.deb", 100, "a".repeat(64)),
            AptDebEntry("mesa-vulkan-drivers", "26.0.0-0ubuntu1+droidlinux$code", "mesa.deb", 200, "b".repeat(64)),
        ),
    )

    @Test
    fun fullUpgradeRunsAptSequenceRepatchesRuntimeAndUpdatesVersionStamp() {
        val tmp = Files.createTempDirectory("dl-upd-ok").toFile()
        try {
            val stamps = InMemoryStampStore(lastCode = 100L)
            val ranCommands = mutableListOf<String>()
            var repatched = false

            val runner = object : GuestAptCommandRunner {
                override fun runRootShell(command: String, env: Map<String, String>, onLine: (String) -> Unit): Int {
                    assertEquals("noninteractive", env["DEBIAN_FRONTEND"])
                    assertEquals("root", env["DDNATV_BECOME"])
                    ranCommands += command
                    onLine("ok: $command")
                    return 0
                }
            }

            val manager = PackageUpdateManager(
                rootfsDir = tmp,
                stampStore = stamps,
                commandRunner = runner,
                syncRepo = { AptSyncResult.Synced(sampleManifest(101L), 5) },
                postUpgradeRepatch = { repatched = true },
            )

            assertTrue(manager.isAppUpgradePending(101L))
            val streamed = mutableListOf<String>()
            val result = manager.runUpdate(
                mode = PackageUpdateMode.FULL_SYSTEM_UPGRADE,
                currentAppVersionCode = 101L,
                sessionActive = true,
                onLogLine = { streamed += it },
            )

            assertTrue(result is PackageUpdateState.Succeeded)
            val ok = result as PackageUpdateState.Succeeded
            assertEquals("26.0.0-0ubuntu1+droidlinux101", ok.mesaVersion)
            assertEquals(2, ok.syncedPackages)
            assertTrue(ok.restartRecommended)
            assertTrue(repatched)
            assertFalse(manager.isAppUpgradePending(101L))
            assertEquals(101L, stamps.getLastSyncedAppVersionCode())
            assertEquals(3, ranCommands.size)
            assertEquals("apt-get update", ranCommands[0])
            assertTrue(ranCommands[1].startsWith("apt-get full-upgrade -y"))
            assertEquals("apt-get autoremove -y && apt-get clean", ranCommands[2])
            assertTrue(streamed.isNotEmpty())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun customOnlyModeTargetsManifestPackagesAndFailureDoesNotBumpStamp() {
        val tmp = Files.createTempDirectory("dl-upd-fail").toFile()
        try {
            val stamps = InMemoryStampStore(lastCode = 100L)
            val ranCommands = mutableListOf<String>()
            var repatched = false

            val runner = object : GuestAptCommandRunner {
                override fun runRootShell(command: String, env: Map<String, String>, onLine: (String) -> Unit): Int {
                    ranCommands += command
                    return if (command.contains("--only-upgrade")) 100 else 0
                }
            }

            val manager = PackageUpdateManager(
                rootfsDir = tmp,
                stampStore = stamps,
                commandRunner = runner,
                syncRepo = { AptSyncResult.Synced(sampleManifest(102L), 5) },
                postUpgradeRepatch = { repatched = true },
            )

            val result = manager.runUpdate(
                mode = PackageUpdateMode.CUSTOM_PACKAGES_ONLY,
                currentAppVersionCode = 102L,
            )

            assertTrue(result is PackageUpdateState.Failed)
            assertFalse(repatched)
            assertEquals(100L, stamps.getLastSyncedAppVersionCode())
            assertTrue(manager.isAppUpgradePending(102L))
            assertTrue(ranCommands[1].contains("apt-get install --only-upgrade -y"))
            assertTrue(ranCommands[1].contains("mesa-vulkan-drivers"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun curatedUbuntuPackageListsExcludeGamingAndVrBloat() {
        val candidates = listOf(File("tools/ubuntu"), File("../tools/ubuntu"))
        val ubuntuDir = candidates.first { it.isDirectory }
        val allPkgs = (
            File(ubuntuDir, "packages-runtime.txt").readLines() +
                File(ubuntuDir, "packages-desktop.txt").readLines()
            )
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toSet()

        assertTrue(allPkgs.contains("plasma-desktop"))
        assertTrue(allPkgs.contains("kwin-wayland"))
        assertTrue(allPkgs.contains("firefox"))
        assertTrue(allPkgs.contains("pipewire"))
        assertTrue(allPkgs.contains("wireplumber"))

        val forbidden = listOf("steam", "gamescope", "libopenvr-api2", "kmahjongg", "kmines", "ksudoku", "kpat")
        for (pkg in forbidden) {
            assertFalse("Unexpected gaming/VR bloat package: $pkg", allPkgs.contains(pkg))
        }
    }

    @Test
    fun containerEngineSupportsPodmanFedoraSeLinuxAndQualifiedUbuntuImage() {
        val candidates = listOf(File("tools/container_engine.sh"), File("../tools/container_engine.sh"))
        val script = candidates.first { it.isFile }.readText()
        assertTrue(script.contains("podman"))
        assertTrue(script.contains("docker"))
        assertTrue(script.contains("docker.io/library/ubuntu:26.04"))
        assertTrue(script.contains("--security-opt label=disable"))
        assertTrue(script.contains("qemu-user-static-aarch64"))
    }

    @Test
    fun debBuilderFailsFastOnPatchErrorsAndReadsVersionsDynamically() {
        val candidates = listOf(File("tools/ubuntu/build-debs.sh"), File("../tools/ubuntu/build-debs.sh"))
        val script = candidates.first { it.isFile }.readText()
        assertTrue(script.contains("apply_patch_strict()"))
        assertFalse("build-debs.sh must never silently ignore patch failures", script.contains("patch -p1 --forward < \"\$p\" || true"))
        assertTrue(script.contains("--force-distribution"))
        assertTrue(script.contains("detected_mesa"))
        assertTrue(script.contains("*-dbgsym_*"))
    }

    @Test
    fun githubWorkflowsCoverCiFullArm64BuildAndNightlyReleases() {
        val ciCandidates = listOf(File(".github/workflows/ci.yml"), File("../.github/workflows/ci.yml"))
        val nightlyCandidates = listOf(
            File(".github/workflows/nightly-release.yml"),
            File("../.github/workflows/nightly-release.yml"),
        )
        val ci = ciCandidates.first { it.isFile }.readText()
        val nightly = nightlyCandidates.first { it.isFile }.readText()

        assertTrue(ci.contains("build_all.sh --smoke --stage-assets --variant debug"))
        assertFalse("CI must not pollute overlay dir with __pycache__ via py_compile", ci.contains("py_compile"))
        assertTrue(nightly.contains("branches:\n      - main"))
        assertTrue(nightly.contains("cancel-in-progress: true"))
        assertTrue(nightly.contains("schedule:"))
        assertTrue(nightly.contains("ubuntu-24.04-arm"))
        assertTrue(nightly.contains("tools/ubuntu/build-debs.sh"))
        assertTrue(nightly.contains("tools/ubuntu/build.sh"))
        assertTrue(nightly.contains("tools/check_apk_assets.py"))
        assertTrue(nightly.contains("gh release create"))
        assertTrue(nightly.contains("MaliBridge by ASEbrahim"))
    }
}
