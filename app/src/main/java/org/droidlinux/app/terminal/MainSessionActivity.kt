// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.droidlinux.app.assets.AssetCheckReport
import org.droidlinux.app.assets.AssetIntegrityChecker
import org.droidlinux.app.assets.MissingAssetsScreen
import org.droidlinux.app.runtime.DroidLinuxPrefs
import org.droidlinux.app.runtime.GuestWorkers
import org.droidlinux.app.runtime.LinuxNetworkLinkComponent
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.SystemEnvironmentSync
import org.droidlinux.app.runtime.ThemeMode
import org.droidlinux.app.settings.SettingsActivity
import org.droidlinux.app.setup.SetupActivity
import org.droidlinux.app.ui.DroidLinuxTheme
import org.droidlinux.app.ui.rememberSafeDevicePadding

/**
 * Main DroidLinux Milestone 1 activity:
 *  - Routes to [SetupActivity] on first boot.
 *  - Gracefully displays [MissingAssetsScreen] if required rootfs or native libraries are absent.
 *  - Otherwise launches directly into the Multi-Tab Ubuntu 26.04 LTS Terminal logged in as
 *    `<username>` at `/home/<username>`, with strict cutout & rounded-corner safe insets.
 */
class MainSessionActivity : ComponentActivity() {
    private var networkLink: LinuxNetworkLinkComponent? = null
    private var tabManager: TerminalTabManager? = null
    private var terminalViewRef: TerminalView? = null

