/*
 * DroidLinux - Adaptive Material 3 Design Expressive Settings UI.
 * Single-column on compact phones (< 720dp), two-pane master-detail on tablets,
 * foldables, and landscape desktop windows (>= 720dp).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DisplaySettings
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.droidlinux.app.audio.AudioLatencyMode
import org.droidlinux.app.backup.BackupJobState
import org.droidlinux.app.camera.CameraLens
import org.droidlinux.app.camera.CameraProfile
import org.droidlinux.app.gpu.GpuBackendMode
import org.droidlinux.app.input.TouchMode
import org.droidlinux.app.runtime.ExecutionEngine
import org.droidlinux.app.runtime.UserProvisioner
import org.droidlinux.app.ui.components.ExpressiveButtonGroupSelector
import org.droidlinux.app.ui.components.ExpressiveSectionHeader
import org.droidlinux.app.ui.components.ExpressiveSplitActionButton
import org.droidlinux.app.ui.components.SegmentPosition
import org.droidlinux.app.ui.components.SegmentedListGroup
import org.droidlinux.app.ui.components.SegmentedListItem
import org.droidlinux.app.ui.components.SegmentedSwitchItem
import org.droidlinux.app.ui.components.SplitMenuAction
import org.droidlinux.app.ui.components.StatusPill
import org.droidlinux.app.ui.theme.ThemeMode
import org.droidlinux.app.update.PackageUpdateMode
import org.droidlinux.app.update.PackageUpdateState
import kotlin.math.roundToInt

enum class SettingsCategory(val title: String, val icon: ImageVector) {
    UPDATES("System Updates", Icons.Rounded.SystemUpdate),
    GRAPHICS("Graphics & Acceleration", Icons.Rounded.Memory),
    AUDIO("Audio & Microphone", Icons.Rounded.GraphicEq),
    CAMERA("Camera", Icons.Rounded.Videocam),
    USER("User & Environment", Icons.Rounded.Person),
    DISPLAY("Display & Input", Icons.Rounded.DisplaySettings),
    BACKUP("Backup & Restore", Icons.Rounded.Backup),
    ABOUT("Diagnostics & About", Icons.Rounded.Info),
}

enum class BackupUiMode(val label: String) {
    FULL("Full System"),
    USERDATA_PKGS("User Data + Packages"),
}

data class SettingsUiState(
    val appVersionName: String = "0.1.0",
    val mesaVersion: String = "Ubuntu 26.04 Mesa (PanVK/Zink)",
    val kwinVersion: String = "KDE Plasma 6 Wayland",
    val autoUpgradeOnAppUpdate: Boolean = true,
    val updateState: PackageUpdateState = PackageUpdateState.Idle,
    val gpuBackend: GpuBackendMode = GpuBackendMode.AUTO,
    val gpuProbing: Boolean = false,
    val gpuTitle: String = "ARM Mali GPU",
    val gpuSubtitle: String = "Detecting SoC & Vulkan DDK…",
    val gpuQuirks: List<String> = emptyList(),
    val npuStatusSummary: String = "Architecture ready (:accel_npu) — planned for future release (MediaTek NeuroPilot, Samsung Exynos ENN, Android NNAPI/LiteRT)",
    val micEnabled: Boolean = true,
    val audioLatencyMode: AudioLatencyMode = AudioLatencyMode.AUTO,
    val cameraEnabled: Boolean = true,
    val cameraLens: CameraLens = CameraLens.AUTO,
    val cameraProfile: CameraProfile = CameraProfile.HD_720P,
    val v4l2ShimEnabled: Boolean = true,
    val fullName: String = "",
    val username: String = "user",
    val sudoPasswordRequired: Boolean = true,
    val executionEngine: ExecutionEngine = ExecutionEngine.NATIVE,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val desktopScalePercent: Int = 125,
    val touchMode: TouchMode = TouchMode.TRACKPAD,
    val floatingOverlayVisible: Boolean = true,
    val backupMode: BackupUiMode = BackupUiMode.USERDATA_PKGS,
    val backupEncrypt: Boolean = true,
    val backupJobState: BackupJobState = BackupJobState.Idle,
    val backupStatusMessage: String? = null,
    val pendingPassphrasePrompt: PassphrasePromptState? = null,
    val diagnosticsStatusMessage: String? = null,
    val noticeText: String = "",
    val licensesMap: Map<String, String> = emptyMap(),
)

data class SettingsCallbacks(
    val onNavigateBack: () -> Unit = {},
    val onRunPackageUpdate: (PackageUpdateMode) -> Unit = {},
    val onToggleAutoUpgrade: (Boolean) -> Unit = {},
    val onSelectGpuBackend: (GpuBackendMode) -> Unit = {},
    val onRerunGpuProbe: () -> Unit = {},
    val onToggleMic: (Boolean) -> Unit = {},
    val onSelectAudioLatency: (AudioLatencyMode) -> Unit = {},
    val onToggleCamera: (Boolean) -> Unit = {},
    val onSelectCameraLens: (CameraLens) -> Unit = {},
    val onSelectCameraProfile: (CameraProfile) -> Unit = {},
    val onToggleV4l2Shim: (Boolean) -> Unit = {},
    val onToggleSudoPassword: (Boolean) -> Unit = {},
    val onChangePassword: (CharArray) -> Unit = {},
    val onSelectExecutionEngine: (ExecutionEngine) -> Unit = {},
    val onSelectThemeMode: (ThemeMode) -> Unit = {},
    val onChangeDesktopScale: (Int) -> Unit = {},
    val onSelectTouchMode: (TouchMode) -> Unit = {},
    val onToggleFloatingOverlay: (Boolean) -> Unit = {},
    val onSelectBackupMode: (BackupUiMode) -> Unit = {},
    val onToggleBackupEncrypt: (Boolean) -> Unit = {},
    val onCreateBackup: () -> Unit = {},
    val onRestoreBackup: () -> Unit = {},
    val onCancelBackupJob: () -> Unit = {},
    val onConfirmPassphrase: (CharArray) -> Unit = {},
    val onDismissPassphrasePrompt: () -> Unit = {},
    val onExportDiagnostics: () -> Unit = {},
)

data class PassphrasePromptState(
    val title: String,
    val description: String,
    val requireConfirmation: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    callbacks: SettingsCallbacks,
    modifier: Modifier = Modifier,
) {
    var selectedCategory by remember { mutableStateOf(SettingsCategory.UPDATES) }
    var showChangePasswordDialog by remember { mutableStateOf(false) }
    var showCreditsDialog by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isTwoPane = maxWidth >= 720.dp

        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            topBar = {
                LargeTopAppBar(
                    title = { Text("DroidLinux Settings") },
                    navigationIcon = {
                        IconButton(onClick = callbacks.onNavigateBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { innerPadding ->
            if (isTwoPane) {
                // Android 17 adaptive two-pane master-detail layout for tablets/foldables/landscape
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .testTag("settings_two_pane"),
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .width(268.dp)
                            .fillMaxHeight()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(SettingsCategory.entries) { cat ->
                            NavigationDrawerItem(
                                label = { Text(cat.title) },
                                icon = { Icon(cat.icon, contentDescription = null) },
                                selected = cat == selectedCategory,
                                onClick = { selectedCategory = cat },
                            )
                        }
                    }

                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(end = 16.dp, top = 8.dp, bottom = 16.dp),
                        shape = RoundedCornerShape(28.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CategoryDetailContent(
                                category = selectedCategory,
                                state = state,
                                callbacks = callbacks,
                                onOpenPasswordDialog = { showChangePasswordDialog = true },
                                onOpenCreditsDialog = { showCreditsDialog = true },
                            )
                        }
                    }
                }
            } else {
                // Compact single-column layout (phones in portrait)
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .testTag("settings_single_pane"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SettingsCategory.entries.forEach { cat ->
                        item(key = cat.name) {
                            CategoryDetailContent(
                                category = cat,
                                state = state,
                                callbacks = callbacks,
                                onOpenPasswordDialog = { showChangePasswordDialog = true },
                                onOpenCreditsDialog = { showCreditsDialog = true },
                            )
                        }
                    }
                    item { Spacer(modifier = Modifier.height(24.dp)) }
                }
            }
        }
    }

    if (showChangePasswordDialog) {
        ChangePasswordDialog(
            username = state.username,
            onDismiss = { showChangePasswordDialog = false },
            onConfirm = { newPassword ->
                callbacks.onChangePassword(newPassword)
                showChangePasswordDialog = false
            },
        )
    }

    if (showCreditsDialog) {
        CreditsAndLicensesDialog(
            noticeText = state.noticeText,
            licensesMap = state.licensesMap,
            onDismiss = { showCreditsDialog = false },
        )
    }

    state.pendingPassphrasePrompt?.let { prompt ->
        BackupPassphraseDialog(
            prompt = prompt,
            onDismiss = callbacks.onDismissPassphrasePrompt,
            onConfirm = callbacks.onConfirmPassphrase,
        )
    }
}

@Composable
private fun CategoryDetailContent(
    category: SettingsCategory,
    state: SettingsUiState,
    callbacks: SettingsCallbacks,
    onOpenPasswordDialog: () -> Unit,
    onOpenCreditsDialog: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ExpressiveSectionHeader(title = category.title)
        when (category) {
            SettingsCategory.UPDATES -> UpdatesSection(state, callbacks)
            SettingsCategory.GRAPHICS -> GraphicsSection(state, callbacks)
            SettingsCategory.AUDIO -> AudioSection(state, callbacks)
            SettingsCategory.CAMERA -> CameraSection(state, callbacks)
            SettingsCategory.USER -> UserSection(state, callbacks, onOpenPasswordDialog)
            SettingsCategory.DISPLAY -> DisplaySection(state, callbacks)
            SettingsCategory.BACKUP -> BackupSection(state, callbacks)
            SettingsCategory.ABOUT -> AboutSection(state, callbacks, onOpenCreditsDialog)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UpdatesSection(state: SettingsUiState, callbacks: SettingsCallbacks) {
    var showLogs by remember { mutableStateOf(false) }
    val isRunning = state.updateState is PackageUpdateState.Running

    SegmentedListGroup {
        SegmentedListItem(
            title = "Ubuntu 26.04 LTS · ${state.kwinVersion}",
            subtitle = "Mesa / GPU packages: ${state.mesaVersion}",
            icon = Icons.Rounded.SystemUpdate,
            position = SegmentPosition.TOP,
            trailingContent = {
                StatusPill(label = "v${state.appVersionName}", positive = true)
            },
        )
        SegmentedSwitchItem(
            title = "Auto-update custom packages after app updates",
            subtitle = "Automatically syncs bundled Mesa, KWin, and runtime .debs (priority 1001) when DroidLinux updates.",
            checked = state.autoUpgradeOnAppUpdate,
            onCheckedChange = callbacks.onToggleAutoUpgrade,
            position = SegmentPosition.BOTTOM,
        )
    }

    ExpressiveSplitActionButton(
        primaryLabel = if (isRunning) "Updating…" else "Update all packages",
        primaryIcon = Icons.Rounded.SystemUpdate,
        enabled = !isRunning,
        onPrimaryClick = { callbacks.onRunPackageUpdate(PackageUpdateMode.FULL_SYSTEM_UPGRADE) },
        menuActions = listOf(
            SplitMenuAction("Update custom Mesa & system packages only") {
                callbacks.onRunPackageUpdate(PackageUpdateMode.CUSTOM_PACKAGES_ONLY)
            },
            SplitMenuAction(if (showLogs) "Hide update log" else "View update log") {
                showLogs = !showLogs
            },
        ),
        modifier = Modifier.testTag("settings_update_all_btn"),
    )

    when (val st = state.updateState) {
        is PackageUpdateState.Running -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(20.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(st.phase.label, style = MaterialTheme.typography.titleSmall)
                    LinearWavyProgressIndicator(
                        progress = { st.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (st.logLines.isNotEmpty()) {
                        Text(
                            text = st.logLines.takeLast(4).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        is PackageUpdateState.Succeeded -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(20.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Packages updated (${st.mesaVersion})",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    if (st.restartRecommended) {
                        Text(
                            text = "Restart your Linux session from the desktop overlay to apply updated libraries.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }
        }
        is PackageUpdateState.Failed -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                shape = RoundedCornerShape(20.dp),
            ) {
                Text(
                    text = "Update failed: ${st.error}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        PackageUpdateState.Idle -> Unit
    }

    val allLogs = when (val st = state.updateState) {
        is PackageUpdateState.Running -> st.logLines
        is PackageUpdateState.Succeeded -> st.logLines
        is PackageUpdateState.Failed -> st.logLines
        PackageUpdateState.Idle -> emptyList()
    }
    AnimatedVisibility(visible = showLogs && allLogs.isNotEmpty()) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = allLogs.takeLast(30).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.padding(12.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GraphicsSection(state: SettingsUiState, callbacks: SettingsCallbacks) {
    SegmentedListGroup {
        SegmentedListItem(
            title = state.gpuTitle,
            subtitle = state.gpuSubtitle,
            icon = Icons.Rounded.Memory,
            position = SegmentPosition.TOP,
            trailingContent = {
                if (state.gpuProbing) {
                    LoadingIndicator(modifier = Modifier.size(32.dp))
                } else {
                    IconButton(onClick = callbacks.onRerunGpuProbe) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Re-run GPU probe")
                    }
                }
            },
        )
        val backends = GpuBackendMode.entries
        backends.forEachIndexed { idx, mode ->
            val pos = if (idx == backends.lastIndex) SegmentPosition.BOTTOM else SegmentPosition.MIDDLE
            SegmentedListItem(
                title = mode.displayName,
                position = pos,
                onClick = { callbacks.onSelectGpuBackend(mode) },
                trailingContent = {
                    RadioButton(
                        selected = state.gpuBackend == mode,
                        onClick = { callbacks.onSelectGpuBackend(mode) },
                    )
                },
            )
        }
    }

    if (state.gpuQuirks.isNotEmpty()) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            shape = RoundedCornerShape(20.dp),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Active Mali Quirks",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                state.gpuQuirks.forEach { q ->
                    Text(
                        text = "• $q",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
        }
    }

    // Reserved NPU Accelerator Bridge status card (SPEC.md §5.4 & §10.4)
    SegmentedListGroup {
        SegmentedListItem(
            title = "NPU Hardware Acceleration",
            subtitle = state.npuStatusSummary,
            icon = Icons.Rounded.Memory,
            position = SegmentPosition.SINGLE,
            trailingContent = { StatusPill(label = "Planned", positive = false) },
        )
    }
}

@Composable
private fun AudioSection(state: SettingsUiState, callbacks: SettingsCallbacks) {
    SegmentedListGroup {
        SegmentedSwitchItem(
            title = "Microphone capture",
            subtitle = "Streams Android AAudio 48 kHz mono input to Linux PulseAudio/PipeWire when enabled.",
            icon = Icons.Rounded.Mic,
            checked = state.micEnabled,
            onCheckedChange = callbacks.onToggleMic,
            position = SegmentPosition.SINGLE,
        )
    }

    Text(
        text = "AAudio Latency Mode",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
    ExpressiveButtonGroupSelector(
        options = AudioLatencyMode.entries,
        selected = state.audioLatencyMode,
        labelFor = {
            when (it) {
                AudioLatencyMode.AUTO -> "Auto"
                AudioLatencyMode.LOW_LATENCY -> "Low Latency"
                AudioLatencyMode.STANDARD -> "Standard"
            }
        },
        onSelected = callbacks.onSelectAudioLatency,
    )
}

@Composable
private fun CameraSection(state: SettingsUiState, callbacks: SettingsCallbacks) {
    SegmentedListGroup {
        SegmentedSwitchItem(
            title = "Internal camera bridge",
            subtitle = "Exposes Android cameras to PipeWire (Video/Source). Disabling immediately releases camera hardware.",
            icon = Icons.Rounded.Videocam,
            checked = state.cameraEnabled,
            onCheckedChange = callbacks.onToggleCamera,
            position = SegmentPosition.TOP,
        )
        SegmentedSwitchItem(
            title = "Legacy V4L2 /dev/video0 shim",
            subtitle = "Enables LD_PRELOAD libv4l2_droidlinux.so for ffmpeg, mpv, and legacy V4L2 apps.",
            checked = state.v4l2ShimEnabled,
            onCheckedChange = callbacks.onToggleV4l2Shim,
            position = SegmentPosition.BOTTOM,
        )
    }

    Text(
        text = "Active Camera Lens",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
    ExpressiveButtonGroupSelector(
        options = listOf(CameraLens.FRONT, CameraLens.BACK, CameraLens.AUTO),
        selected = state.cameraLens,
        labelFor = {
            when (it) {
                CameraLens.FRONT -> "Front"
                CameraLens.BACK -> "Back"
                CameraLens.AUTO -> "Auto"
            }
        },
        onSelected = callbacks.onSelectCameraLens,
    )

    Text(
        text = "Max Resolution & FPS",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
    ExpressiveButtonGroupSelector(
        options = CameraProfile.entries,
        selected = state.cameraProfile,
        labelFor = { it.key },
        onSelected = callbacks.onSelectCameraProfile,
    )
}

@Composable
private fun UserSection(
    state: SettingsUiState,
    callbacks: SettingsCallbacks,
    onOpenPasswordDialog: () -> Unit,
) {
    SegmentedListGroup {
        SegmentedListItem(
            title = state.fullName.ifBlank { state.username },
            subtitle = "Username: ${state.username} · Home: /home/${state.username}\nGroups: ${UserProvisioner.STANDARD_GROUPS.joinToString(", ")}",
            icon = Icons.Rounded.Person,
            position = SegmentPosition.TOP,
        )
        SegmentedSwitchItem(
            title = "Require password for sudo",
            subtitle = "Updates /etc/droidlinux/sudo-policy, sudoers, and Polkit immediately.",
            icon = Icons.Rounded.AdminPanelSettings,
            checked = state.sudoPasswordRequired,
            onCheckedChange = callbacks.onToggleSudoPassword,
            position = SegmentPosition.MIDDLE,
        )
        SegmentedListItem(
            title = "Change Linux password",
            subtitle = "Updates the SHA-512 hash stored in /etc/shadow for ${state.username}.",
            icon = Icons.Rounded.Key,
            position = SegmentPosition.BOTTOM,
            onClick = onOpenPasswordDialog,
        )
    }

    Text(
        text = "Execution Engine",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
    ExpressiveButtonGroupSelector(
        options = ExecutionEngine.entries,
        selected = state.executionEngine,
        labelFor = {
            when (it) {
                ExecutionEngine.NATIVE -> "Native Userland"
                ExecutionEngine.PROOT -> "PRoot Fallback"
            }
        },
        onSelected = callbacks.onSelectExecutionEngine,
    )
}

@Composable
private fun DisplaySection(state: SettingsUiState, callbacks: SettingsCallbacks) {
    Text(
        text = "App Theme (Material 3 Dynamic Color)",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp),
    )
    ExpressiveButtonGroupSelector(
        options = ThemeMode.entries,
        selected = state.themeMode,
        labelFor = { it.displayName },
        onSelected = callbacks.onSelectThemeMode,
    )

    SegmentedListGroup {
        SegmentedListItem(
            title = "Desktop Scale Factor (${state.desktopScalePercent}%)",
            subtitle = "Applies to nested KDE Plasma 6 Wayland output scaling.",
            icon = Icons.Rounded.DisplaySettings,
            position = SegmentPosition.TOP,
            trailingContent = { StatusPill(label = "${state.desktopScalePercent}%", positive = true) },
        )
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Slider(
                value = state.desktopScalePercent.toFloat(),
                onValueChange = { raw ->
                    val snapped = ((raw / 25f).roundToInt() * 25).coerceIn(100, 200)
                    callbacks.onChangeDesktopScale(snapped)
                },
                valueRange = 100f..200f,
                steps = 3,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        SegmentedSwitchItem(
            title = "Floating desktop helper overlay",
            subtitle = "Shows the collapsible corner button for keyboard, touch mode, mic/camera mute, and Settings.",
            icon = Icons.Rounded.TouchApp,
            checked = state.floatingOverlayVisible,
            onCheckedChange = callbacks.onToggleFloatingOverlay,
            position = SegmentPosition.BOTTOM,
        )
    }

    Text(
        text = "Default Touch Input Mode",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
    ExpressiveButtonGroupSelector(
        options = TouchMode.entries,
        selected = state.touchMode,
        labelFor = { it.displayName },
        onSelected = callbacks.onSelectTouchMode,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BackupSection(state: SettingsUiState, callbacks: SettingsCallbacks) {
    val isRunning = state.backupJobState is BackupJobState.Running

    ExpressiveButtonGroupSelector(
        options = BackupUiMode.entries,
        selected = state.backupMode,
        labelFor = { it.label },
        onSelected = callbacks.onSelectBackupMode,
    )

    SegmentedListGroup {
        SegmentedSwitchItem(
            title = "Encrypt backup with password",
            subtitle = "Uses Argon2id + chunked AES-256-GCM authenticated encryption (.dlbak). Passphrase is never stored.",
            icon = Icons.Rounded.Backup,
            checked = state.backupEncrypt,
            onCheckedChange = callbacks.onToggleBackupEncrypt,
            enabled = !isRunning,
            position = SegmentPosition.SINGLE,
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ExpressiveSplitActionButton(
            primaryLabel = if (isRunning) "Working…" else "Create backup",
            primaryIcon = Icons.Rounded.Backup,
            enabled = !isRunning,
            onPrimaryClick = callbacks.onCreateBackup,
            menuActions = listOf(
                SplitMenuAction("Full System backup") {
                    callbacks.onSelectBackupMode(BackupUiMode.FULL)
                    callbacks.onCreateBackup()
                },
                SplitMenuAction("User Data + Package List") {
                    callbacks.onSelectBackupMode(BackupUiMode.USERDATA_PKGS)
                    callbacks.onCreateBackup()
                },
            ),
        )
        FilledTonalButton(
            onClick = callbacks.onRestoreBackup,
            enabled = !isRunning,
        ) {
            Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Restore")
        }
    }

    when (val job = state.backupJobState) {
        is BackupJobState.Running -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                shape = RoundedCornerShape(20.dp),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "${if (job.isRestore) "Restoring" else "Backing up"}: ${job.progress.phase}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    LinearWavyProgressIndicator(
                        progress = { job.progress.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (job.progress.currentItem.isNotBlank()) {
                        Text(
                            text = job.progress.currentItem,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = callbacks.onCancelBackupJob) {
                        Text("Cancel")
                    }
                }
            }
        }
        is BackupJobState.Succeeded -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(20.dp),
            ) {
                Text(
                    text = job.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        is BackupJobState.Failed -> {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                shape = RoundedCornerShape(20.dp),
            ) {
                Text(
                    text = "Backup/Restore error: ${job.error}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        is BackupJobState.Cancelled -> {
            Text(
                text = "Backup/Restore cancelled.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        BackupJobState.Idle -> Unit
    }

    state.backupStatusMessage?.let { msg ->
        Text(
            text = msg,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun AboutSection(
    state: SettingsUiState,
    callbacks: SettingsCallbacks,
    onOpenCreditsDialog: () -> Unit,
) {
    SegmentedListGroup {
        SegmentedListItem(
            title = "Export diagnostic log bundle",
            subtitle = "Exports sanitized device, GPU probe, Wayland, audio, camera, and APT logs (never includes passwords or hashes).",
            icon = Icons.Rounded.BugReport,
            position = SegmentPosition.TOP,
            onClick = callbacks.onExportDiagnostics,
        )
        SegmentedListItem(
            title = "Credits & Open-Source Licenses",
            subtitle = "GPL-3.0, DroidDeck, MaliBridge by ASEbrahim, Mesa/PanVK, DirectAudio, cortex, KDE Plasma, Ubuntu.",
            icon = Icons.Rounded.Description,
            position = SegmentPosition.MIDDLE,
            onClick = onOpenCreditsDialog,
            modifier = Modifier.testTag("settings_credits_item"),
        )
        SegmentedListItem(
            title = "DroidLinux v${state.appVersionName}",
            subtitle = "Licensed under GNU GPL-3.0-or-later · MaliBridge by ASEbrahim (https://github.com/ASEbrahim/MaliBridge)",
            icon = Icons.Rounded.CheckCircle,
            position = SegmentPosition.BOTTOM,
        )
    }

    state.diagnosticsStatusMessage?.let { msg ->
        Text(
            text = msg,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun ChangePasswordDialog(
    username: String,
    onDismiss: () -> Unit,
    onConfirm: (CharArray) -> Unit,
) {
    var pw by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val valid = pw.length >= 4 && pw == confirm

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change Password for $username") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = pw,
                    onValueChange = { pw = it },
                    label = { Text("New password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = confirm,
                    onValueChange = { confirm = it },
                    label = { Text("Confirm new password") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    isError = confirm.isNotEmpty() && confirm != pw,
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(pw.toCharArray()) },
                enabled = valid,
            ) {
                Text("Update")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun BackupPassphraseDialog(
    prompt: PassphrasePromptState,
    onDismiss: () -> Unit,
    onConfirm: (CharArray) -> Unit,
) {
    var pass by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val valid = if (prompt.requireConfirmation) {
        pass.length >= 6 && pass == confirm
    } else {
        pass.isNotEmpty()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(prompt.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(prompt.description, style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("Backup passphrase") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                )
                if (prompt.requireConfirmation) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it },
                        label = { Text("Confirm passphrase") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        isError = confirm.isNotEmpty() && confirm != pass,
                        supportingText = {
                            if (pass.isNotEmpty() && pass.length < 6) {
                                Text("Use at least 6 characters")
                            } else if (confirm.isNotEmpty() && confirm != pass) {
                                Text("Passphrases do not match")
                            }
                        },
                        singleLine = true,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(pass.toCharArray()) },
                enabled = valid,
            ) {
                Text("Continue")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun CreditsAndLicensesDialog(
    noticeText: String,
    licensesMap: Map<String, String>,
    onDismiss: () -> Unit,
) {
    var activeTab by remember { mutableStateOf("NOTICE") }
    val bodyText = if (activeTab == "NOTICE") {
        noticeText.ifBlank {
            "DroidLinux (GPL-3.0-or-later)\nInspired by DroidDeck.\nIncludes MaliBridge by ASEbrahim (https://github.com/ASEbrahim/MaliBridge)."
        }
    } else {
        licensesMap[activeTab].orEmpty()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Credits & Open-Source Licenses") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val tabs = listOf("NOTICE") + licensesMap.keys.sorted()
                    tabs.take(4).forEach { tab ->
                        TextButton(
                            onClick = { activeTab = tab },
                            modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                        ) {
                            Text(
                                text = tab.removeSuffix(".txt"),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (activeTab == tab) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
                HorizontalDivider()
                Text(
                    text = bodyText,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("Close") }
        },
    )
}
