// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidlinux.app.BuildConfig
import org.droidlinux.app.assets.AssetIntegrityChecker
import org.droidlinux.app.runtime.DiagnosticLogExporter
import org.droidlinux.app.runtime.DroidLinuxPrefs
import org.droidlinux.app.runtime.ExecutionEngine
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.NativeGuest
import org.droidlinux.app.runtime.SystemEnvironmentSync
import org.droidlinux.app.runtime.ThemeMode
import org.droidlinux.app.runtime.UbuntuProManager
import org.droidlinux.app.runtime.UserProvisioner
import org.droidlinux.app.terminal.MainSessionActivity
import org.droidlinux.app.ui.DroidLinuxTheme
import org.droidlinux.app.ui.ExpandableProcessLogCard
import org.droidlinux.app.ui.ExpressiveSectionHeader
import org.droidlinux.app.ui.ExpressiveSegmentedGroup
import org.droidlinux.app.ui.ExpressiveSettingItem
import org.droidlinux.app.ui.ExpressiveStatusBanner
import org.droidlinux.app.ui.ExpressiveSwitchItem
import org.droidlinux.app.ui.rememberSafeDeviceInsets
import kotlin.math.roundToInt

/**
 * Material 3 Design Expressive Settings screen for Milestone 1.
 *
 * Reachable via:
 *  - Launcher long-press static shortcut (`res/xml/shortcuts.xml`)
 *  - Android App Info -> "Configure in app" (`android.intent.action.APPLICATION_PREFERENCES`)
 *  - Setup Wizard toolbar & Multi-Tab Terminal toolbar
 *
 * Shows ONLY sections implemented in Milestone 1:
 *  - User & Security (user info, sudo password toggle, change password, Native vs PRoot engine)
 *  - Ubuntu Pro (`esm-infra` & `esm-apps` live status, attach, detach)
 *  - Terminal & Appearance (font size, extra-keys toggle, Light/Dark/System theme)
 *  - Diagnostics & About (asset status, redacted log export, DroidDeck attribution & GPL-3.0 licenses)
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            var themeMode by remember { mutableStateOf(DroidLinuxPrefs.themeMode(this)) }
            DroidLinuxTheme(themeMode = themeMode) {
                SettingsScreen(
                    themeMode = themeMode,
                    onThemeModeChange = { next ->
                        themeMode = next
                        DroidLinuxPrefs.setThemeMode(this, next)
                    },
                    onBack = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsScreen(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val safe = rememberSafeDeviceInsets()
    val rootDir = remember { LinuxRuntime.rootDir(context) }

    var assetReport by remember { mutableStateOf(AssetIntegrityChecker.check(context, rootDir)) }
    val rootfsReady = remember(assetReport) { LinuxRuntime.isInstalled(context) }
    val prootAvailable = remember(assetReport) { NativeGuest.isProotAvailable(context) }

    val fullName = remember { DroidLinuxPrefs.fullName(context) }
    val username = remember { DroidLinuxPrefs.username(context) }
    var sudoRequirePassword by remember { mutableStateOf(DroidLinuxPrefs.sudoRequirePassword(context)) }
    val initialEngine = remember { DroidLinuxPrefs.executionEngine(context) }
    var engine by remember { mutableStateOf(initialEngine) }
    var engineRestartPending by remember { mutableStateOf(false) }
    var fontSizeSp by remember { mutableIntStateOf(DroidLinuxPrefs.terminalFontSizeSp(context)) }
    var showExtraKeys by remember { mutableStateOf(DroidLinuxPrefs.showExtraKeys(context)) }

    var proStatus by remember { mutableStateOf(DroidLinuxPrefs.cachedUbuntuProStatus(context)) }
    var proBusy by remember { mutableStateOf(false) }
    val proLogs = remember { mutableStateListOf<String>() }

    var localeConfig by remember { mutableStateOf(SystemEnvironmentSync.resolveHostConfig(context)) }
    var installedLangPackages by remember { mutableStateOf(DroidLinuxPrefs.installedLanguagePackages(context)) }
    var localeSyncBusy by remember { mutableStateOf(false) }
    var localeSyncNote by remember { mutableStateOf<String?>(null) }
    val localeSyncLogs = remember { mutableStateListOf<String>() }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }

    fun appendLocaleLog(line: String) {
        scope.launch(Dispatchers.Main) {
            if (localeSyncLogs.size >= 500) localeSyncLogs.removeAt(0)
            localeSyncLogs.add(line)
        }
    }

    fun launchLocaleSync(targetConfig: org.droidlinux.app.runtime.LinuxLocaleConfig) {
        if (localeSyncBusy || !rootfsReady) return
        localeSyncBusy = true
        localeSyncLogs.clear()
        localeSyncNote = "Syncing ${targetConfig.displayName} (${targetConfig.posixLocale}), keyboard '${targetConfig.xkbLayout}', ${targetConfig.timezoneId}…"
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                SystemEnvironmentSync.syncAndInstall(
                    context = context,
                    rootDir = rootDir,
                    config = targetConfig,
                    onStatus = { status ->
                        scope.launch(Dispatchers.Main) { localeSyncNote = status }
                    },
                    onLogLine = { line -> appendLocaleLog(line) },
                )
            }
            localeSyncBusy = false
            installedLangPackages = DroidLinuxPrefs.installedLanguagePackages(context)
            localeSyncNote = res.warning ?: res.message
            feedbackMessage = res.message
        }
    }

    fun restartSessionActivity() {
        val intent = Intent(context, MainSessionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        context.startActivity(intent)
        onBack()
    }

    // Re-read Android per-app language, keyboard, and timezone whenever Settings resumes
    // (for example, immediately after returning from Android's per-app Language picker).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, rootfsReady) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val updated = SystemEnvironmentSync.resolveHostConfig(context)
                localeConfig = updated
                installedLangPackages = DroidLinuxPrefs.installedLanguagePackages(context)
                if (rootfsReady && !localeSyncBusy && SystemEnvironmentSync.needsSync(context, updated)) {
                    launchLocaleSync(updated)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var pendingSudoPolicyChange by remember { mutableStateOf<Boolean?>(null) }
    var pendingEngineRestartDialog by remember { mutableStateOf<ExecutionEngine?>(null) }
    var showChangePasswordDialog by remember { mutableStateOf(false) }
    var showAttachProDialog by remember { mutableStateOf(false) }
    var showDetachProDialog by remember { mutableStateOf(false) }
    var legalDialogTitle by remember { mutableStateOf<String?>(null) }
    var legalDialogBody by remember { mutableStateOf("") }

    // Edge-to-edge layout: Material 3 surface fills behind status & nav bars with zero borders,
    // while top bar and scrollable items respect safe cutout & rounded-corner insets.
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar surface blends seamlessly into the status bar area.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = safe.topBarStart + 8.dp,
                        end = safe.topBarEnd + 8.dp,
                        top = safe.top + 8.dp,
                        bottom = 8.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                }
                Text(
                    text = "DroidLinux Settings",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = safe.bodyStart + 16.dp,
                        end = safe.bodyEnd + 16.dp,
                        top = 4.dp,
                        bottom = safe.bottom + 24.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (feedbackMessage != null) {
                    ExpressiveStatusBanner(
                        title = "Status",
                        message = feedbackMessage!!,
                        icon = Icons.Rounded.CheckCircle,
                    )
                }

                // =====================================================================
                // 1. User & Security
                // =====================================================================
                ExpressiveSectionHeader("User & Security")
                ExpressiveSegmentedGroup {
                    ExpressiveSettingItem(
                        title = "$fullName ($username)",
                        subtitle = "Home: /home/$username\nGroups: ${UserProvisioner.REQUIRED_GROUPS.joinToString(", ")}",
                        leadingIcon = Icons.Rounded.Person,
                        showDivider = true,
                    )
                    ExpressiveSwitchItem(
                        title = "Require password for sudo",
                        subtitle = if (sudoRequirePassword) {
                            "Password prompt enabled (/etc/droidlinux/sudo-policy)"
                        } else {
                            "Passwordless sudo enabled (NOPASSWD)"
                        },
                        leadingIcon = Icons.Rounded.Security,
                        checked = sudoRequirePassword,
                        enabled = rootfsReady,
                        showDivider = true,
                        onCheckedChange = { requested ->
                            pendingSudoPolicyChange = requested
                        },
                    )
                    ExpressiveSettingItem(
                        title = "Change Linux Password",
                        subtitle = if (rootfsReady) "Update /etc/shadow password hash for '$username'" else "Complete Setup first",
                        leadingIcon = Icons.Rounded.Key,
                        enabled = rootfsReady,
                        onClick = { showChangePasswordDialog = true },
                        showDivider = true,
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Memory,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Execution Engine",
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (prootAvailable) {
                                        "Native Userland is fastest; PRoot is available as fallback."
                                    } else {
                                        "Native Userland active (PRoot fallback binaries not bundled)."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            SegmentedButton(
                                selected = engine == ExecutionEngine.NATIVE,
                                onClick = {
                                    if (engine != ExecutionEngine.NATIVE) {
                                        engine = ExecutionEngine.NATIVE
                                        DroidLinuxPrefs.setExecutionEngine(context, ExecutionEngine.NATIVE)
                                        engineRestartPending = (engine != initialEngine)
                                        if (rootfsReady) pendingEngineRestartDialog = ExecutionEngine.NATIVE
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                                label = { Text("Native Userland") },
                            )
                            SegmentedButton(
                                selected = engine == ExecutionEngine.PROOT,
                                enabled = prootAvailable,
                                onClick = {
                                    if (engine != ExecutionEngine.PROOT) {
                                        engine = ExecutionEngine.PROOT
                                        DroidLinuxPrefs.setExecutionEngine(context, ExecutionEngine.PROOT)
                                        engineRestartPending = (engine != initialEngine)
                                        if (rootfsReady) pendingEngineRestartDialog = ExecutionEngine.PROOT
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                                label = { Text("PRoot Fallback") },
                            )
                        }

                        if (engineRestartPending && rootfsReady) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Restart DroidLinux to apply the new execution engine to active tabs.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                FilledTonalButton(onClick = { restartSessionActivity() }) {
                                    Text("Restart")
                                }
                            }
                        }
                    }
                }

                // =====================================================================
                // 2. Ubuntu Pro (esm-infra & esm-apps exclusively)
                // =====================================================================
                ExpressiveSectionHeader("Ubuntu Pro (10-Year LTS Security Updates)")
                ExpressiveSegmentedGroup {
                    if (proBusy) {
                        LinearWavyProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                    val statusSummary = buildString {
                        append(if (proStatus.attached) "Attached" else "Not attached")
                        append(" • esm-infra: ").append(if (proStatus.esmInfraEnabled) "enabled" else "off")
                        append(" • esm-apps: ").append(if (proStatus.esmAppsEnabled) "enabled" else "off")
                        if (!proStatus.expiresAt.isNullOrBlank()) {
                            append("\nValid until: ").append(proStatus.expiresAt)
                        }
                        if (!proStatus.errorMessage.isNullOrBlank()) {
                            append("\nNote: ").append(proStatus.errorMessage)
                        }
                    }
                    ExpressiveSettingItem(
                        title = "ESM Channels (esm-infra & esm-apps only)",
                        subtitle = statusSummary,
                        leadingIcon = Icons.Rounded.VerifiedUser,
                        showDivider = true,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!proStatus.attached) {
                            Button(
                                enabled = rootfsReady && !proBusy,
                                onClick = { showAttachProDialog = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Attach Token")
                            }
                        } else {
                            OutlinedButton(
                                enabled = rootfsReady && !proBusy,
                                onClick = { showDetachProDialog = true },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Detach")
                            }
                        }

                        FilledTonalButton(
                            enabled = rootfsReady && !proBusy,
                            onClick = {
                                proBusy = true
                                scope.launch {
                                    val refreshed = withContext(Dispatchers.IO) {
                                        UbuntuProManager.queryStatus(context)
                                    }
                                    proStatus = refreshed
                                    proBusy = false
                                }
                            },
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Refresh")
                        }
                    }
                    if (proBusy || proLogs.isNotEmpty()) {
                        ExpandableProcessLogCard(
                            lines = proLogs,
                            title = "Ubuntu Pro Logs",
                            initiallyExpanded = false,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }

                // =====================================================================
                // 3. Language, Keyboard & Timezone (Android 13+ Per-App Language Sync)
                // =====================================================================
                ExpressiveSectionHeader("Language, Keyboard & Timezone")
                ExpressiveSegmentedGroup {
                    if (localeSyncBusy) {
                        LinearWavyProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                    val langSource = if (localeConfig.isPerAppOverride) "Android per-app language" else "Android system language"
                    ExpressiveSettingItem(
                        title = "App Language (${localeConfig.displayName})",
                        subtitle = "$langSource (${localeConfig.bcp47Tag}) — tap to choose a custom language in Android Settings",
                        leadingIcon = Icons.Rounded.Language,
                        showDivider = true,
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_APP_LOCALE_SETTINGS,
                                Uri.parse("package:${context.packageName}"),
                            )
                            runCatching { context.startActivity(intent) }
                        },
                    )
                    val resolvedPackagesText = when {
                        installedLangPackages.isNotEmpty() -> installedLangPackages.joinToString(", ")
                        else -> localeConfig.languagePackPackages.joinToString(", ") + " (pending sync)"
                    }
                    ExpressiveSettingItem(
                        title = "Synced Linux Environment",
                        subtitle = buildString {
                            append("Locale: ").append(localeConfig.posixLocale).append('\n')
                            append("Language packages: ").append(resolvedPackagesText).append('\n')
                            append("Keyboard: ").append(localeConfig.xkbLayout)
                            if (localeConfig.xkbVariant.isNotEmpty()) append(" (").append(localeConfig.xkbVariant).append(")")
                            append(" • Timezone: ").append(localeConfig.timezoneId)
                            if (!localeSyncNote.isNullOrBlank()) {
                                append("\n").append(localeSyncNote)
                            }
                        },
                        leadingIcon = Icons.Rounded.Keyboard,
                        showDivider = true,
                    )
                    ExpressiveSettingItem(
                        title = "Install Language Pack & Sync Now",
                        subtitle = if (rootfsReady) {
                            "Installs Ubuntu language packages and updates locale, keyboard, and tzdata"
                        } else {
                            "Complete Setup first"
                        },
                        leadingIcon = Icons.Rounded.Refresh,
                        enabled = rootfsReady && !localeSyncBusy,
                        showDivider = localeSyncBusy || localeSyncLogs.isNotEmpty(),
                        onClick = {
                            val current = SystemEnvironmentSync.resolveHostConfig(context)
                            localeConfig = current
                            launchLocaleSync(current)
                        },
                    )
                    if (localeSyncBusy || localeSyncLogs.isNotEmpty()) {
                        ExpandableProcessLogCard(
                            lines = localeSyncLogs,
                            title = "Sync Logs",
                            initiallyExpanded = false,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }
                }

                // =====================================================================
                // 4. Terminal & Appearance
                // =====================================================================
                ExpressiveSectionHeader("Terminal & Appearance")
                ExpressiveSegmentedGroup {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.Terminal,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text("Terminal Font Size", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            }
                            Text("${fontSizeSp}sp", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        }
                        val fontSliderState = remember {
                            SliderState(
                                value = fontSizeSp.toFloat(),
                                steps = 13,
                                trackRange = 10f..24f,
                            )
                        }
                        Slider(
                            state = fontSliderState,
                            onValueChange = { next ->
                                val rounded = next.roundToInt().coerceIn(10, 24)
                                fontSliderState.value = rounded.toFloat()
                                fontSizeSp = rounded
                                DroidLinuxPrefs.setTerminalFontSizeSp(context, rounded)
                            },
                        )
                    }
                    ExpressiveSwitchItem(
                        title = "Show Extra-Keys Bar",
                        subtitle = "Esc, Tab, Ctrl, Alt, arrows, Home/End/PgUp/PgDn above the keyboard",
                        leadingIcon = Icons.Rounded.Keyboard,
                        checked = showExtraKeys,
                        showDivider = true,
                        onCheckedChange = { next ->
                            showExtraKeys = next
                            DroidLinuxPrefs.setShowExtraKeys(context, next)
                        },
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Theme Mode", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            val modes = listOf(
                                ThemeMode.SYSTEM to "System",
                                ThemeMode.LIGHT to "Light",
                                ThemeMode.DARK to "Dark",
                            )
                            modes.forEachIndexed { idx, (mode, label) ->
                                SegmentedButton(
                                    selected = themeMode == mode,
                                    onClick = { onThemeModeChange(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = modes.size),
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                }

                // =====================================================================
                // 5. Diagnostics & About
                // =====================================================================
                ExpressiveSectionHeader("Diagnostics & About")
                ExpressiveSegmentedGroup {
                    assetReport.items.forEachIndexed { idx, item ->
                        ExpressiveSettingItem(
                            title = item.displayName,
                            subtitle = item.detail,
                            leadingIcon = if (item.present) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            showDivider = true,
                        )
                    }
                    ExpressiveSettingItem(
                        title = "Re-check Package Assets",
                        subtitle = "Verify rootfs manifest and native libraries",
                        leadingIcon = Icons.Rounded.Refresh,
                        showDivider = true,
                        onClick = {
                            assetReport = AssetIntegrityChecker.check(context, rootDir)
                            feedbackMessage = if (assetReport.isReadyToRun) {
                                "All required Milestone 1 assets verified."
                            } else {
                                "Missing ${assetReport.missingRequired.size} required package asset(s)."
                            }
                        },
                    )
                    ExpressiveSettingItem(
                        title = "Export Diagnostic Log",
                        subtitle = "Shares hardware, asset status, and redacted logcat",
                        leadingIcon = Icons.Rounded.BugReport,
                        showDivider = true,
                        onClick = {
                            val share = DiagnosticLogExporter.createShareIntent(context)
                            context.startActivity(Intent.createChooser(share, "Share DroidLinux Diagnostics"))
                        },
                    )
                    ExpressiveSettingItem(
                        title = "Upstream Credits & NOTICE",
                        subtitle = "Heavily inspired by DroidDeck, cortex, and Termux (GPL-3.0)",
                        leadingIcon = Icons.Rounded.Description,
                        showDivider = true,
                        onClick = {
                            legalDialogTitle = "NOTICE & Upstream Credits"
                            legalDialogBody = readAssetOrFallback(context, "NOTICE")
                        },
                    )
                    ExpressiveSettingItem(
                        title = "GNU GPL-3.0 License",
                        subtitle = "DroidLinux ${BuildConfig.VERSION_NAME} • Copyright (C) 2026 Fede2782",
                        leadingIcon = Icons.Rounded.Description,
                        onClick = {
                            legalDialogTitle = "GNU General Public License v3.0"
                            legalDialogBody = readAssetOrFallback(context, "LICENSES/GPL-3.0.txt")
                        },
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    if (pendingSudoPolicyChange != null) {
        val nextRequirePw = pendingSudoPolicyChange!!
        AlertDialog(
            onDismissRequest = { pendingSudoPolicyChange = null },
            title = {
                Text(if (nextRequirePw) "Require Password for sudo?" else "Disable sudo Password Prompt?")
            },
            text = {
                Text(
                    if (nextRequirePw) {
                        "This updates /etc/droidlinux/sudo-policy and clears any cached sudo timestamps so sudo asks for your Linux password again. Active terminal tabs stay open."
                    } else {
                        "This enables passwordless sudo (NOPASSWD) for '$username' in /etc/droidlinux/sudo-policy. Active terminal tabs stay open."
                    },
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingSudoPolicyChange = null
                        sudoRequirePassword = nextRequirePw
                        DroidLinuxPrefs.setSudoRequirePassword(context, nextRequirePw)
                        if (rootfsReady) {
                            UserProvisioner.updateSudoPolicy(rootDir, username, nextRequirePw)
                            feedbackMessage = if (nextRequirePw) {
                                "sudo now requires your password."
                            } else {
                                "sudo password requirement disabled."
                            }
                        }
                    },
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { pendingSudoPolicyChange = null }) { Text("Cancel") }
            },
        )
    }

    if (pendingEngineRestartDialog != null) {
        val chosen = pendingEngineRestartDialog!!
        val label = if (chosen == ExecutionEngine.NATIVE) "Native Userland" else "PRoot Fallback"
        AlertDialog(
            onDismissRequest = { pendingEngineRestartDialog = null },
            title = { Text("Restart Required") },
            text = {
                Text("Execution Engine was changed to $label. Restart DroidLinux now so your terminal session runs with $label (open tabs will be restarted), or apply it next time you open the app.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingEngineRestartDialog = null
                        restartSessionActivity()
                    },
                ) { Text("Restart Now") }
            },
            dismissButton = {
                TextButton(onClick = { pendingEngineRestartDialog = null }) { Text("Later") }
            },
        )
    }

    if (showChangePasswordDialog) {
        ChangePasswordDialog(
            username = username,
            onDismiss = { showChangePasswordDialog = false },
            onSave = { newPassword ->
                UserProvisioner.changePassword(rootDir, username, newPassword.toCharArray())
                showChangePasswordDialog = false
                feedbackMessage = "Password updated in /etc/shadow for '$username'."
            },
        )
    }

    if (showAttachProDialog) {
        AttachUbuntuProDialog(
            onDismiss = { showAttachProDialog = false },
            onOpenDashboard = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UbuntuProManager.PRO_DASHBOARD_URL)))
                }
            },
            onAttach = { token ->
                showAttachProDialog = false
                proBusy = true
                proLogs.clear()
                proLogs.add("==> Attaching Ubuntu Pro (esm-infra & esm-apps)…")
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        UbuntuProManager.attach(context, token) { line ->
                            scope.launch(Dispatchers.Main) {
                                if (proLogs.size >= 500) proLogs.removeAt(0)
                                proLogs.add(line)
                            }
                        }
                    }
                    proStatus = result
                    proBusy = false
                    feedbackMessage = if (result.errorMessage == null && result.attached) {
                        "Ubuntu Pro attached (esm-infra & esm-apps active)."
                    } else {
                        result.errorMessage ?: "Ubuntu Pro attach did not complete."
                    }
                }
            },
        )
    }

    if (showDetachProDialog) {
        AlertDialog(
            onDismissRequest = { showDetachProDialog = false },
            title = { Text("Detach Ubuntu Pro?") },
            text = { Text("This disables esm-infra and esm-apps security update repositories on this device.") },
            confirmButton = {
                Button(
                    onClick = {
                        showDetachProDialog = false
                        proBusy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { UbuntuProManager.detach(context) }
                            proStatus = result
                            proBusy = false
                            feedbackMessage = result.errorMessage ?: "Ubuntu Pro detached."
                        }
                    },
                ) { Text("Detach") }
            },
            dismissButton = {
                TextButton(onClick = { showDetachProDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (legalDialogTitle != null) {
        AlertDialog(
            onDismissRequest = { legalDialogTitle = null },
            title = { Text(legalDialogTitle!!) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = legalDialogBody,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { legalDialogTitle = null }) { Text("Close") }
            },
        )
    }
}

@Composable
private fun ChangePasswordDialog(
    username: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val pwState = rememberTextFieldState()
    val confirmState = rememberTextFieldState()
    var visible by remember { mutableStateOf(false) }
    val pw = pwState.text.toString()
    val confirm = confirmState.text.toString()
    val error = if (pw.isNotEmpty() || confirm.isNotEmpty()) {
        UserProvisioner.validatePassword(pw, confirm)
    } else {
        null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change Password ($username)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val mode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped
                OutlinedSecureTextField(
                    state = pwState,
                    label = { Text("New Password") },
                    textObfuscationMode = mode,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                        }
                    },
                )
                OutlinedSecureTextField(
                    state = confirmState,
                    label = { Text("Confirm Password") },
                    isError = error != null,
                    supportingText = { if (error != null) Text(error) },
                    textObfuscationMode = mode,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = {
            Button(
                enabled = UserProvisioner.validatePassword(pw, confirm) == null,
                onClick = { onSave(pw) },
            ) { Text("Update") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun AttachUbuntuProDialog(
    onDismiss: () -> Unit,
    onOpenDashboard: () -> Unit,
    onAttach: (String) -> Unit,
) {
    val tokenState = rememberTextFieldState()
    var visible by remember { mutableStateOf(false) }
    val token = tokenState.text.toString()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Attach Ubuntu Pro") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Enables exclusively esm-infra and esm-apps for 10 years of userspace security updates (livepatch is never enabled). The token is shredded immediately after attaching.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedSecureTextField(
                    state = tokenState,
                    label = { Text("Ubuntu Pro Token") },
                    textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null)
                        }
                    },
                )
                TextButton(onClick = onOpenDashboard) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Get a free token at ubuntu.com/pro")
                }
            }
        },
        confirmButton = {
            Button(
                enabled = token.trim().isNotEmpty(),
                onClick = { onAttach(token.trim()) },
            ) { Text("Attach") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun readAssetOrFallback(context: android.content.Context, path: String): String =
    runCatching { context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() } }
        .getOrElse { "Unable to load $path" }
