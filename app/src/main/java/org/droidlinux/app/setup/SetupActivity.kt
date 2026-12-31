// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.setup

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidlinux.app.assets.AssetCheckReport
import org.droidlinux.app.assets.AssetIntegrityChecker
import org.droidlinux.app.assets.MissingAssetsScreen
import org.droidlinux.app.runtime.DroidLinuxPrefs
import org.droidlinux.app.runtime.LinuxNetworkLinkComponent
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.NativeGuest
import org.droidlinux.app.runtime.SystemEnvironmentSync
import org.droidlinux.app.runtime.UbuntuProManager
import org.droidlinux.app.runtime.UbuntuProStatus
import org.droidlinux.app.runtime.UserProvisioner
import org.droidlinux.app.settings.SettingsActivity
import org.droidlinux.app.terminal.MainSessionActivity
import org.droidlinux.app.ui.DroidLinuxTheme
import org.droidlinux.app.ui.ExpandableProcessLogCard
import org.droidlinux.app.ui.ExpressiveSegmentedGroup
import org.droidlinux.app.ui.ExpressiveSettingItem
import org.droidlinux.app.ui.ExpressiveStatusBanner
import org.droidlinux.app.ui.ExpressiveSwitchItem
import org.droidlinux.app.ui.rememberSafeDeviceInsets

/**
 * First-Boot Setup Wizard (Material 3 Design Expressive) for Milestone 1:
 *  1. Welcome + live asset integrity verification
 *  2. Milestone 1 permissions (POST_NOTIFICATIONS + optional Ignore Battery Optimizations)
 *  3. Linux User Account (Full Name, Username, Password, sudo password toggle, groups)
 *  4. Optional Ubuntu Pro Attachment (enables exclusively `esm-infra` and `esm-apps`)
 *  5. Rootfs extraction, user provisioning, and optional Ubuntu Pro attach -> Terminal
 */
class SetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val themeMode = remember { DroidLinuxPrefs.themeMode(this) }
            DroidLinuxTheme(themeMode = themeMode) {
                SetupWizardHost(
                    onOpenSettings = {
                        startActivity(Intent(this, SettingsActivity::class.java))
                    },
                    onSetupFinished = {
                        val intent = Intent(this, MainSessionActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        }
                        startActivity(intent)
                        finish()
                    },
                    onExit = { finishAffinity() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SetupWizardHost(
    onOpenSettings: () -> Unit,
    onSetupFinished: () -> Unit,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val safe = rememberSafeDeviceInsets()

    var assetReport by remember {
        mutableStateOf(AssetIntegrityChecker.check(context, LinuxRuntime.rootDir(context)))
    }

    // If required Milestone 1 rootfs or native assets are absent, show the non-crashing blocker.
    if (!assetReport.isReadyToRun) {
        MissingAssetsScreen(
            report = assetReport,
            onRecheck = {
                assetReport = AssetIntegrityChecker.check(context, LinuxRuntime.rootDir(context))
            },
            onOpenSettings = onOpenSettings,
            onExit = onExit,
        )
        return
    }

    var step by remember { mutableIntStateOf(0) }

    // Step 2: Permissions state
    var notificationsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var batteryUnrestricted by remember {
        mutableStateOf(isIgnoringBatteryOptimizations(context))
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted
    }

    val batteryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        batteryUnrestricted = isIgnoringBatteryOptimizations(context)
    }

    // Step 3: User account fields (username auto-derived from first word of Full Name until edited)
    var fullName by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var usernameEditedManually by remember { mutableStateOf(false) }
    val passwordState = rememberTextFieldState()
    val confirmPasswordState = rememberTextFieldState()
    var showPassword by remember { mutableStateOf(false) }
    var sudoRequirePassword by remember { mutableStateOf(true) }

    // Step 4: Ubuntu Pro (optional)
    val proTokenState = rememberTextFieldState()
    var showProToken by remember { mutableStateOf(false) }
    var showSkipUbuntuProDialog by remember { mutableStateOf(false) }

    // Step 5: Provisioning progress & expandable live logs
    var provisioningStarted by remember { mutableStateOf(false) }
    var provisioningProgress by remember { mutableFloatStateOf(0f) }
    var provisioningStatus by remember { mutableStateOf("Preparing Ubuntu 26.04 LTS…") }
    var provisioningError by remember { mutableStateOf<String?>(null) }
    var provisioningDone by remember { mutableStateOf(false) }
    var proAttachResult by remember { mutableStateOf<UbuntuProStatus?>(null) }
    val provisioningLogs = remember { mutableStateListOf<String>() }

    fun appendSetupLog(line: String) {
        scope.launch(Dispatchers.Main) {
            if (provisioningLogs.size >= 800) provisioningLogs.removeAt(0)
            provisioningLogs.add(line)
        }
    }

    fun runProvisioning() {
        provisioningStarted = true
        provisioningError = null
        provisioningDone = false
        provisioningProgress = 0.02f
        provisioningStatus = "Starting Milestone 1 provisioning…"
        provisioningLogs.clear()
        provisioningLogs.add("==> Starting Ubuntu 26.04 LTS setup")

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val root = LinuxRuntime.rootDir(context)

                    // Phase 1: Extract Ubuntu 26.04 LTS base rootfs & verify SHA-256.
                    appendSetupLog("==> Phase 1: Extracting Ubuntu 26.04 LTS base rootfs")
                    LinuxRuntime.extractRootfsFromAssets(context, assetReport) { progress, label ->
                        provisioningProgress = (progress * 0.65f).coerceIn(0.02f, 0.65f)
                        provisioningStatus = label
                    }
                    appendSetupLog("==> Rootfs extracted & verified")

                    // Phase 2: Prepare Native Userland (relative symlinks, seccomp patch, NSS, RUNPATH).
                    provisioningProgress = 0.72f
                    provisioningStatus = "Preparing Native Userland (seccomp, DNS & symlinks)…"
                    appendSetupLog("==> Phase 2: Preparing Native Userland (symlinks, seccomp, NSS, RUNPATH)")
                    NativeGuest.prepare(root)

                    // Phase 3: Publish dynamic DNS & start Android-backed GuestNameService/GuestDnsServer.
                    provisioningProgress = 0.78f
                    provisioningStatus = "Starting Android-backed DNS resolver…"
                    appendSetupLog("==> Phase 3: Starting GuestNameService & GuestDnsServer")
                    LinuxNetworkLinkComponent(context, root).publishNow()

                    // Phase 4: Provision configured non-root user, groups, /etc/shadow, and sudo policy.
                    provisioningProgress = 0.84f
                    provisioningStatus = "Creating Linux user '$username' and groups…"
                    val cleanFullName = UserProvisioner.sanitizeFullName(fullName.ifBlank { username })
                    appendSetupLog("==> Phase 4: Provisioning user '${username.trim()}' (sudo password=$sudoRequirePassword)")
                    UserProvisioner.provisionUser(
                        rootDir = root,
                        fullNameRaw = cleanFullName,
                        username = username.trim(),
                        passwordChars = passwordState.text.toString().toCharArray(),
                        sudoRequirePassword = sudoRequirePassword,
                    )
                    DroidLinuxPrefs.saveUserAccount(
                        context = context,
                        fullName = cleanFullName,
                        username = username.trim(),
                        sudoRequirePassword = sudoRequirePassword,
                    )
                    // Clear in-memory password state once hashed to /etc/shadow.
                    withContext(Dispatchers.Main) {
                        passwordState.clearText()
                        confirmPasswordState.clearText()
                    }

                    // Phase 4b: Sync Android per-app language, install Ubuntu language packs,
                    // configure /etc/default/keyboard, generate unpacked locales, and apply tzdata.
                    provisioningProgress = 0.87f
                    val hostLocale = SystemEnvironmentSync.resolveHostConfig(context)
                    val syncRes = SystemEnvironmentSync.syncAndInstall(
                        context = context,
                        rootDir = root,
                        config = hostLocale,
                        onStatus = { status -> provisioningStatus = status },
                        onLogLine = { line -> appendSetupLog(line) },
                    )
                    if (syncRes.warning != null) {
                        provisioningStatus = syncRes.warning
                    }

                    // Phase 5: Optional Ubuntu Pro attachment (exclusively esm-infra & esm-apps).
                    val trimmedToken = proTokenState.text.toString().trim()
                    if (trimmedToken.isNotEmpty()) {
                        provisioningProgress = 0.94f
                        provisioningStatus = "Attaching Ubuntu Pro (esm-infra & esm-apps)…"
                        appendSetupLog("==> Phase 5: Attaching Ubuntu Pro (esm-infra & esm-apps)")
                        val status = UbuntuProManager.attach(context, trimmedToken) { line ->
                            appendSetupLog(line)
                        }
                        proAttachResult = status
                        withContext(Dispatchers.Main) { proTokenState.clearText() }
                    }

                    DroidLinuxPrefs.setSetupComplete(context, true)
                    provisioningProgress = 1.0f
                    provisioningStatus = "Ubuntu 26.04 LTS is ready!"
                    appendSetupLog("==> Setup complete!")
                    provisioningDone = true
                }
            } catch (e: Exception) {
                appendSetupLog("!! ERROR: ${e.message ?: e}")
                provisioningError = e.message ?: e.toString()
            }
        }
    }

    // Edge-to-edge layout: Material 3 surface fills the entire display including status & nav bars,
    // while interactive header, scrollable body, and footer respect `safe` insets cleanly.
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top wizard progress header (extends cleanly beneath status bar & camera cutout).
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = safe.topBarStart + 20.dp,
                        end = safe.topBarEnd + 20.dp,
                        top = safe.top + 8.dp,
                        bottom = 8.dp,
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Step ${step + 1} of 5",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Open Settings")
                    }
                }

                LinearWavyProgressIndicator(
                    progress = { (step + 1) / 5f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = safe.bodyStart + 20.dp,
                        end = safe.bodyEnd + 20.dp,
                        top = 12.dp,
                        bottom = if (step == 4) safe.bottom + 20.dp else 12.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (step) {
                    0 -> WelcomeStep(assetReport = assetReport)

                    1 -> PermissionsStep(
                        notificationsGranted = notificationsGranted,
                        batteryUnrestricted = batteryUnrestricted,
                        onRequestNotifications = {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        },
                        onRequestBatteryUnrestricted = {
                            val intent = createBatteryOptIntent(context.packageName)
                            batteryLauncher.launch(intent)
                        },
                    )

                    2 -> UserAccountStep(
                        fullName = fullName,
                        onFullNameChange = { nextName ->
                            fullName = nextName
                            if (!usernameEditedManually) {
                                username = UserProvisioner.deriveUsernameFromFullName(nextName)
                            }
                        },
                        username = username,
                        onUsernameChange = { nextUser ->
                            val normalized = nextUser.lowercase()
                            username = normalized
                            usernameEditedManually = normalized.isNotEmpty()
                        },
                        passwordState = passwordState,
                        confirmPasswordState = confirmPasswordState,
                        showPassword = showPassword,
                        onToggleShowPassword = { showPassword = !showPassword },
                        sudoRequirePassword = sudoRequirePassword,
                        onSudoRequirePasswordChange = { sudoRequirePassword = it },
                    )

                    3 -> UbuntuProStep(
                        tokenState = proTokenState,
                        showToken = showProToken,
                        onToggleShowToken = { showProToken = !showProToken },
                        onOpenDashboard = {
                            val browser = Intent(Intent.ACTION_VIEW, Uri.parse(UbuntuProManager.PRO_DASHBOARD_URL))
                            runCatching { context.startActivity(browser) }
                        },
                    )

                    4 -> {
                        LaunchedEffect(Unit) {
                            if (!provisioningStarted) runProvisioning()
                        }
                        ProvisioningStep(
                            progress = provisioningProgress,
                            statusText = provisioningStatus,
                            errorText = provisioningError,
                            done = provisioningDone,
                            proStatus = proAttachResult,
                            logs = provisioningLogs,
                            onRetry = { runProvisioning() },
                            onLaunchTerminal = onSetupFinished,
                        )
                    }
                }
            }

            // Bottom wizard navigation bar (surface extends behind navigation gesture handle).
            if (step < 4) {
                val canAdvance = when (step) {
                    2 -> UserProvisioner.validateUsername(username.trim()) == null &&
                        UserProvisioner.validatePassword(
                            passwordState.text.toString(),
                            confirmPasswordState.text.toString(),
                        ) == null
                    else -> true
                }
                val hasProToken = proTokenState.text.toString().trim().isNotEmpty()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = safe.bottomBarStart + 20.dp,
                            end = safe.bottomBarEnd + 20.dp,
                            top = 10.dp,
                            bottom = safe.bottom + 14.dp,
                        ),
                ) {
                    if (step == 3) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                enabled = canAdvance,
                                onClick = {
                                    if (hasProToken) {
                                        step = 4
                                    } else {
                                        showSkipUbuntuProDialog = true
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (hasProToken) "Attach & Install" else "Install & Start",
                                    maxLines = 1,
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                            }

                            TextButton(
                                onClick = { step-- },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Back", maxLines = 1)
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (step > 0) {
                                OutlinedButton(
                                    onClick = { step-- },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Back", maxLines = 1)
                                }
                            }

                            Button(
                                enabled = canAdvance,
                                onClick = { step++ },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Continue", maxLines = 1)
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSkipUbuntuProDialog) {
        AlertDialog(
            onDismissRequest = { showSkipUbuntuProDialog = false },
            icon = { Icon(Icons.Rounded.VerifiedUser, contentDescription = null) },
            title = { Text("Continue without Ubuntu Pro?") },
            text = {
                Text(
                    "You can enable Ubuntu Pro (esm-infra & esm-apps) any time later in Settings.",
                )
            },
            dismissButton = {
                TextButton(onClick = { showSkipUbuntuProDialog = false }) {
                    Text("Go Back")
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSkipUbuntuProDialog = false
                        proTokenState.clearText()
                        step = 4
                    },
                ) {
                    Text("Proceed with Install")
                }
            },
        )
    }
}

@Composable
private fun WelcomeStep(assetReport: AssetCheckReport) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(36.dp),
        )
        Column {
            Text(
                text = "Welcome to DroidLinux",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Ubuntu 26.04 LTS on Android — no root required.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    ExpressiveStatusBanner(
        title = "Milestone 1 Environment Ready",
        message = "DroidLinux will set up your Ubuntu 26.04 LTS arm64 environment, create your personal non-root user account, optionally enable Ubuntu Pro security updates, and open a Multi-Tab Terminal.",
        icon = Icons.Rounded.CheckCircle,
    )

    ExpressiveSegmentedGroup {
        assetReport.items.forEachIndexed { index, item ->
            ExpressiveSettingItem(
                title = item.displayName,
                subtitle = item.detail,
                leadingIcon = if (item.present) Icons.Rounded.CheckCircle else Icons.Rounded.Key,
                showDivider = index < assetReport.items.lastIndex,
            )
        }
    }
}

@Composable
private fun PermissionsStep(
    notificationsGranted: Boolean,
    batteryUnrestricted: Boolean,
    onRequestNotifications: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
) {
    Text(
        text = "Permissions",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
    )
    Text(
        text = "DroidLinux only requests permissions needed by active features. Both options below are recommended so background sessions remain stable.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    ExpressiveSegmentedGroup {
        ExpressiveSettingItem(
            title = "Notifications",
            subtitle = if (notificationsGranted) "Granted — session status notifications enabled" else "Allows session status alerts",
            leadingIcon = Icons.Rounded.Notifications,
            showDivider = true,
            trailing = {
                if (notificationsGranted) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = "Granted", tint = MaterialTheme.colorScheme.primary)
                } else {
                    FilledTonalButton(onClick = onRequestNotifications) { Text("Allow") }
                }
            },
        )
        ExpressiveSettingItem(
            title = "Unrestricted Battery (Optional)",
            subtitle = if (batteryUnrestricted) "Granted — Linux shells stay alive while multitasking" else "Prevents Android from freezing active shells in the background",
            leadingIcon = Icons.Rounded.BatteryChargingFull,
            trailing = {
                if (batteryUnrestricted) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = "Granted", tint = MaterialTheme.colorScheme.primary)
                } else {
                    FilledTonalButton(onClick = onRequestBatteryUnrestricted) { Text("Allow") }
                }
            },
        )
    }
}

