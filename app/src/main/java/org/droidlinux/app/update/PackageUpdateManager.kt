/*
 * DroidLinux - App-Update & On-Demand APT Package Updater.
 * Handles APK upgrade detection (longVersionCode vs stored stamp), atomic embedded
 * APT repository sync, elevated `apt-get update && apt-get full-upgrade -y` with live
 * streaming log output, and mandatory post-upgrade NativeGuest.prepare() re-patching.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.update

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.droidlinux.app.prefs.SetupPrefs
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.NativeGuest
import java.io.File

enum class PackageUpdateMode {
    FULL_SYSTEM_UPGRADE,
    CUSTOM_PACKAGES_ONLY,
}

enum class UpdatePhase(val label: String) {
    SYNCING_REPO("Syncing bundled custom packages"),
    APT_UPDATE("Refreshing APT package lists"),
    APT_UPGRADE("Upgrading Mesa, KDE Plasma 6 & Ubuntu packages"),
    CLEANUP("Cleaning unused packages & caches"),
    REPATCHING_RUNTIME("Re-patching guest runtime ELF hooks"),
}

sealed class PackageUpdateState {
    data object Idle : PackageUpdateState()
    data class Running(
        val phase: UpdatePhase,
        val progress: Float,
        val logLines: List<String>,
    ) : PackageUpdateState()

    data class Succeeded(
        val mesaVersion: String,
        val syncedPackages: Int,
        val restartRecommended: Boolean,
        val logLines: List<String>,
    ) : PackageUpdateState()

    data class Failed(
        val error: String,
        val logLines: List<String>,
    ) : PackageUpdateState()
}

/**
 * Abstraction for executing elevated root commands inside the guest rootfs, allowing
 * full JVM unit testing of the package upgrade sequence without an Android device.
 */
interface GuestAptCommandRunner {
    fun runRootShell(
        command: String,
        env: Map<String, String>,
        onLine: (String) -> Unit,
    ): Int
}

interface UpdateStampStore {
    fun getLastSyncedAppVersionCode(): Long
    fun setLastSyncedAppVersionCode(versionCode: Long)
    fun isPendingCustomUpgrade(): Boolean
    fun setPendingCustomUpgrade(pending: Boolean)
}

class PrefsUpdateStampStore(private val prefs: SetupPrefs) : UpdateStampStore {
    override fun getLastSyncedAppVersionCode(): Long = prefs.getLastSyncedAppVersionCode()
    override fun setLastSyncedAppVersionCode(versionCode: Long) = prefs.setLastSyncedAppVersionCode(versionCode)
    override fun isPendingCustomUpgrade(): Boolean = prefs.isPendingCustomPackageUpgrade()
    override fun setPendingCustomUpgrade(pending: Boolean) = prefs.setPendingCustomPackageUpgrade(pending)
}

