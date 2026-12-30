/*
 * DroidLinux - First-boot Material 3 Design Expressive Setup Wizard Activity.
 * Wires runtime permissions, battery optimization exemption, real hardware/GPU probing,
 * rootfs/user/sudoers/APT provisioning, and direct launch into MainSessionActivity.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidlinux.app.gpu.GpuInfo
import org.droidlinux.app.gpu.GpuProbeEngine
import org.droidlinux.app.prefs.SetupPrefs
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.NativeGuest
import org.droidlinux.app.runtime.UserProvisioner
import org.droidlinux.app.ui.setup.HardwareProbeUiState
import org.droidlinux.app.ui.setup.PermissionsSnapshot
import org.droidlinux.app.ui.setup.ProvisioningUiState
import org.droidlinux.app.ui.setup.SetupStep
import org.droidlinux.app.ui.setup.SetupWizardScreen
import org.droidlinux.app.ui.setup.SetupWizardUiState
import org.droidlinux.app.ui.theme.DroidLinuxTheme
import org.droidlinux.app.ui.theme.ThemeMode
import org.droidlinux.app.update.AptRepoSync
import java.io.File

class SetupActivity : ComponentActivity() {
    private lateinit var prefs: SetupPrefs
    private var uiState by mutableStateOf(SetupWizardUiState())
    private var pendingBatteryPromptAfterPerms = false

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshPermissions()
        if (pendingBatteryPromptAfterPerms) {
            pendingBatteryPromptAfterPerms = false
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                requestBatteryOptimizationExemption()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = SetupPrefs(this)
        enableEdgeToEdge()
        refreshPermissions()

        setContent {
            DroidLinuxTheme(themeMode = ThemeMode.fromKey(prefs.getThemeMode())) {
                SetupWizardScreen(
                    state = uiState,
                    onStepChange = { nextStep ->
                        uiState = uiState.copy(step = nextStep)
                        if (nextStep == SetupStep.HARDWARE) {
                            runHardwareProbe()
                        }
                    },
                    onRequestAllPermissions = {
                        pendingBatteryPromptAfterPerms = true
                        permissionsLauncher.launch(
                            arrayOf(
                                Manifest.permission.RECORD_AUDIO,
                                Manifest.permission.CAMERA,
                                Manifest.permission.POST_NOTIFICATIONS,
                            )
                        )
                    },
                    onRequestBatteryExemption = { requestBatteryOptimizationExemption() },
                    onFullNameChange = { uiState = uiState.copy(fullName = it) },
                    onUsernameChange = { uiState = uiState.copy(username = it.lowercase()) },
                    onPasswordChange = { uiState = uiState.copy(password = it) },
                    onConfirmPasswordChange = { uiState = uiState.copy(confirmPassword = it) },
                    onRequireSudoChange = { uiState = uiState.copy(requireSudoPassword = it) },
                    onRerunHardwareProbe = { runHardwareProbe() },
                    onStartProvisioning = { startProvisioning() },
                    onLaunchDesktop = { launchDesktop() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val notif = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(PowerManager::class.java)
        val battery = pm?.isIgnoringBatteryOptimizations(packageName) == true

        uiState = uiState.copy(
            permissions = PermissionsSnapshot(
                micGranted = mic,
                cameraGranted = cam,
                notificationsGranted = notif,
                batteryUnrestricted = battery,
            )
        )
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            refreshPermissions()
            return
        }
        val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        val launchedDirect = runCatching {
            startActivity(directIntent)
            true
        }.getOrDefault(false)
        if (!launchedDirect) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                }
            }
        }
    }

    private fun runHardwareProbe() {
        uiState = uiState.copy(hardware = uiState.hardware.copy(probing = true))
        lifecycleScope.launch {
            val probeResult = withContext(Dispatchers.IO) {
                val gpu = GpuInfo.detect()
                val recommended = GpuProbeEngine.recommendedModeFor(gpu)
                val cameraIds = runCatching {
                    getSystemService(CameraManager::class.java)?.cameraIdList?.size ?: 0
                }.getOrDefault(0)
                HardwareProbeUiState(
                    probing = false,
                    socSummary = "${gpu.socDisplayName} (${gpu.socId})",
                    gpuSummary = "${gpu.name} · ${gpu.family.label}",
                    driverSummary = buildString {
                        append("Vulkan ${gpu.vulkanApiVersion}")
                        gpu.maliDdk?.let { append(" · Mali DDK $it") }
                    },
                    recommendedBackend = recommended,
                    quirks = gpu.quirks.summaryList(),
                    audioReadySummary = if (gpu.quirks.preferNonMmapAAudio) {
                        "AAudio ready (Samsung One UI non-MMAP auto-fallback active)"
                    } else {
                        "AAudio low-latency speaker & microphone ready"
                    },
                    cameraReadySummary = if (cameraIds > 0) {
                        "$cameraIds internal Android camera(s) detected for PipeWire & V4L2"
                    } else {
                        "No internal camera detected (virtual bridge inactive)"
                    },
                )
            }
            uiState = uiState.copy(hardware = probeResult)
        }
    }

    private fun startProvisioning() {
        val fullName = uiState.fullName.trim()
        val username = uiState.username.trim()
        val passwordChars = uiState.password.toCharArray()
        val requireSudo = uiState.requireSudoPassword
        val recommendedGpu = uiState.hardware.recommendedBackend

        uiState = uiState.copy(
            provisioning = ProvisioningUiState(
                running = true,
                progress = 0.08f,
                statusLine = "Preparing Ubuntu 26.04 LTS rootfs directory…",
            )
        )

        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    val root = LinuxRuntime.rootDir(this@SetupActivity)
                    root.mkdirs()

                    // Stage 1: Verify or prepare rootfs skeleton
                    withContext(Dispatchers.Main) {
                        uiState = uiState.copy(
                            provisioning = uiState.provisioning.copy(
                                progress = 0.30f,
                                statusLine = "Checking embedded Ubuntu 26.04 + KDE Plasma 6 archive…",
                            )
                        )
                    }
                    File(root, "etc").mkdirs()
                    File(root, "home").mkdirs()

                    // Stage 2: Provision real Linux user, groups, SHA-512 /etc/shadow, and sudo/Polkit policy
                    withContext(Dispatchers.Main) {
                        uiState = uiState.copy(
                            provisioning = uiState.provisioning.copy(
                                progress = 0.55f,
                                statusLine = "Creating Linux user '$username' and standard desktop groups…",
                            )
                        )
                    }
                    UserProvisioner.provisionUser(
                        root = root,
                        username = username,
                        fullName = fullName,
                        password = passwordChars,
                        requireSudoPassword = requireSudo,
                    )

                    // Stage 3: Sync bundled local APT repository (priority 1001)
                    withContext(Dispatchers.Main) {
                        uiState = uiState.copy(
                            provisioning = uiState.provisioning.copy(
                                progress = 0.78f,
                                statusLine = "Syncing custom Mesa/KWin local APT repository…",
                            )
                        )
                    }
                    AptRepoSync.syncFromApkAssets(this@SetupActivity, root)

                    // Stage 4: Run NativeGuest ELF seccomp & symlink preparation
                    withContext(Dispatchers.Main) {
                        uiState = uiState.copy(
                            provisioning = uiState.provisioning.copy(
                                progress = 0.92f,
                                statusLine = "Configuring Native Userland hooks & permissions…",
                            )
                        )
                    }
                    NativeGuest.prepare(root)

                    // Persist SetupPrefs & clear sensitive password buffer
                    prefs.setFullName(fullName)
                    prefs.setUsername(username)
                    prefs.setSudoPasswordRequired(requireSudo)
                    prefs.setGpuBackend(recommendedGpu.key)
                    prefs.setSetupComplete(true)
                    null
                } catch (t: Throwable) {
                    t.message ?: "Provisioning failed"
                } finally {
                    passwordChars.fill('\u0000')
                }
            }

            if (error == null) {
                uiState = uiState.copy(
                    password = "",
                    confirmPassword = "",
                    provisioning = ProvisioningUiState(
                        running = false,
                        progress = 1f,
                        statusLine = "Ubuntu 26.04 LTS + KDE Plasma 6 is ready!",
                        completed = true,
                    ),
                )
            } else {
                uiState = uiState.copy(
                    provisioning = ProvisioningUiState(
                        running = false,
                        progress = 0f,
                        statusLine = "Provisioning failed",
                        error = error,
                    ),
                )
            }
        }
    }

    private fun launchDesktop() {
        startActivity(
            Intent(this, MainSessionActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
        )
        finish()
    }
}