@Composable
private fun UserAccountStep(
    fullName: String,
    onFullNameChange: (String) -> Unit,
    username: String,
    onUsernameChange: (String) -> Unit,
    passwordState: TextFieldState,
    confirmPasswordState: TextFieldState,
    showPassword: Boolean,
    onToggleShowPassword: () -> Unit,
    sudoRequirePassword: Boolean,
    onSudoRequirePasswordChange: (Boolean) -> Unit,
) {
    val usernameError = UserProvisioner.validateUsername(username.trim())
    val password = passwordState.text.toString()
    val confirmPassword = confirmPasswordState.text.toString()
    val passwordError = if (password.isNotEmpty() || confirmPassword.isNotEmpty()) {
        UserProvisioner.validatePassword(password, confirmPassword)
    } else {
        null
    }

    Text(
        text = "Create Linux User",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
    )
    Text(
        text = "DroidLinux logs directly into your own non-root account at /home/${username.trim().ifEmpty { "user" }}.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    OutlinedTextField(
        value = fullName,
        onValueChange = onFullNameChange,
        label = { Text("Full Name") },
        placeholder = { Text("e.g. Marco Rossi") },
        leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    OutlinedTextField(
        value = username,
        onValueChange = onUsernameChange,
        label = { Text("Username") },
        placeholder = { Text("Auto-filled from Full Name (e.g. marco)") },
        isError = username.isNotEmpty() && usernameError != null,
        supportingText = {
            Text(
                when {
                    username.isEmpty() -> "Auto-filled from the first word of Full Name"
                    usernameError != null -> usernameError
                    else -> "Home directory: /home/${username.trim()}"
                },
            )
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    val obfuscationMode = if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped
    OutlinedSecureTextField(
        state = passwordState,
        label = { Text("Password") },
        textObfuscationMode = obfuscationMode,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = onToggleShowPassword) {
                Icon(
                    imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = "Toggle password visibility",
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )

    OutlinedSecureTextField(
        state = confirmPasswordState,
        label = { Text("Confirm Password") },
        isError = passwordError != null,
        supportingText = { if (passwordError != null) Text(passwordError) },
        textObfuscationMode = obfuscationMode,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )

    ExpressiveSegmentedGroup {
        ExpressiveSwitchItem(
            title = "Require password for sudo",
            subtitle = if (sudoRequirePassword) {
                "sudo prompts for your password (5-minute session cache)"
            } else {
                "sudo elevates without prompting (NOPASSWD)"
            },
            leadingIcon = Icons.Rounded.Security,
            checked = sudoRequirePassword,
            onCheckedChange = onSudoRequirePasswordChange,
            showDivider = true,
        )
        ExpressiveSettingItem(
            title = "Standard Linux Groups",
            subtitle = UserProvisioner.REQUIRED_GROUPS.joinToString(", "),
            leadingIcon = Icons.Rounded.VerifiedUser,
        )
    }
}

@Composable
private fun UbuntuProStep(
    tokenState: TextFieldState,
    showToken: Boolean,
    onToggleShowToken: () -> Unit,
    onOpenDashboard: () -> Unit,
) {
    Text(
        text = "Ubuntu Pro (Optional)",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
    )
    Text(
        text = "Attach a free personal Ubuntu Pro subscription to receive 10 years of Ubuntu 26.04 LTS security updates.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    ExpressiveStatusBanner(
        title = "esm-infra & esm-apps Exclusively",
        message = "DroidLinux configures ubuntu-pro-client strictly for esm-infra and esm-apps userspace security channels. Kernel services like Livepatch are never enabled because Android manages the kernel. Your token is used once via a 0600 temp file and shredded immediately.",
        icon = Icons.Rounded.VerifiedUser,
    )

    OutlinedSecureTextField(
        state = tokenState,
        label = { Text("Ubuntu Pro Token (optional)") },
        placeholder = { Text("Paste token or tap Skip for now") },
        textObfuscationMode = if (showToken) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        trailingIcon = {
            IconButton(onClick = onToggleShowToken) {
                Icon(
                    imageVector = if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = "Toggle token visibility",
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )

    FilledTonalButton(onClick = onOpenDashboard) {
        Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text("Get a free personal token")
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProvisioningStep(
    progress: Float,
    statusText: String,
    errorText: String?,
    done: Boolean,
    proStatus: UbuntuProStatus?,
    logs: List<String>,
    onRetry: () -> Unit,
    onLaunchTerminal: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        if (!done && errorText == null) {
            LoadingIndicator(modifier = Modifier.size(56.dp))
        } else if (done) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(56.dp),
            )
        }

        Text(
            text = if (done) "Setup Complete" else "Setting Up Ubuntu 26.04 LTS",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )

        LinearWavyProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (proStatus != null) {
            val proTitle = if (proStatus.isFullyEnabled) {
                "Ubuntu Pro Active (esm-infra & esm-apps)"
            } else if (proStatus.attached) {
                "Ubuntu Pro Attached"
            } else {
                "Ubuntu Pro Skipped / Needs Retry"
            }
            val proMessage = proStatus.errorMessage ?: buildString {
                append("esm-infra: ").append(if (proStatus.esmInfraEnabled) "enabled" else "disabled")
                append(" • esm-apps: ").append(if (proStatus.esmAppsEnabled) "enabled" else "disabled")
                proStatus.formattedExpiresAt?.let { expiry ->
                    append("\nValid until: ").append(expiry)
                }
            }
            ExpressiveStatusBanner(
                title = proTitle,
                message = proMessage,
                icon = Icons.Rounded.VerifiedUser,
                containerColor = if (proStatus.errorMessage == null) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                },
                contentColor = if (proStatus.errorMessage == null) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onErrorContainer
                },
            )
        }

        if (errorText != null) {
            ExpressiveStatusBanner(
                title = "Provisioning Error",
                message = errorText,
                icon = Icons.Rounded.Security,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
                Text("Retry Provisioning")
            }
        }

        if (done) {
            Button(onClick = onLaunchTerminal, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Multi-Tab Terminal")
            }
        }

        // Collapsible live terminal log viewer (shows apt, locale-gen, tzdata, and Ubuntu Pro output).
        ExpandableProcessLogCard(
            lines = logs,
            title = "Setup Logs",
            initiallyExpanded = false,
        )
    }
}

private fun isIgnoringBatteryOptimizations(context: android.content.Context): Boolean {
    val pm = context.getSystemService(PowerManager::class.java)
    return pm?.isIgnoringBatteryOptimizations(context.packageName) == true
}

@SuppressLint("BatteryLife")
private fun createBatteryOptIntent(packageName: String): Intent =
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
        data = Uri.parse("package:$packageName")
    }
