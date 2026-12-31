// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors, and Termux terminal-view.

package org.droidlinux.app.terminal

import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.util.Log
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.droidlinux.app.runtime.DroidLinuxPrefs
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.NativeGuest
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Represents one live or exited PTY tab in the Milestone 1 Multi-Tab Terminal. */
data class TerminalTab(
    val id: Int,
    val session: TerminalSession,
    val title: String,
    val customTitle: String? = null,
    val isRunning: Boolean = true,
) {
    /** User-chosen tab label when renamed, otherwise the dynamic shell/default title. */
    val displayTitle: String
        get() = customTitle?.takeIf { it.isNotBlank() } ?: title
}

/**
 * Manages concurrent PTY shell tabs running Ubuntu 26.04 LTS `/bin/bash --login`
 * inside `/home/<username>` as the configured non-root user.
 */
class TerminalTabManager(
    private val context: Context,
    private val onTabsChanged: () -> Unit,
    private val onSessionOutput: (TerminalSession) -> Unit,
) {
    private val idCounter = AtomicInteger(1)
    private val tabList = mutableListOf<TerminalTab>()

    var activeTabId: Int? = null
        private set

    val tabs: List<TerminalTab>
        get() = tabList.toList()

    val activeTab: TerminalTab?
        get() = tabList.firstOrNull { it.id == activeTabId } ?: tabList.firstOrNull()

    /**
     * Spawns a new bash login shell tab inside `/home/<username>` as `<username>`.
     *
     * Callers on the main thread should run [NativeGuest.prepare] on `Dispatchers.IO`
     * beforehand and pass `prepareRuntime = false` to avoid disk scans on the UI thread.
     */
    fun createTab(prepareRuntime: Boolean = false): TerminalTab? {
        val root = LinuxRuntime.rootDir(context)
        if (!LinuxRuntime.isInstalled(context)) {
            Log.w(TAG, "Cannot create terminal tab: rootfs not installed")
            return null
        }

        if (prepareRuntime) {
            NativeGuest.prepare(root)
        }
        val username = DroidLinuxPrefs.username(context)
        val hostname = DroidLinuxPrefs.hostname(context)
        val guestHome = "/home/$username"
        val hostHome = File(root, "home/$username").apply { mkdirs() }

        val tabId = idCounter.getAndIncrement()
        // Unique per-tab session token used by DroidLinux sudo so every new terminal tab
        // has its own independent password timeout (matching official sudo tty_tickets).
        val tabSessionToken = "tab-${tabId}-${UUID.randomUUID().toString().take(8)}"
        val tabExtraEnv = mapOf("DROIDLINUX_SESSION_ID" to tabSessionToken)

        val (command, envMap) = if (NativeGuest.shouldUseNative(context, root)) {
            val bashGuest = if (File(root, "usr/bin/bash").isFile) "/usr/bin/bash" else "/bin/bash"
            val cmd = NativeGuest.buildNativeCommand(root, bashGuest, listOf("--login"))
            val env = NativeGuest.buildNativeEnvironment(
                context = context,
                root = root,
                guestProgram = bashGuest,
                asRoot = false,
                extraEnv = tabExtraEnv,
            )
            cmd to env
        } else {
            NativeGuest.buildProotLaunch(
                context = context,
                root = root,
                guestArgv = listOf("/bin/bash", "--login"),
                cwd = guestHome,
                asRoot = false,
                extraEnv = tabExtraEnv,
            )
        }

        val defaultTitle = "$username@$hostname"
        val envArray = envMap.entries.map { "${it.key}=${it.value}" }.toTypedArray()

        val client = object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {
                onSessionOutput(changedSession)
            }

            override fun onTitleChanged(changedSession: TerminalSession) {
                val newTitle = changedSession.title?.takeIf { it.isNotBlank() } ?: defaultTitle
                updateTab(tabId) { it.copy(title = newTitle) }
            }

            override fun onSessionFinished(finishedSession: TerminalSession) {
                updateTab(tabId) { it.copy(isRunning = false) }
            }

            override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
                if (text.isNullOrEmpty()) return
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("DroidLinux Terminal", text))
            }

            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                if (!clip.isNullOrEmpty()) {
                    session?.write(clip)
                }
            }

            override fun onBell(session: TerminalSession) = Unit
            override fun onColorsChanged(session: TerminalSession) = onSessionOutput(session)
            override fun onTerminalCursorStateChange(state: Boolean) = Unit
            override fun getTerminalCursorStyle(): Int = 0
            override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message.orEmpty()) }
            override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message.orEmpty()) }
            override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message.orEmpty()) }
            override fun logDebug(tag: String?, message: String?) { Log.d(tag ?: TAG, message.orEmpty()) }
            override fun logVerbose(tag: String?, message: String?) { Log.v(tag ?: TAG, message.orEmpty()) }
            override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
                Log.e(tag ?: TAG, message.orEmpty(), e)
            }
            override fun logStackTrace(tag: String?, e: Exception?) {
                Log.e(tag ?: TAG, "Terminal stack trace", e)
            }
        }

        val session = TerminalSession(
            command.first(),
            hostHome.path,
            command.toTypedArray(),
            envArray,
            TRANSCRIPT_ROWS,
            client,
        ).apply {
            mSessionName = defaultTitle
        }

        val tab = TerminalTab(id = tabId, session = session, title = defaultTitle, isRunning = true)
        tabList.add(tab)
        activeTabId = tabId
        onTabsChanged()
        return tab
    }

    fun selectTab(tabId: Int) {
        if (tabList.any { it.id == tabId }) {
            activeTabId = tabId
            onTabsChanged()
        }
    }

    /**
     * Renames a tab to [newTitle]. Passing null or a blank string clears the custom name
     * and restores the automatic terminal title.
     */
    fun renameTab(tabId: Int, newTitle: String?) {
        val cleaned = newTitle?.trim()?.take(48)?.ifBlank { null }
        updateTab(tabId) { tab ->
            tab.session.mSessionName = cleaned ?: tab.title
            tab.copy(customTitle = cleaned)
        }
    }

    /** Returns the [TerminalTab] owning [session], or null if already closed. */
    fun findTabBySession(session: TerminalSession?): TerminalTab? =
        if (session == null) null else tabList.firstOrNull { it.session === session }

    fun closeTab(tabId: Int) {
        val idx = tabList.indexOfFirst { it.id == tabId }
        if (idx < 0) return
        val removed = tabList.removeAt(idx)
        runCatching { removed.session.finishIfRunning() }

        if (activeTabId == tabId) {
            activeTabId = tabList.getOrNull(idx.coerceAtMost(tabList.lastIndex))?.id
        }
        onTabsChanged()
    }

    fun closeAllTabs() {
        tabList.forEach { tab -> runCatching { tab.session.finishIfRunning() } }
        tabList.clear()
        activeTabId = null
        onTabsChanged()
    }

    private fun updateTab(tabId: Int, transform: (TerminalTab) -> TerminalTab) {
        val idx = tabList.indexOfFirst { it.id == tabId }
        if (idx < 0) return
        tabList[idx] = transform(tabList[idx])
        onTabsChanged()
    }

    companion object {
        private const val TAG = "TerminalTabManager"
        private const val TRANSCRIPT_ROWS = 4000
    }
}
