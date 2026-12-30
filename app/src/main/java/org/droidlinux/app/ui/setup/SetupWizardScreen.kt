/*
 * DroidLinux - 5-Step Material 3 Design Expressive First-Boot Setup Wizard.
 * Steps: Welcome -> Permissions -> Linux Account & sudo -> Hardware Probe -> Provisioning.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.ui.setup

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.droidlinux.app.gpu.GpuBackendMode
import org.droidlinux.app.runtime.UserProvisioner
import org.droidlinux.app.runtime.UsernameValidationResult
import org.droidlinux.app.ui.components.SegmentPosition
import org.droidlinux.app.ui.components.SegmentedListGroup
import org.droidlinux.app.ui.components.SegmentedListItem
import org.droidlinux.app.ui.components.SegmentedSwitchItem
import org.droidlinux.app.ui.components.StatusPill

enum class SetupStep(val index: Int, val title: String) {
    WELCOME(0, "Welcome"),
    PERMISSIONS(1, "Permissions"),
    ACCOUNT(2, "Linux Account"),
    HARDWARE(3, "Hardware Check"),
    PROVISIONING(4, "Installing"),
}

data class PermissionsSnapshot(
    val micGranted: Boolean = false,
    val cameraGranted: Boolean = false,
    val notificationsGranted: Boolean = false,
    val batteryUnrestricted: Boolean = false,
)

data class HardwareProbeUiState(
    val probing: Boolean = false,
    val socSummary: String = "Detecting SoC…",
    val gpuSummary: String = "Detecting GPU…",
    val driverSummary: String = "",
    val recommendedBackend: GpuBackendMode = GpuBackendMode.AUTO,
    val quirks: List<String> = emptyList(),
    val audioReadySummary: String = "AAudio speaker & microphone ready",
    val cameraReadySummary: String = "Internal cameras available",
)

data class ProvisioningUiState(
    val running: Boolean = false,
    val progress: Float = 0f,
    val statusLine: String = "Preparing Ubuntu 26.04 LTS environment…",
    val completed: Boolean = false,
    val error: String? = null,
)

data class SetupWizardUiState(
    val step: SetupStep = SetupStep.WELCOME,
    val permissions: PermissionsSnapshot = PermissionsSnapshot(),
    val fullName: String = "",
    val username: String = "",
    val password: String = "",
    val confirmPassword: String = "",
    val requireSudoPassword: Boolean = true,
    val hardware: HardwareProbeUiState = HardwareProbeUiState(),
    val provisioning: ProvisioningUiState = ProvisioningUiState(),
) {
    val usernameValidation: UsernameValidationResult
        get() = UserProvisioner.validateUsername(username.trim())

    val passwordError: String?
        get() = when {
            password.isEmpty() -> "Enter a Linux password"
            password.length < 4 -> "Password must be at least 4 characters"
            confirmPassword != password -> "Passwords do not match"
            else -> null
        }

    val isAccountValid: Boolean
        get() = fullName.isNotBlank() &&
            usernameValidation is UsernameValidationResult.Valid &&
            passwordError == null
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SetupWizardScreen(
    state: SetupWizardUiState,
    onStepChange: (SetupStep) -> Unit,
    onRequestAllPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onFullNameChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onConfirmPasswordChange: (String) -> Unit,
    onRequireSudoChange: (Boolean) -> Unit,
    onRerunHardwareProbe: () -> Unit,
    onStartProvisioning: () -> Unit,
    onLaunchDesktop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        bottomBar = {
            if (state.step != SetupStep.PROVISIONING || state.provisioning.error != null || state.provisioning.completed) {
                SetupBottomBar(
                    state = state,
                    onBack = {
                        val prev = SetupStep.entries.getOrNull(state.step.index - 1)
                        if (prev != null) onStepChange(prev)
                    },
                    onNext = {
                        when (state.step) {
                            SetupStep.WELCOME -> onStepChange(SetupStep.PERMISSIONS)
                            SetupStep.PERMISSIONS -> onStepChange(SetupStep.ACCOUNT)
                            SetupStep.ACCOUNT -> onStepChange(SetupStep.HARDWARE)
                            SetupStep.HARDWARE -> {
                                onStepChange(SetupStep.PROVISIONING)
                                onStartProvisioning()
                            }
                            SetupStep.PROVISIONING -> {
                                if (state.provisioning.completed) {
                                    onLaunchDesktop()
                                } else {
                                    onStartProvisioning()
                                }
                            }
                        }
                    },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxSize()
                    .padding(horizontal = 20.dp),
            ) {
                Spacer(modifier = Modifier.height(12.dp))
                SetupProgressHeader(step = state.step)
                Spacer(modifier = Modifier.height(16.dp))

                AnimatedContent(
                    targetState = state.step,
                    label = "setupStepTransition",
                    modifier = Modifier.weight(1f),
                ) { step ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 24.dp),
                    ) {
                        when (step) {
                            SetupStep.WELCOME -> WelcomeStepContent()
                            SetupStep.PERMISSIONS -> PermissionsStepContent(
                                permissions = state.permissions,
                                onRequestAllPermissions = onRequestAllPermissions,
                                onRequestBatteryExemption = onRequestBatteryExemption,
                            )
                            SetupStep.ACCOUNT -> AccountStepContent(
                                state = state,
                                onFullNameChange = onFullNameChange,
                                onUsernameChange = onUsernameChange,
                                onPasswordChange = onPasswordChange,
                                onConfirmPasswordChange = onConfirmPasswordChange,
                                onRequireSudoChange = onRequireSudoChange,
                            )
                            SetupStep.HARDWARE -> HardwareStepContent(
                                hardware = state.hardware,
                                onRerunProbe = onRerunHardwareProbe,
                            )
                            SetupStep.PROVISIONING -> ProvisioningStepContent(
                                username = state.username.trim().ifBlank { "user" },
                                provisioning = state.provisioning,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SetupProgressHeader(step: SetupStep) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Step ${step.index + 1} of ${SetupStep.entries.size}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = step.title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LinearWavyProgressIndicator(
            progress = { (step.index + 1).toFloat() / SetupStep.entries.size.toFloat() },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun WelcomeStepContent() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("setup_step_welcome"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Computer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(34.dp),
                )
            }
        }

        Text(
            text = "Welcome to DroidLinux",
            style = MaterialTheme.typography.displaySmall,
        )
        Text(
            text = "Run a real Ubuntu 26.04 LTS + KDE Plasma 6 Wayland desktop locally on Android — no root access, no ADB, and no cloud streaming required.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SegmentedListGroup {
            SegmentedListItem(
                title = "Unrooted Native Linux Userland",
                subtitle = "Boots directly into KDE Plasma 6 as your own Linux account with sudo & Polkit.",
                icon = Icons.Rounded.Security,
                position = SegmentPosition.TOP,
            )
            SegmentedListItem(
                title = "Hardware-Accelerated Graphics",
                subtitle = "Auto-probed Mali-G68 GPU acceleration (PanVK-kbase, MaliBridge, Hybrid, Venus) with NPU-ready bridge.",
                icon = Icons.Rounded.Memory,
                position = SegmentPosition.MIDDLE,
            )
            SegmentedListItem(
                title = "Full Audio, Mic & Internal Camera",
                subtitle = "AAudio speaker/microphone and internal front/back cameras bridged into PipeWire and V4L2.",
                icon = Icons.Rounded.Videocam,
                position = SegmentPosition.BOTTOM,
            )
        }
    }
}

@Composable
private fun PermissionsStepContent(
    permissions: PermissionsSnapshot,
    onRequestAllPermissions: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("setup_step_permissions"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Hardware & System Permissions",
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            text = "Grant access once so Linux apps can use your microphone, internal cameras, and session notifications. Declined hardware permissions stay disabled until you enable them.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SegmentedListGroup {
            SegmentedListItem(
                title = "Microphone",
                subtitle = "Allows Linux voice calls, recording, and WebRTC apps to use Android AAudio input.",
                icon = Icons.Rounded.Mic,
                position = SegmentPosition.TOP,
                trailingContent = {
                    StatusPill(
                        label = if (permissions.micGranted) "Granted" else "Optional",
                        positive = permissions.micGranted,
                    )
                },
            )
            SegmentedListItem(
                title = "Internal Camera",
                subtitle = "Bridges Front/Back Android cameras into Linux PipeWire & /dev/video0 only when streaming.",
                icon = Icons.Rounded.Videocam,
                position = SegmentPosition.MIDDLE,
                trailingContent = {
                    StatusPill(
                        label = if (permissions.cameraGranted) "Granted" else "Optional",
                        positive = permissions.cameraGranted,
                    )
                },
            )
            SegmentedListItem(
                title = "Notifications",
                subtitle = "Shows active Linux session, package update, and backup progress notifications.",
                icon = Icons.Rounded.Notifications,
                position = SegmentPosition.MIDDLE,
                trailingContent = {
                    StatusPill(
                        label = if (permissions.notificationsGranted) "Granted" else "Recommended",
                        positive = permissions.notificationsGranted,
                    )
                },
            )
            SegmentedListItem(
                title = "Unrestricted Background Battery",
                subtitle = "Prevents OEM background killers from suspending your Linux desktop while multitasking.",
                icon = Icons.Rounded.BatteryChargingFull,
                position = SegmentPosition.BOTTOM,
                onClick = onRequestBatteryExemption,
                trailingContent = {
                    StatusPill(
                        label = if (permissions.batteryUnrestricted) "Unrestricted" else "Optional",
                        positive = permissions.batteryUnrestricted,
                    )
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledTonalButton(
                onClick = onRequestAllPermissions,
                modifier = Modifier.weight(1f),
            ) {
                Text("Grant all permissions")
            }
            OutlinedButton(
                onClick = onRequestBatteryExemption,
            ) {
                Text("Battery")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountStepContent(
    state: SetupWizardUiState,
    onFullNameChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onConfirmPasswordChange: (String) -> Unit,
    onRequireSudoChange: (Boolean) -> Unit,
) {
    var showPassword by remember { mutableStateOf(false) }
    val usernameError = (state.usernameValidation as? UsernameValidationResult.Invalid)?.reason

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("setup_step_account"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Create Your Linux Account",
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            text = "DroidLinux boots directly into KDE Plasma 6 as your real non-root user with /home/<username>.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            value = state.fullName,
            onValueChange = onFullNameChange,
            label = { Text("Full Name") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("setup_fullname_input"),
        )

        OutlinedTextField(
            value = state.username,
            onValueChange = onUsernameChange,
            label = { Text("Linux Username") },
            supportingText = {
                Text(
                    text = if (state.username.isNotEmpty() && usernameError != null) {
                        usernameError
                    } else {
                        "Home directory: /home/${state.username.trim().ifBlank { "<username>" }}"
                    }
                )
            },
            isError = state.username.isNotEmpty() && usernameError != null,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("setup_username_input"),
        )

        val pwTransform = if (showPassword) VisualTransformation.None else PasswordVisualTransformation()
        OutlinedTextField(
            value = state.password,
            onValueChange = onPasswordChange,
            label = { Text("Password") },
            visualTransformation = pwTransform,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        contentDescription = if (showPassword) "Hide password" else "Show password",
                    )
                }
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("setup_password_input"),
        )

        OutlinedTextField(
            value = state.confirmPassword,
            onValueChange = onConfirmPasswordChange,
            label = { Text("Confirm Password") },
            visualTransformation = pwTransform,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            isError = state.confirmPassword.isNotEmpty() && state.passwordError != null,
            supportingText = {
                if (state.confirmPassword.isNotEmpty() && state.passwordError != null) {
                    Text(state.passwordError!!)
                }
            },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("setup_confirm_password_input"),
        )

        SegmentedListGroup {
            SegmentedSwitchItem(
                title = "Require password for sudo",
                subtitle = if (state.requireSudoPassword) {
                    "Verifies your Linux password against /etc/shadow before administrative commands."
                } else {
                    "Passwordless elevation enabled (NOPASSWD) for convenience; changeable anytime in Settings."
                },
                icon = Icons.Rounded.AdminPanelSettings,
                checked = state.requireSudoPassword,
                onCheckedChange = onRequireSudoChange,
                position = SegmentPosition.SINGLE,
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            shape = RoundedCornerShape(20.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Assigned Linux Groups",
                    style = MaterialTheme.typography.titleSmall,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    UserProvisioner.STANDARD_GROUPS.forEach { group ->
                        AssistChip(
                            onClick = {},
                            label = { Text(group) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HardwareStepContent(
    hardware: HardwareProbeUiState,
    onRerunProbe: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("setup_step_hardware"),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "Hardware & Graphics Probe",
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            text = "DroidLinux detected your SoC, Mali GPU driver, and peripherals to pick the fastest stable backend.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (hardware.probing) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LoadingIndicator()
                Spacer(modifier = Modifier.width(16.dp))
                Text("Probing GPU & Mali DDK…", style = MaterialTheme.typography.titleMedium)
            }
        } else {
            SegmentedListGroup {
                SegmentedListItem(
                    title = hardware.socSummary,
                    subtitle = buildString {
                        append(hardware.gpuSummary)
                        if (hardware.driverSummary.isNotBlank()) {
                            append("\n")
                            append(hardware.driverSummary)
                        }
                    },
                    icon = Icons.Rounded.Memory,
                    position = SegmentPosition.TOP,
                )
                SegmentedListItem(
                    title = "Recommended GPU Backend",
                    subtitle = hardware.recommendedBackend.displayName,
                    icon = Icons.Rounded.CheckCircle,
                    position = SegmentPosition.MIDDLE,
                    trailingContent = { StatusPill(label = "Auto", positive = true) },
                )
                SegmentedListItem(
                    title = "Audio & Microphone",
                    subtitle = hardware.audioReadySummary,
                    icon = Icons.Rounded.Mic,
                    position = SegmentPosition.MIDDLE,
                )
                SegmentedListItem(
                    title = "Internal Camera Bridge",
                    subtitle = hardware.cameraReadySummary,
                    icon = Icons.Rounded.Videocam,
                    position = SegmentPosition.BOTTOM,
                )
            }

            if (hardware.quirks.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    shape = RoundedCornerShape(20.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Active Device Quirks Applied",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        hardware.quirks.forEach { q ->
                            Text(
                                text = "• $q",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }

            OutlinedButton(onClick = onRerunProbe) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Re-run hardware probe")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProvisioningStepContent(
    username: String,
    provisioning: ProvisioningUiState,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp)
            .testTag("setup_step_provisioning"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        if (!provisioning.completed && provisioning.error == null) {
            LoadingIndicator()
        } else if (provisioning.completed) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(56.dp),
            )
        }

        Text(
            text = when {
                provisioning.error != null -> "Setup Interrupted"
                provisioning.completed -> "Ubuntu 26.04 Ready"
                else -> "Setting Up DroidLinux"
            },
            style = MaterialTheme.typography.headlineMedium,
        )

        LinearWavyProgressIndicator(
            progress = { provisioning.progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = provisioning.error ?: provisioning.statusLine,
            style = MaterialTheme.typography.bodyLarge,
            color = if (provisioning.error != null) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )

        if (provisioning.completed) {
            Text(
                text = "Logged-in Linux user: $username (/home/$username)",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SetupBottomBar(
    state: SetupWizardUiState,
    onBack: () -> Unit,
    onNext: () -> Unit,
) {
    Surface(
        tonalElevation = 4.dp,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.step.index > 0 && state.step != SetupStep.PROVISIONING) {
                OutlinedButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("setup_back_btn"),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Back")
                }
            } else {
                Spacer(modifier = Modifier.width(1.dp))
            }

            val nextEnabled = when (state.step) {
                SetupStep.ACCOUNT -> state.isAccountValid
                SetupStep.HARDWARE -> !state.hardware.probing
                else -> true
            }
            val nextLabel = when (state.step) {
                SetupStep.WELCOME -> "Get started"
                SetupStep.HARDWARE -> "Install & Provision"
                SetupStep.PROVISIONING -> if (state.provisioning.completed) "Launch Desktop" else "Retry"
                else -> "Continue"
            }

            Button(
                onClick = onNext,
                enabled = nextEnabled,
                modifier = Modifier.testTag("setup_next_btn"),
            ) {
                Text(nextLabel)
                Spacer(modifier = Modifier.width(6.dp))
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}