    private var tabsVersion by mutableIntStateOf(0)
    private var fontSizeSp by mutableIntStateOf(14)
    private var showExtraKeys by mutableStateOf(true)
    private var themeMode by mutableStateOf(ThemeMode.SYSTEM)
    private var ctrlArmed by mutableStateOf(false)
    private var altArmed by mutableStateOf(false)
    private var assetReport by mutableStateOf<AssetCheckReport?>(null)
    private var localeSyncBanner by mutableStateOf<String?>(null)
    @Volatile private var localeSyncInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (!DroidLinuxPrefs.isSetupComplete(this)) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }

        refreshPreferences()
        val root = LinuxRuntime.rootDir(this)
        val report = AssetIntegrityChecker.check(this, root)
        assetReport = report

        if (report.isReadyToRun && LinuxRuntime.isInstalled(this)) {
            initializeSessionRuntime(root)
        }

        setContent {
            DroidLinuxTheme(themeMode = themeMode) {
                val currentReport = assetReport
                if (currentReport == null || !currentReport.isReadyToRun || !LinuxRuntime.isInstalled(this)) {
                    MissingAssetsScreen(
                        report = currentReport ?: AssetIntegrityChecker.check(this, root),
                        onRecheck = {
                            val rechecked = AssetIntegrityChecker.check(this, root)
                            assetReport = rechecked
                            if (rechecked.isReadyToRun && LinuxRuntime.isInstalled(this) && tabManager == null) {
                                initializeSessionRuntime(root)
                            }
                        },
                        onOpenSettings = { openSettings() },
                        onExit = { finishAffinity() },
                    )
                } else {
                    MultiTabTerminalScreen(
                        tabsVersion = tabsVersion,
                        tabs = tabManager?.tabs.orEmpty(),
                        activeTab = tabManager?.activeTab,
                        fontSizeSp = fontSizeSp,
                        showExtraKeys = showExtraKeys,
                        ctrlArmed = ctrlArmed,
                        altArmed = altArmed,
                        localeSyncBanner = localeSyncBanner,
                        onSelectTab = { id ->
                            tabManager?.selectTab(id)
                            attachActiveSessionToView()
                        },
                        onNewTab = {
                            tabManager?.createTab()
                            attachActiveSessionToView()
                        },
                        onCloseTab = { id ->
                            tabManager?.closeTab(id)
                            attachActiveSessionToView()
                        },
                        onPaste = { pasteIntoActiveTab() },
                        onOpenSettings = { openSettings() },
                        onToggleCtrl = { ctrlArmed = !ctrlArmed },
                        onToggleAlt = { altArmed = !altArmed },
                        onSendEscapeSequence = { seq ->
                            tabManager?.activeTab?.session?.write(seq)
                            ctrlArmed = false
                            altArmed = false
                        },
                        onBindTerminalView = { view ->
                            terminalViewRef = view
                            attachActiveSessionToView()
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPreferences()
        terminalViewRef?.let { view ->
            applyFontSize(view, fontSizeSp)
        }
        syncLocaleIfChanged()
    }

    override fun onDestroy() {
        tabManager?.closeAllTabs()
        networkLink?.stop()
        GuestWorkers.stopAll(this)
        super.onDestroy()
    }

    private fun refreshPreferences() {
        fontSizeSp = DroidLinuxPrefs.terminalFontSizeSp(this)
        showExtraKeys = DroidLinuxPrefs.showExtraKeys(this)
        themeMode = DroidLinuxPrefs.themeMode(this)
    }

    private fun initializeSessionRuntime(root: java.io.File) {
        GuestWorkers.startServer(this)
        networkLink = LinuxNetworkLinkComponent(this, root).also { it.start() }
        // Immediately ensure /etc/default/locale, /etc/default/keyboard, and /etc/timezone match Android.
        SystemEnvironmentSync.applyOfflineFiles(root, SystemEnvironmentSync.resolveHostConfig(this))
        val mgr = TerminalTabManager(
            context = this,
            onTabsChanged = { runOnUiThread { tabsVersion++ } },
            onSessionOutput = { changed ->
                runOnUiThread {
                    if (tabManager?.activeTab?.session === changed) {
                        terminalViewRef?.onScreenUpdated()
                    }
                }
            },
        )
        tabManager = mgr
        mgr.createTab()
        syncLocaleIfChanged()
    }

    /**
     * Automatically installs matching Ubuntu language packs and reconfigures keyboard/tzdata
     * whenever the user changes DroidLinux's Android 13+ per-app language or device timezone.
     */
    private fun syncLocaleIfChanged() {
        if (localeSyncInFlight || !LinuxRuntime.isInstalled(this)) return
        val root = LinuxRuntime.rootDir(this)
        val hostConfig = SystemEnvironmentSync.resolveHostConfig(this)
        SystemEnvironmentSync.applyOfflineFiles(root, hostConfig)
        if (!SystemEnvironmentSync.needsSync(this, hostConfig)) return

        localeSyncInFlight = true
        localeSyncBanner = "Syncing ${hostConfig.posixLocale} / ${hostConfig.xkbLayout} / ${hostConfig.timezoneId}…"
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    SystemEnvironmentSync.syncAndInstall(this@MainSessionActivity, root, hostConfig) { status ->
                        runOnUiThread { localeSyncBanner = status }
                    }
                }
                localeSyncBanner = res.warning
            } finally {
                localeSyncInFlight = false
            }
        }
    }

    private fun attachActiveSessionToView() {
        val view = terminalViewRef ?: return
        val session = tabManager?.activeTab?.session ?: return
        if (view.currentSession !== session) {
            view.attachSession(session)
        }
        applyFontSize(view, fontSizeSp)
        view.onScreenUpdated()
        view.requestFocus()
    }

    private fun applyFontSize(view: TerminalView, sp: Int) {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), resources.displayMetrics).toInt()
        view.setTextSize(px)
    }

    private fun pasteIntoActiveTab() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (!text.isNullOrEmpty()) {
            tabManager?.activeTab?.session?.write(text)
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    internal fun buildTerminalViewClient(): TerminalViewClient = object : TerminalViewClient {
        override fun onScale(scale: Float): Float {
            val next = (fontSizeSp * scale).toInt().coerceIn(10, 24)
            if (next != fontSizeSp) {
                fontSizeSp = next
                DroidLinuxPrefs.setTerminalFontSizeSp(this@MainSessionActivity, next)
                terminalViewRef?.let { applyFontSize(it, next) }
            }
            return 1.0f
        }

        override fun onSingleTapUp(e: MotionEvent?) {
            val view = terminalViewRef ?: return
            view.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit

        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: com.termux.terminal.TerminalSession?): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
        override fun onLongPress(event: MotionEvent?): Boolean = false

        override fun readControlKey(): Boolean {
            val active = ctrlArmed
            if (active) ctrlArmed = false
            return active
        }

        override fun readAltKey(): Boolean {
            val active = altArmed
            if (active) altArmed = false
            return active
        }

        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: com.termux.terminal.TerminalSession?): Boolean = false
        override fun onEmulatorSet() {
            terminalViewRef?.onScreenUpdated()
        }

        override fun logError(tag: String?, message: String?) = Unit
        override fun logWarn(tag: String?, message: String?) = Unit
        override fun logInfo(tag: String?, message: String?) = Unit
        override fun logDebug(tag: String?, message: String?) = Unit
        override fun logVerbose(tag: String?, message: String?) = Unit
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
        override fun logStackTrace(tag: String?, e: Exception?) = Unit
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MainSessionActivity.MultiTabTerminalScreen(
    @Suppress("UNUSED_PARAMETER") tabsVersion: Int,
    tabs: List<TerminalTab>,
    activeTab: TerminalTab?,
    fontSizeSp: Int,
    showExtraKeys: Boolean,
    ctrlArmed: Boolean,
    altArmed: Boolean,
    localeSyncBanner: String?,
    onSelectTab: (Int) -> Unit,
    onNewTab: () -> Unit,
    onCloseTab: (Int) -> Unit,
    onPaste: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSendEscapeSequence: (String) -> Unit,
    onBindTerminalView: (TerminalView) -> Unit,
) {
    val safePadding = rememberSafeDevicePadding()
    var pendingCloseTab by remember { mutableStateOf<TerminalTab?>(null) }

    // Outer background cleanly matches the dark terminal surface behind system bars & cutouts,
    // while ALL interactive elements and PTY cells live strictly inside `safePadding`.
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF101318),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(safePadding),
        ) {
            // 1. Material 3 Expressive Multi-Tab Bar (strictly below cutouts & rounded corners).
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 2.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        tabs.forEach { tab ->
                            val selected = tab.id == activeTab?.id
                            val bg = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            }
                            val fg = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }

                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(bg)
                                    .clickable { onSelectTab(tab.id) }
                                    .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (tab.isRunning) tab.title else "${tab.title} (exited)",
                                    color = fg,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Close tab",
                                    tint = fg,
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .clickable {
                                            if (tab.isRunning) {
                                                pendingCloseTab = tab
                                            } else {
                                                onCloseTab(tab.id)
                                            }
                                        },
                                )
                            }
                        }

                        IconButton(onClick = onNewTab, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Rounded.Add, contentDescription = "New terminal tab")
                        }
                    }

                    IconButton(onClick = onPaste, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings", modifier = Modifier.size(20.dp))
                    }
                }
            }

            // 1b. Non-intrusive locale/language-pack sync banner when Android language changes.
            if (!localeSyncBanner.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = localeSyncBanner,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }

            // 2. Active PTY TerminalView or Session-Ended card.
            if (activeTab == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp),
                        )
                        Text(
                            text = "No Active Terminal Tabs",
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onNewTab) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("New Tab")
                            }
                            FilledTonalButton(onClick = onOpenSettings) {
                                Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Settings")
                            }
                        }
                    }
                }
            } else {
                AndroidView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    factory = { ctx ->
                        TerminalView(ctx, null).apply {
                            setTypeface(Typeface.MONOSPACE)
                            setTerminalViewClient(buildTerminalViewClient())
                            isFocusable = true
                            isFocusableInTouchMode = true
                            onBindTerminalView(this)
                        }
                    },
                    update = { view ->
                        if (view.currentSession !== activeTab.session) {
                            view.attachSession(activeTab.session)
                        }
                        val px = TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_SP,
                            fontSizeSp.toFloat(),
                            view.resources.displayMetrics,
                        ).toInt()
                        view.setTextSize(px)
                        view.onScreenUpdated()
                    },
                )
            }

            // 3. Collapsible Extra-Keys Bar above the IME.
            if (showExtraKeys && activeTab != null) {
                ExtraKeysBar(
                    ctrlArmed = ctrlArmed,
                    altArmed = altArmed,
                    onToggleCtrl = onToggleCtrl,
                    onToggleAlt = onToggleAlt,
                    onSend = onSendEscapeSequence,
                )
            }
        }
    }

    val closeCandidate = pendingCloseTab
    if (closeCandidate != null) {
        AlertDialog(
            onDismissRequest = { pendingCloseTab = null },
            title = { Text("Close Active Terminal Tab?") },
            text = { Text("Closing '${closeCandidate.title}' will terminate any running shell process inside this tab.") },
            confirmButton = {
                Button(
                    onClick = {
                        pendingCloseTab = null
                        onCloseTab(closeCandidate.id)
                    },
                ) { Text("Close Tab") }
            },
            dismissButton = {
                TextButton(onClick = { pendingCloseTab = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ExtraKeysBar(
    ctrlArmed: Boolean,
    altArmed: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSend: (String) -> Unit,
) {
    val keys: List<Pair<String, () -> Unit>> = listOf(
        "ESC" to { onSend("\u001B") },
        "TAB" to { onSend("\t") },
        "CTRL" to onToggleCtrl,
        "ALT" to onToggleAlt,
        "-" to { onSend("-") },
        "/" to { onSend("/") },
        "|" to { onSend("|") },
        "←" to { onSend("\u001B[D") },
        "↓" to { onSend("\u001B[B") },
        "↑" to { onSend("\u001B[A") },
        "→" to { onSend("\u001B[C") },
        "HOME" to { onSend("\u001B[H") },
        "END" to { onSend("\u001B[F") },
        "PGUP" to { onSend("\u001B[5~") },
        "PGDN" to { onSend("\u001B[6~") },
    )

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            keys.forEach { (label, action) ->
                val armed = (label == "CTRL" && ctrlArmed) || (label == "ALT" && altArmed)
                val bg = if (armed) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                }
                val fg = if (armed) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurface
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(bg)
                        .clickable(onClick = action)
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = fg,
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
