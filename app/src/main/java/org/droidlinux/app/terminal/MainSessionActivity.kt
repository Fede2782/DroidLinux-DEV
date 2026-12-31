// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.terminal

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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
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
import org.droidlinux.app.runtime.NativeGuest
import org.droidlinux.app.runtime.SystemEnvironmentSync
import org.droidlinux.app.runtime.ThemeMode
import org.droidlinux.app.settings.SettingsActivity
import org.droidlinux.app.setup.SetupActivity
import org.droidlinux.app.ui.DroidLinuxTheme
import org.droidlinux.app.ui.ExpandableProcessLogCard
import org.droidlinux.app.ui.SafeDeviceInsetsDp
import org.droidlinux.app.ui.rememberSafeDeviceInsets

/**
 * Main DroidLinux Milestone 1 activity:
 *  - Routes to [SetupActivity] on first boot.
 *  - Gracefully displays [MissingAssetsScreen] if required rootfs or native libraries are absent.
 *  - Otherwise launches directly into the adaptive Multi-Tab Ubuntu 26.04 LTS Terminal logged in
 *    as `<username>` at `/home/<username>`, with strict cutout & rounded-corner safe insets:
 *      * Tablets / large screens (`>= 600dp`): browser-style top tab strip.
 *      * Phones (`< 600dp`): clean header with active tab title + tab-switcher button opening
 *        a Material 3 bottom sheet to switch, create, or close tabs.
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
    private val localeSyncLogs = mutableStateListOf<String>()
    private var preparingRuntime by mutableStateOf(false)

    @Volatile
    private var localeSyncInFlight = false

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
                        preparingRuntime = preparingRuntime,
                        fontSizeSp = fontSizeSp,
                        showExtraKeys = showExtraKeys,
                        ctrlArmed = ctrlArmed,
                        altArmed = altArmed,
                        localeSyncBanner = localeSyncBanner,
                        localeSyncLogs = localeSyncLogs,
                        onSelectTab = { id ->
                            tabManager?.selectTab(id)
                            attachActiveSessionToView()
                        },
                        onNewTab = { openNewTabAsync() },
                        onCloseTab = { id ->
                            tabManager?.closeTab(id)
                            attachActiveSessionToView()
                        },
                        onRenameTab = { id, newTitle ->
                            tabManager?.renameTab(id, newTitle)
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
            applyFontSizeAndTypeface(view, fontSizeSp)
        }
        syncLocaleIfChanged()
    }

    override fun onDestroy() {
        TerminalSessionService.onCloseAllRequested = null
        TerminalSessionService.stop(this)
        tabManager?.closeAllTabs()
        networkLink?.stop()
        GuestWorkers.stopAll(this)
        super.onDestroy()
    }

    /**
     * Closes every open terminal tab, clears the persistent notification, and exits the app.
     * Invoked by the notification's "Close All" button or when pressing Enter on the last
     * exited tab.
     */
    private fun closeAllTabsAndExit() {
        tabManager?.closeAllTabs()
        TerminalSessionService.stop(this)
        finishAndRemoveTask()
    }

    /**
     * Handles pressing Enter on a completed terminal session (`[Process completed - press Enter]`):
     * closes the exited tab and exits the application when no other tabs remain open.
     */
    private fun handleExitedSessionEnter(session: com.termux.terminal.TerminalSession) {
        val mgr = tabManager ?: return
        val tab = mgr.findTabBySession(session) ?: mgr.activeTab
        if (tab != null) {
            mgr.closeTab(tab.id)
        }
        if (mgr.tabs.isEmpty()) {
            closeAllTabsAndExit()
        } else {
            attachActiveSessionToView()
        }
    }

    private fun refreshPreferences() {
        fontSizeSp = DroidLinuxPrefs.terminalFontSizeSp(this)
        showExtraKeys = DroidLinuxPrefs.showExtraKeys(this)
        themeMode = DroidLinuxPrefs.themeMode(this)
    }

    private fun initializeSessionRuntime(root: java.io.File) {
        GuestWorkers.startServer(this)
        networkLink = LinuxNetworkLinkComponent(this, root).also { it.start() }
        TerminalSessionService.onCloseAllRequested = {
            runOnUiThread { closeAllTabsAndExit() }
        }
        val mgr = TerminalTabManager(
            context = this,
            onTabsChanged = {
                runOnUiThread {
                    tabsVersion++
                    TerminalSessionService.updateTabCount(this, tabManager?.tabs?.size ?: 0)
                }
            },
            onSessionOutput = { changed ->
                runOnUiThread {
                    if (tabManager?.activeTab?.session === changed) {
                        terminalViewRef?.onScreenUpdated()
                    }
                }
            },
        )
        tabManager = mgr

        // Stage hook updates, refresh symlinks/RUNPATHs, and sync offline locale files on IO
        // before spawning the initial bash tab so the main thread never stalls after apt upgrades.
        preparingRuntime = true
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                LinuxRuntime.stageNativeHook(this@MainSessionActivity, root, force = false)
                LinuxRuntime.writeRootSocketConfig(this@MainSessionActivity, root)
                SystemEnvironmentSync.applyOfflineFiles(root, SystemEnvironmentSync.resolveHostConfig(this@MainSessionActivity))
                NativeGuest.prepare(root)
            }
            preparingRuntime = false
            if (!isDestroyed && tabManager === mgr && mgr.tabs.isEmpty()) {
                mgr.createTab(prepareRuntime = false)
                attachActiveSessionToView()
                syncLocaleIfChanged()
            }
        }
    }

    /**
     * Prepares any newly installed APT symlinks/RUNPATHs on `Dispatchers.IO` and opens a new tab.
     */
    private fun openNewTabAsync() {
        val mgr = tabManager ?: return
        val root = LinuxRuntime.rootDir(this)
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                NativeGuest.prepare(root)
            }
            if (!isDestroyed && tabManager === mgr) {
                mgr.createTab(prepareRuntime = false)
                attachActiveSessionToView()
            }
        }
    }

    /**
     * Automatically installs matching Ubuntu language packs (`check-language-support`) and
     * reconfigures keyboard/tzdata whenever DroidLinux's Android 13+ per-app language or
     * device timezone changes.
     */
    private fun syncLocaleIfChanged() {
        if (localeSyncInFlight || !LinuxRuntime.isInstalled(this)) return
        val root = LinuxRuntime.rootDir(this)
        val hostConfig = SystemEnvironmentSync.resolveHostConfig(this)
        SystemEnvironmentSync.applyOfflineFiles(root, hostConfig)
        if (!SystemEnvironmentSync.needsSync(this, hostConfig)) return

        localeSyncInFlight = true
        localeSyncLogs.clear()
        localeSyncBanner = "Syncing ${hostConfig.displayName} (${hostConfig.posixLocale}), keyboard '${hostConfig.xkbLayout}', ${hostConfig.timezoneId}…"
        lifecycleScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    SystemEnvironmentSync.syncAndInstall(
                        context = this@MainSessionActivity,
                        rootDir = root,
                        config = hostConfig,
                        onStatus = { status -> runOnUiThread { localeSyncBanner = status } },
                        onLogLine = { line ->
                            runOnUiThread {
                                if (localeSyncLogs.size >= 500) localeSyncLogs.removeAt(0)
                                localeSyncLogs.add(line)
                            }
                        },
                    )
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
        applyFontSizeAndTypeface(view, fontSizeSp)
        if (view.currentSession !== session) {
            view.attachSession(session)
        }
        view.onScreenUpdated()
        view.requestFocus()
    }

    /**
     * Initializes Termux's [TerminalView] renderer safely: `setTextSize()` MUST be called
     * BEFORE `setTypeface()`, because `TerminalView.setTypeface()` reads `mRenderer.mTextSize`
     * and throws a NullPointerException if `mRenderer` has not been created yet.
     */
    internal fun applyFontSizeAndTypeface(view: TerminalView, sp: Int) {
        val px = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            sp.toFloat(),
            resources.displayMetrics,
        ).toInt().coerceAtLeast(12)
        view.setTextSize(px)
        view.setTypeface(Typeface.MONOSPACE)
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
                terminalViewRef?.let { applyFontSizeAndTypeface(it, next) }
            }
            return 1.0f
        }

        override fun onSingleTapUp(e: MotionEvent?) {
            val view = terminalViewRef ?: return
            view.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, 0)
        }

        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit

        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: com.termux.terminal.TerminalSession?): Boolean {
            if (keyCode == KeyEvent.KEYCODE_ENTER && session != null && !session.isRunning) {
                handleExitedSessionEnter(session)
                return true
            }
            return false
        }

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

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: com.termux.terminal.TerminalSession?): Boolean {
            if ((codePoint == '\r'.code || codePoint == '\n'.code) && session != null && !session.isRunning) {
                handleExitedSessionEnter(session)
                return true
            }
            return false
        }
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun MainSessionActivity.MultiTabTerminalScreen(
    @Suppress("UNUSED_PARAMETER") tabsVersion: Int,
    tabs: List<TerminalTab>,
    activeTab: TerminalTab?,
    preparingRuntime: Boolean,
    fontSizeSp: Int,
    showExtraKeys: Boolean,
    ctrlArmed: Boolean,
    altArmed: Boolean,
    localeSyncBanner: String?,
    localeSyncLogs: List<String>,
    onSelectTab: (Int) -> Unit,
    onNewTab: () -> Unit,
    onCloseTab: (Int) -> Unit,
    onRenameTab: (Int, String?) -> Unit,
    onPaste: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
    onSendEscapeSequence: (String) -> Unit,
    onBindTerminalView: (TerminalView) -> Unit,
) {
    val safe = rememberSafeDeviceInsets()
    var pendingCloseTab by remember { mutableStateOf<TerminalTab?>(null) }
    var pendingRenameTab by remember { mutableStateOf<TerminalTab?>(null) }
    var showPhoneTabSheet by remember { mutableStateOf(false) }
    var showSyncLogsDialog by remember { mutableStateOf(false) }

    fun requestCloseTab(tab: TerminalTab) {
        if (tab.isRunning) {
            pendingCloseTab = tab
        } else {
            onCloseTab(tab.id)
        }
    }

    // Edge-to-edge layout per Android 15–17 guidelines:
    //  - Top bar surface extends seamlessly behind the status bar & camera cutout.
    //  - Terminal canvas matches Termux's native black background seamlessly edge-to-edge.
    //  - Extra-keys bar surface extends seamlessly behind the navigation gesture handle.
    //  - Only interactive UI controls and PTY cells are padded by `safe`.
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isLargeScreen = maxWidth >= 600.dp
            val showingExtraKeys = showExtraKeys && activeTab != null

            Column(modifier = Modifier.fillMaxSize()) {
                // 1. Edge-to-Edge Adaptive Top Bar (colored surface fills behind status bar & cutout).
                if (isLargeScreen) {
                    LargeScreenBrowserTabBar(
                        tabs = tabs,
                        activeTab = activeTab,
                        safe = safe,
                        onSelectTab = onSelectTab,
                        onNewTab = onNewTab,
                        onRequestRenameTab = { tab -> pendingRenameTab = tab },
                        onRequestCloseTab = ::requestCloseTab,
                        onPaste = onPaste,
                        onOpenSettings = onOpenSettings,
                    )
                } else {
                    PhoneCompactTopBar(
                        activeTab = activeTab,
                        tabCount = tabs.size,
                        safe = safe,
                        onOpenTabSwitcher = { showPhoneTabSheet = true },
                        onRenameActiveTab = { activeTab?.let { pendingRenameTab = it } },
                        onPaste = onPaste,
                        onOpenSettings = onOpenSettings,
                    )
                }

                // 1b. Non-intrusive locale/language-pack sync banner with tap-to-view live logs.
                if (!localeSyncBanner.isNullOrBlank()) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSyncLogsDialog = true },
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = safe.bodyStart + 12.dp,
                                    end = safe.bodyEnd + 8.dp,
                                    top = 6.dp,
                                    bottom = 6.dp,
                                ),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = localeSyncBanner,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { showSyncLogsDialog = true }) {
                                    Text("Logs")
                                }
                            }
                            LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                // 2. Active PTY TerminalView, preparing indicator, or Session-Ended card.
                val terminalBottomPad = if (showingExtraKeys) 0.dp else safe.bottom
                if (activeTab == null && preparingRuntime) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(
                                start = safe.bodyStart + 24.dp,
                                end = safe.bodyEnd + 24.dp,
                                bottom = terminalBottomPad + 24.dp,
                                top = 24.dp,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            LoadingIndicator(modifier = Modifier.size(44.dp))
                            Text(
                                text = "Starting Ubuntu 26.04 LTS…",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                            )
                        }
                    }
                } else if (activeTab == null) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(
                                start = safe.bodyStart + 24.dp,
                                end = safe.bodyEnd + 24.dp,
                                bottom = terminalBottomPad + 24.dp,
                                top = 24.dp,
                            ),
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
                            .fillMaxWidth()
                            .padding(
                                start = safe.bodyStart,
                                end = safe.bodyEnd,
                                bottom = terminalBottomPad,
                            ),
                        factory = { ctx ->
                            TerminalView(ctx, null).apply {
                                // CRITICAL: setTextSize() MUST run before setTypeface() to initialize mRenderer!
                                applyFontSizeAndTypeface(this, fontSizeSp)
                                setTerminalViewClient(buildTerminalViewClient())
                                isFocusable = true
                                isFocusableInTouchMode = true
                                onBindTerminalView(this)
                            }
                        },
                        update = { view ->
                            applyFontSizeAndTypeface(view, fontSizeSp)
                            if (view.currentSession !== activeTab.session) {
                                view.attachSession(activeTab.session)
                            }
                            view.onScreenUpdated()
                        },
                    )
                }

                // 3. Edge-to-Edge Extra-Keys Bar (colored surface extends behind gesture handle).
                if (showingExtraKeys) {
                    ExtraKeysBar(
                        ctrlArmed = ctrlArmed,
                        altArmed = altArmed,
                        safe = safe,
                        onToggleCtrl = onToggleCtrl,
                        onToggleAlt = onToggleAlt,
                        onSend = onSendEscapeSequence,
                    )
                }
            }
        }
    }

    if (showSyncLogsDialog) {
        AlertDialog(
            onDismissRequest = { showSyncLogsDialog = false },
            title = { Text("Language & Timezone Sync Logs") },
            text = {
                ExpandableProcessLogCard(
                    lines = localeSyncLogs,
                    title = "Sync Logs",
                    initiallyExpanded = true,
                )
            },
            confirmButton = {
                TextButton(onClick = { showSyncLogsDialog = false }) { Text("Close") }
            },
        )
    }

    // Phone Tab Switcher Modal Bottom Sheet (clean mobile browser experience).
    if (showPhoneTabSheet) {
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        ModalBottomSheet(
            onDismissRequest = { showPhoneTabSheet = false },
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Terminal Tabs (${tabs.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Button(
                        onClick = {
                            showPhoneTabSheet = false
                            onNewTab()
                        },
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("New Tab")
                    }
                }

                if (tabs.isEmpty()) {
                    Text(
                        text = "No open tabs. Tap 'New Tab' to start a Linux shell.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(tabs, key = { it.id }) { tab ->
                            val isSelected = tab.id == activeTab?.id
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .clickable {
                                        showPhoneTabSheet = false
                                        onSelectTab(tab.id)
                                    },
                                shape = RoundedCornerShape(18.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Terminal,
                                        contentDescription = null,
                                        tint = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = tab.displayTitle,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (tab.isRunning) "Running" else "Exited",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            showPhoneTabSheet = false
                                            pendingRenameTab = tab
                                        },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Edit,
                                            contentDescription = "Rename tab",
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            if (tabs.size <= 1) showPhoneTabSheet = false
                                            requestCloseTab(tab)
                                        },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Close tab",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val renameCandidate = pendingRenameTab
    if (renameCandidate != null) {
        var draftTitle by remember(renameCandidate.id) { mutableStateOf(renameCandidate.displayTitle) }
        AlertDialog(
            onDismissRequest = { pendingRenameTab = null },
            title = { Text("Rename Tab") },
            text = {
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    label = { Text("Tab Name") },
                    placeholder = { Text(renameCandidate.title) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRenameTab(renameCandidate.id, draftTitle)
                        pendingRenameTab = null
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (renameCandidate.customTitle != null) {
                        TextButton(
                            onClick = {
                                onRenameTab(renameCandidate.id, null)
                                pendingRenameTab = null
                            },
                        ) { Text("Reset") }
                    }
                    TextButton(onClick = { pendingRenameTab = null }) { Text("Cancel") }
                }
            },
        )
    }

    val closeCandidate = pendingCloseTab
    if (closeCandidate != null) {
        AlertDialog(
            onDismissRequest = { pendingCloseTab = null },
            title = { Text("Close Active Terminal Tab?") },
            text = { Text("Closing '${closeCandidate.displayTitle}' will terminate any running shell process inside this tab.") },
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

/**
 * Clean, uncluttered Phone top bar (`< 600dp`):
 * Displays the active tab title on the left and a browser-style tab count switcher button
 * alongside Paste and Settings actions on the right.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhoneCompactTopBar(
    activeTab: TerminalTab?,
    tabCount: Int,
    safe: SafeDeviceInsetsDp,
    onOpenTabSwitcher: () -> Unit,
    onRenameActiveTab: () -> Unit,
    onPaste: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = safe.topBarStart + 12.dp,
                    end = safe.topBarEnd + 8.dp,
                    top = safe.top + 6.dp,
                    bottom = 6.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Terminal,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = when {
                    activeTab == null -> "DroidLinux"
                    activeTab.isRunning -> activeTab.displayTitle
                    else -> "${activeTab.displayTitle} (exited)"
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .combinedClickable(
                        onClick = onOpenTabSwitcher,
                        onLongClick = onRenameActiveTab,
                    ),
            )
            Spacer(modifier = Modifier.width(6.dp))

            // Browser-style tab count switcher badge button.
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenTabSwitcher),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.6f)),
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = 32.dp)
                        .height(30.dp)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tabCount.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            Spacer(modifier = Modifier.width(2.dp))
            IconButton(onClick = onPaste, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste", modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Settings, contentDescription = "Settings", modifier = Modifier.size(20.dp))
            }
        }
    }
}

/**
 * Browser-style horizontal tab strip for Tablets and large screens (`>= 600dp`).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LargeScreenBrowserTabBar(
    tabs: List<TerminalTab>,
    activeTab: TerminalTab?,
    safe: SafeDeviceInsetsDp,
    onSelectTab: (Int) -> Unit,
    onNewTab: () -> Unit,
    onRequestRenameTab: (TerminalTab) -> Unit,
    onRequestCloseTab: (TerminalTab) -> Unit,
    onPaste: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = safe.topBarStart + 10.dp,
                    end = safe.topBarEnd + 8.dp,
                    top = safe.top + 6.dp,
                ),
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                tabs.forEach { tab ->
                    val selected = tab.id == activeTab?.id
                    val bg = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    }
                    val fg = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    Surface(
                        modifier = Modifier
                            .widthIn(min = 120.dp, max = 240.dp)
                            .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                            .combinedClickable(
                                onClick = { onSelectTab(tab.id) },
                                onLongClick = { onRequestRenameTab(tab) },
                            ),
                        shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
                        color = bg,
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Terminal,
                                contentDescription = null,
                                tint = fg,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (tab.isRunning) tab.displayTitle else "${tab.displayTitle} (exited)",
                                color = fg,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (selected) {
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.Rounded.Edit,
                                    contentDescription = "Rename tab",
                                    tint = fg,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onRequestRenameTab(tab) },
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Close tab",
                                tint = fg,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickable { onRequestCloseTab(tab) },
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onNewTab,
                    modifier = Modifier
                        .padding(bottom = 2.dp)
                        .size(34.dp),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "New terminal tab")
                }
            }

            Row(
                modifier = Modifier.padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onPaste, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste", modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Settings, contentDescription = "Settings", modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun ExtraKeysBar(
    ctrlArmed: Boolean,
    altArmed: Boolean,
    safe: SafeDeviceInsetsDp,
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
                .padding(
                    start = safe.bottomBarStart + 6.dp,
                    end = safe.bottomBarEnd + 6.dp,
                    top = 5.dp,
                    bottom = safe.bottom + 5.dp,
                ),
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