class PackageUpdateManager(
    private val rootfsDir: File,
    private val stampStore: UpdateStampStore,
    private val commandRunner: GuestAptCommandRunner,
    private val syncRepo: () -> AptSyncResult,
    private val postUpgradeRepatch: () -> Unit,
) {
    private val _state = MutableStateFlow<PackageUpdateState>(PackageUpdateState.Idle)
    val state: StateFlow<PackageUpdateState> = _state.asStateFlow()

    fun isAppUpgradePending(currentAppVersionCode: Long): Boolean =
        currentAppVersionCode > stampStore.getLastSyncedAppVersionCode() ||
            stampStore.isPendingCustomUpgrade()

    /**
     * Executes the complete update workflow synchronously (call from a background coroutine/thread).
     */
    fun runUpdate(
        mode: PackageUpdateMode,
        currentAppVersionCode: Long,
        sessionActive: Boolean = false,
        onLogLine: ((String) -> Unit)? = null,
    ): PackageUpdateState {
        val logs = mutableListOf<String>()
        fun emit(phase: UpdatePhase, progress: Float, line: String) {
            logs += line
            onLogLine?.invoke(line)
            _state.value = PackageUpdateState.Running(phase, progress, logs.toList())
        }

        // Step 1: Sync embedded local APT repo (SHA-256 verified atomic swap)
        emit(UpdatePhase.SYNCING_REPO, 0.10f, "== Syncing DroidLinux local APT repository...")
        val syncResult = syncRepo()
        var mesaVersion = ""
        var customPkgNames = emptyList<String>()
        var syncedCount = 0
        when (syncResult) {
            is AptSyncResult.Synced -> {
                mesaVersion = syncResult.manifest.mesaVersion
                customPkgNames = syncResult.manifest.packages.map { it.packageName }
                syncedCount = syncResult.manifest.packages.size
                stampStore.setPendingCustomUpgrade(true)
                emit(
                    UpdatePhase.SYNCING_REPO,
                    0.20f,
                    "Synced $syncedCount custom package(s) (appVersionCode=${syncResult.manifest.appVersionCode}, mesa=$mesaVersion)"
                )
            }
            is AptSyncResult.Skipped -> {
                emit(UpdatePhase.SYNCING_REPO, 0.20f, "Skipped local repo sync: ${syncResult.reason}")
                val existing = AptRepoSync.readInstalledManifest(rootfsDir)
                if (existing != null) {
                    mesaVersion = existing.mesaVersion
                    customPkgNames = existing.packages.map { it.packageName }
                }
            }
            is AptSyncResult.Failed -> {
                logs += "ERROR: ${syncResult.error}"
                val failed = PackageUpdateState.Failed(syncResult.error, logs.toList())
                _state.value = failed
                return failed
            }
        }

        val aptEnv = mapOf(
            "DEBIAN_FRONTEND" to "noninteractive",
            "DDNATV_BECOME" to "root",
            "LC_ALL" to "C.UTF-8",
        )

        // Step 2: apt-get update
        emit(UpdatePhase.APT_UPDATE, 0.30f, "== Running apt-get update...")
        val updateRc = commandRunner.runRootShell("apt-get update", aptEnv) { line ->
            emit(UpdatePhase.APT_UPDATE, 0.35f, line)
        }
        if (updateRc != 0) {
            val failed = PackageUpdateState.Failed("apt-get update exited with status $updateRc", logs.toList())
            _state.value = failed
            return failed
        }

        // Step 3: apt-get full-upgrade or custom-only upgrade
        val upgradeCmd = buildUpgradeCommand(mode, customPkgNames)
        emit(UpdatePhase.APT_UPGRADE, 0.45f, "== Running $upgradeCmd...")
        val upgradeRc = commandRunner.runRootShell(upgradeCmd, aptEnv) { line ->
            emit(UpdatePhase.APT_UPGRADE, 0.65f, line)
        }
        if (upgradeRc != 0) {
            val failed = PackageUpdateState.Failed("Package upgrade failed with status $upgradeRc", logs.toList())
            _state.value = failed
            return failed
        }

        // Step 4: autoremove & clean
        emit(UpdatePhase.CLEANUP, 0.80f, "== Cleaning up unused packages and APT cache...")
        val cleanRc = commandRunner.runRootShell("apt-get autoremove -y && apt-get clean", aptEnv) { line ->
            emit(UpdatePhase.CLEANUP, 0.85f, line)
        }
        if (cleanRc != 0) {
            emit(UpdatePhase.CLEANUP, 0.85f, "Warning: apt-get autoremove/clean returned $cleanRc")
        }

        // Step 5: Mandatory post-upgrade NativeGuest.prepare() re-patching (libc6 / ld.so seccomp safety)
        emit(UpdatePhase.REPATCHING_RUNTIME, 0.92f, "== Re-patching guest ELF hooks (ElfSeccompPatch + symlinks)...")
        runCatching { postUpgradeRepatch() }.onFailure { err ->
            val failed = PackageUpdateState.Failed("Post-upgrade runtime re-patch failed: ${err.message}", logs.toList())
            _state.value = failed
            return failed
        }

        // Step 6: Persist version stamp
        stampStore.setLastSyncedAppVersionCode(currentAppVersionCode)
        stampStore.setPendingCustomUpgrade(false)
        logs += "== Package update completed successfully."

        val done = PackageUpdateState.Succeeded(
            mesaVersion = mesaVersion.ifBlank { "Ubuntu 26.04 Mesa" },
            syncedPackages = syncedCount,
            restartRecommended = sessionActive,
            logLines = logs.toList(),
        )
        _state.value = done
        return done
    }

    companion object {
        fun buildUpgradeCommand(mode: PackageUpdateMode, customPackages: List<String>): String {
            val dpkgOpts = "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\""
            return when (mode) {
                PackageUpdateMode.FULL_SYSTEM_UPGRADE ->
                    "apt-get full-upgrade -y $dpkgOpts"
                PackageUpdateMode.CUSTOM_PACKAGES_ONLY -> {
                    if (customPackages.isEmpty()) {
                        "apt-get upgrade -y $dpkgOpts"
                    } else {
                        "apt-get install --only-upgrade -y $dpkgOpts ${customPackages.joinToString(" ")}"
                    }
                }
            }
        }

        fun createDefault(context: Context, runner: GuestAptCommandRunner): PackageUpdateManager {
            val app = context.applicationContext
            val root = LinuxRuntime.rootDir(app)
            return PackageUpdateManager(
                rootfsDir = root,
                stampStore = PrefsUpdateStampStore(SetupPrefs(app)),
                commandRunner = runner,
                syncRepo = { AptRepoSync.syncFromApkAssets(app, root) },
                postUpgradeRepatch = { NativeGuest.prepare(root) },
            )
        }
    }
}
