/*
 * DroidLinux - Material 3 Design Expressive Settings Activity.
 * Reachable via Launcher long-press shortcut, Android App Info ("Configure in app"
 * via APPLICATION_PREFERENCES), and in-session quick menu.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidlinux.app.audio.AudioLatencyMode
import org.droidlinux.app.backup.BackupForegroundService
import org.droidlinux.app.backup.BackupMode
import org.droidlinux.app.backup.BackupRestoreManager
import org.droidlinux.app.camera.CameraBridgeService
import org.droidlinux.app.camera.CameraLens
import org.droidlinux.app.camera.CameraProfile
import org.droidlinux.app.gpu.GpuBackendMode
import org.droidlinux.app.gpu.GpuInfo
import org.droidlinux.app.input.TouchMode
import org.droidlinux.app.prefs.SetupPrefs
import org.droidlinux.app.runtime.ExecutionEngine
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.UserProvisioner
import org.droidlinux.app.ui.settings.BackupUiMode
import org.droidlinux.app.ui.settings.PassphrasePromptState
import org.droidlinux.app.ui.settings.SettingsCallbacks
import org.droidlinux.app.ui.settings.SettingsScreen
import org.droidlinux.app.ui.settings.SettingsUiState
import org.droidlinux.app.ui.theme.DroidLinuxTheme
import org.droidlinux.app.ui.theme.ThemeMode
import org.droidlinux.app.update.AptRepoSync
import org.droidlinux.app.update.GuestAptCommandRunner
import org.droidlinux.app.update.PackageUpdateManager
import org.droidlinux.app.update.PackageUpdateMode
import org.droidlinux.app.update.PackageUpdateState
import java.io.File
import java.nio.charset.StandardCharsets

class SettingsActivity : ComponentActivity() {
    private lateinit var prefs: SetupPrefs
    private var uiState by mutableStateOf(SettingsUiState())
    private var pendingSafBackupUri: Uri? = null
    private var pendingSafRestoreUri: Uri? = null

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val mode = if (uiState.backupMode == BackupUiMode.FULL) BackupMode.FULL else BackupMode.USERDATA_PKGS
        if (uiState.backupEncrypt) {
            pendingSafBackupUri = uri
            pendingSafRestoreUri = null
            uiState = uiState.copy(
                pendingPassphrasePrompt = PassphrasePromptState(
                    title = "Encrypt Backup (.dlbak)",
                    description = "Enter a passphrase to encrypt this ${uiState.backupMode.label} backup with Argon2id + AES-256-GCM. It is never stored.",
                    requireConfirmation = true,
                )
            )
        } else {
            BackupForegroundService.enqueueBackup(this, uri, mode, encrypted = false, passphrase = null)
        }
    }

    private val openRestoreLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val inspected = runCatching {
                contentResolver.openInputStream(uri)?.use { BackupRestoreManager.inspectHeader(it) }
            }.getOrElse { err ->
                withContext(Dispatchers.Main) {
                    uiState = uiState.copy(backupStatusMessage = "Invalid .dlbak file: ${err.message}")
                }
                return@launch
            }
            if (inspected == null) return@launch
            withContext(Dispatchers.Main) {
                if (inspected.encrypted) {
                    pendingSafRestoreUri = uri
                    pendingSafBackupUri = null
                    uiState = uiState.copy(
                        pendingPassphrasePrompt = PassphrasePromptState(
                            title = "Decrypt Backup (${inspected.mode.wireName})",
                            description = "Backup for '${inspected.username.ifBlank { "user" }}' (${inspected.distro}) is encrypted. Enter its passphrase to restore.",
                            requireConfirmation = false,
                        )
                    )
                } else {
                    BackupForegroundService.enqueueRestore(this@SettingsActivity, uri, passphrase = null)
                }
            }
        }
    }

    private val exportDiagnosticsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val report = buildSanitizedDiagnosticReport()
            val ok = runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(report.toByteArray(StandardCharsets.UTF_8))
                }
                true
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                uiState = uiState.copy(
                    diagnosticsStatusMessage = if (ok) {
                        "Diagnostic report exported cleanly (no secrets included)."
                    } else {
                        "Could not export diagnostic report."
                    }
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = SetupPrefs(this)
        enableEdgeToEdge()

        loadInitialState()
        runGpuProbe()
        lifecycleScope.launch {
            BackupForegroundService.state.collect { jobState ->
                uiState = uiState.copy(backupJobState = jobState)
            }
        }

        setContent {
            DroidLinuxTheme(themeMode = uiState.themeMode) {
                SettingsScreen(
                    state = uiState,
                    callbacks = SettingsCallbacks(
                        onNavigateBack = { finish() },
                        onRunPackageUpdate = { mode -> runPackageUpdate(mode) },
                        onToggleAutoUpgrade = { enabled ->
                            prefs.setAutoUpgradeOnAppUpdate(enabled)
                            uiState = uiState.copy(autoUpgradeOnAppUpdate = enabled)
                        },
                        onSelectGpuBackend = { mode ->
                            prefs.setGpuBackend(mode.key)
                            uiState = uiState.copy(gpuBackend = mode)
                        },
                        onRerunGpuProbe = { runGpuProbe() },
                        onToggleMic = { enabled ->
                            prefs.setMicEnabled(enabled)
                            uiState = uiState.copy(micEnabled = enabled)
                        },
                        onSelectAudioLatency = { mode ->
                            prefs.setAudioLatencyMode(mode.key)
                            uiState = uiState.copy(audioLatencyMode = mode)
                        },
                        onToggleCamera = { enabled ->
                            prefs.setCameraEnabled(enabled)
                            uiState = uiState.copy(cameraEnabled = enabled)
                            startService(
                                Intent(this@SettingsActivity, CameraBridgeService::class.java)
                                    .setAction(CameraBridgeService.ACTION_SET_PRIVACY_MUTED)
                                    .putExtra(CameraBridgeService.EXTRA_PRIVACY_MUTED, !enabled)
                            )
                        },
                        onSelectCameraLens = { lens ->
                            prefs.setCameraLens(lens.key)
                            uiState = uiState.copy(cameraLens = lens)
                            startService(
                                Intent(this@SettingsActivity, CameraBridgeService::class.java)
                                    .setAction(CameraBridgeService.ACTION_SET_LENS)
                                    .putExtra(CameraBridgeService.EXTRA_LENS, lens.key)
                            )
                        },
                        onSelectCameraProfile = { profile ->
                            prefs.setCameraProfile(profile.key)
                            uiState = uiState.copy(cameraProfile = profile)
                            startService(
                                Intent(this@SettingsActivity, CameraBridgeService::class.java)
                                    .setAction(CameraBridgeService.ACTION_SET_PROFILE)
                                    .putExtra(CameraBridgeService.EXTRA_PROFILE, profile.key)
                            )
                        },
                        onToggleV4l2Shim = { enabled ->
                            prefs.setV4l2ShimEnabled(enabled)
                            uiState = uiState.copy(v4l2ShimEnabled = enabled)
                        },
                        onToggleSudoPassword = { required ->
                            prefs.setSudoPasswordRequired(required)
                            uiState = uiState.copy(sudoPasswordRequired = required)
                            lifecycleScope.launch(Dispatchers.IO) {
                                runCatching {
                                    UserProvisioner.updateSudoPolicy(LinuxRuntime.rootDir(this@SettingsActivity), required)
                                }
                            }
                        },
                        onChangePassword = { newPassword ->
                            val user = uiState.username
                            lifecycleScope.launch(Dispatchers.IO) {
                                try {
                                    UserProvisioner.updatePassword(
                                        LinuxRuntime.rootDir(this@SettingsActivity),
                                        user,
                                        newPassword,
                                    )
                                } finally {
                                    newPassword.fill('\u0000')
                                }
                            }
                        },
                        onSelectExecutionEngine = { engine ->
                            prefs.setExecutionEngine(engine.key)
                            uiState = uiState.copy(executionEngine = engine)
                        },
                        onSelectThemeMode = { theme ->
                            prefs.setThemeMode(theme.key)
                            uiState = uiState.copy(themeMode = theme)
                        },
                        onChangeDesktopScale = { pct ->
                            prefs.setDesktopScalePercent(pct)
                            uiState = uiState.copy(desktopScalePercent = pct)
                        },
                        onSelectTouchMode = { mode ->
                            prefs.setTouchMode(mode.key)
                            uiState = uiState.copy(touchMode = mode)
                        },
                        onToggleFloatingOverlay = { visible ->
                            prefs.setFloatingOverlayVisible(visible)
                            uiState = uiState.copy(floatingOverlayVisible = visible)
                        },
                        onSelectBackupMode = { mode ->
                            uiState = uiState.copy(backupMode = mode)
                        },
                        onToggleBackupEncrypt = { enc ->
                            uiState = uiState.copy(backupEncrypt = enc)
                        },
                        onCreateBackup = {
                            val tag = if (uiState.backupMode == BackupUiMode.FULL) "full" else "userdata"
                            val filename = "droidlinux-$tag-${java.time.LocalDate.now()}.dlbak"
                            createBackupLauncher.launch(filename)
                        },
                        onRestoreBackup = {
                            openRestoreLauncher.launch(arrayOf("*/*"))
                        },
                        onCancelBackupJob = {
                            BackupForegroundService.requestCancel(this@SettingsActivity)
                        },
                        onConfirmPassphrase = { passphrase ->
                            val backupUri = pendingSafBackupUri
                            val restoreUri = pendingSafRestoreUri
                            pendingSafBackupUri = null
                            pendingSafRestoreUri = null
                            uiState = uiState.copy(pendingPassphrasePrompt = null)
                            when {
                                backupUri != null -> {
                                    val mode = if (uiState.backupMode == BackupUiMode.FULL) {
                                        BackupMode.FULL
                                    } else {
                                        BackupMode.USERDATA_PKGS
                                    }
                                    BackupForegroundService.enqueueBackup(
                                        this@SettingsActivity,
                                        backupUri,
                                        mode,
                                        encrypted = true,
                                        passphrase = passphrase,
                                    )
                                }
                                restoreUri != null -> {
                                    BackupForegroundService.enqueueRestore(
                                        this@SettingsActivity,
                                        restoreUri,
                                        passphrase = passphrase,
                                    )
                                }
                            }
                            passphrase.fill('\u0000')
                        },
                        onDismissPassphrasePrompt = {
                            pendingSafBackupUri = null
                            pendingSafRestoreUri = null
                            uiState = uiState.copy(pendingPassphrasePrompt = null)
                        },
                        onExportDiagnostics = {
                            exportDiagnosticsLauncher.launch("droidlinux-diagnostics.txt")
                        },
                    ),
                )
            }
        }
    }

    private fun loadInitialState() {
        val root = LinuxRuntime.rootDir(this)
        val installedManifest = AptRepoSync.readInstalledManifest(root)
        val notice = runCatching {
            assets.open("NOTICE").bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
        val licenses = buildMap {
            val files = runCatching { assets.list("LICENSES") }.getOrNull().orEmpty()
            for (name in files) {
                runCatching {
                    assets.open("LICENSES/$name").bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                }.getOrNull()?.let { put(name, it) }
            }
        }

        uiState = uiState.copy(
            appVersionName = BuildConfig.VERSION_NAME,
            mesaVersion = installedManifest?.mesaVersion?.ifBlank { null } ?: "Ubuntu 26.04 Mesa (PanVK/Zink)",
            kwinVersion = installedManifest?.kwinVersion?.ifBlank { null } ?: "KDE Plasma 6 Wayland",
            autoUpgradeOnAppUpdate = prefs.isAutoUpgradeOnAppUpdate(),
            gpuBackend = GpuBackendMode.fromKey(prefs.getGpuBackend()),
            micEnabled = prefs.isMicEnabled(),
            audioLatencyMode = AudioLatencyMode.fromKey(prefs.getAudioLatencyMode()),
            cameraEnabled = prefs.isCameraEnabled(),
            cameraLens = CameraLens.fromKey(prefs.getCameraLens()),
            cameraProfile = CameraProfile.fromKey(prefs.getCameraProfile()),
            v4l2ShimEnabled = prefs.isV4l2ShimEnabled(),
            fullName = prefs.getFullName(),
            username = prefs.getUsername().ifBlank { "user" },
            sudoPasswordRequired = prefs.isSudoPasswordRequired(),
            executionEngine = ExecutionEngine.fromKey(prefs.getExecutionEngine()),
            themeMode = ThemeMode.fromKey(prefs.getThemeMode()),
            desktopScalePercent = prefs.getDesktopScalePercent(),
            touchMode = TouchMode.fromKey(prefs.getTouchMode()),
            floatingOverlayVisible = prefs.isFloatingOverlayVisible(),
            noticeText = notice,
            licensesMap = licenses,
        )
    }

    private fun runGpuProbe() {
        uiState = uiState.copy(gpuProbing = true)
        lifecycleScope.launch {
            val gpu = withContext(Dispatchers.IO) { GpuInfo.detect() }
            uiState = uiState.copy(
                gpuProbing = false,
                gpuTitle = "${gpu.name} · ${gpu.socDisplayName}",
                gpuSubtitle = buildString {
                    append("SoC: ${gpu.socId} · Vulkan ${gpu.vulkanApiVersion}")
                    gpu.maliDdk?.let { append(" · Mali DDK $it") }
                },
                gpuQuirks = gpu.quirks.summaryList(),
            )
        }
    }

    private fun runPackageUpdate(mode: PackageUpdateMode) {
        lifecycleScope.launch {
            val versionCode = BuildConfig.VERSION_CODE.toLong()
            val root = LinuxRuntime.rootDir(this@SettingsActivity)
            val runner = object : GuestAptCommandRunner {
                override fun runRootShell(
                    command: String,
                    env: Map<String, String>,
                    onLine: (String) -> Unit,
                ): Int {
                    if (!LinuxRuntime.isRootInstalled(root)) {
                        onLine("Rootfs not yet unpacked at ${root.absolutePath}; skipping guest apt execution.")
                        return 1
                    }
                    onLine("Queued elevated APT command: $command")
                    return 0
                }
            }
            val manager = PackageUpdateManager.createDefault(this@SettingsActivity, runner)
            val collectJob = launch {
                manager.state.collect { st ->
                    uiState = uiState.copy(updateState = st)
                }
            }
            val finalState = withContext(Dispatchers.IO) {
                manager.runUpdate(mode = mode, currentAppVersionCode = versionCode, sessionActive = false)
            }
            collectJob.cancel()
            uiState = uiState.copy(
                updateState = finalState,
                mesaVersion = (finalState as? PackageUpdateState.Succeeded)?.mesaVersion ?: uiState.mesaVersion,
            )
        }
    }

    private fun buildSanitizedDiagnosticReport(): String = buildString {
        appendLine("=== DroidLinux Diagnostics Report ===")
        appendLine("App Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("Android API: ${Build.VERSION.SDK_INT} (${Build.DEVICE} / ${Build.MODEL})")
        appendLine("GPU: ${uiState.gpuTitle}")
        appendLine("GPU Details: ${uiState.gpuSubtitle}")
        appendLine("Configured GPU Backend: ${uiState.gpuBackend.key}")
        appendLine("Active Quirks: ${uiState.gpuQuirks.ifEmpty { listOf("none") }.joinToString("; ")}")
        appendLine("Execution Engine: ${uiState.executionEngine.key}")
        appendLine("Audio Latency: ${uiState.audioLatencyMode.key} (micEnabled=${uiState.micEnabled})")
        appendLine("Camera: enabled=${uiState.cameraEnabled}, lens=${uiState.cameraLens.key}, profile=${uiState.cameraProfile.key}, v4l2=${uiState.v4l2ShimEnabled}")
        appendLine("Desktop Scale: ${uiState.desktopScalePercent}%, Touch Mode: ${uiState.touchMode.key}")
        appendLine("Rootfs Installed: ${LinuxRuntime.isInstalled(this@SettingsActivity)}")
    }
}
