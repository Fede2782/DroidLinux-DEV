/*
 * DroidLinux - Foreground service owning long-running SAF .dlbak Backup & Restore operations
 * (FOREGROUND_SERVICE_TYPE_DATA_SYNC) with safe session quiesce, cancellation, and live state.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.backup

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.droidlinux.app.BuildConfig
import org.droidlinux.app.DroidLinuxApp
import org.droidlinux.app.R
import org.droidlinux.app.prefs.SetupPrefs
import org.droidlinux.app.runtime.LinuxRuntime
import org.droidlinux.app.runtime.NativeGuest
import org.droidlinux.app.service.LinuxSessionService
import org.droidlinux.app.wayland.CompositorHost
import java.util.Arrays
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

sealed class BackupJobState {
    data object Idle : BackupJobState()
    data class Running(val isRestore: Boolean, val progress: BackupProgress) : BackupJobState()
    data class Succeeded(val summary: String) : BackupJobState()
    data class Failed(val error: String) : BackupJobState()
    data object Cancelled : BackupJobState()
}

class BackupForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private val cancelFlag = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelFlag.set(true)
                activeJob?.cancel()
                return START_NOT_STICKY
            }
            ACTION_BACKUP -> {
                val uri = intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
                val modeName = intent.getStringExtra(EXTRA_MODE) ?: BackupMode.USERDATA_PKGS.wireName
                val encrypted = intent.getBooleanExtra(EXTRA_ENCRYPTED, false)
                val passphrase = takePendingPassphrase()
                if (uri == null) {
                    if (passphrase != null) Arrays.fill(passphrase, '\u0000')
                    stopSelf()
                    return START_NOT_STICKY
                }
                startBackupWork(uri, BackupMode.fromWireName(modeName), encrypted, passphrase)
            }
            ACTION_RESTORE -> {
                val uri = intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
                val passphrase = takePendingPassphrase()
                if (uri == null) {
                    if (passphrase != null) Arrays.fill(passphrase, '\u0000')
                    stopSelf()
                    return START_NOT_STICKY
                }
                startRestoreWork(uri, passphrase)
            }
        }
        return START_NOT_STICKY
    }

    private fun startBackupWork(
        uri: Uri,
        mode: BackupMode,
        encrypted: Boolean,
        passphrase: CharArray?,
    ) {
        cancelFlag.set(false)
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Creating DroidLinux backup…", 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        activeJob?.cancel()
        activeJob = serviceScope.launch {
            try {
                quiesceLinuxSession()
                val prefs = SetupPrefs(this@BackupForegroundService)
                val snapshot = snapshotPrefs(prefs)
                val rootfs = LinuxRuntime.rootDir(this@BackupForegroundService)
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Could not open SAF output URI")

                val result = out.use { stream ->
                    BackupRestoreManager.createBackup(
                        rootfsDir = rootfs,
                        mode = mode,
                        settings = snapshot,
                        appVersionCode = BuildConfig.VERSION_CODE.toLong(),
                        outputStream = stream,
                        encrypted = encrypted,
                        passphrase = passphrase,
                        isCancelled = { cancelFlag.get() },
                        onProgress = { p ->
                            _state.value = BackupJobState.Running(isRestore = false, progress = p)
                            updateNotification("${p.phase} (${(p.progress * 100).toInt()}%)", (p.progress * 100).toInt())
                        },
                    )
                }
                _state.value = BackupJobState.Succeeded(
                    "Backup complete (${result.mode.wireName}, ${if (result.encrypted) "AES-256-GCM encrypted" else "unencrypted"}, ${result.entriesWritten} entries)."
                )
            } catch (_: CancellationException) {
                _state.value = BackupJobState.Cancelled
            } catch (t: Throwable) {
                _state.value = BackupJobState.Failed(t.message ?: "Backup failed")
            } finally {
                if (passphrase != null) Arrays.fill(passphrase, '\u0000')
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startRestoreWork(uri: Uri, passphrase: CharArray?) {
        cancelFlag.set(false)
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Restoring DroidLinux backup…", 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        activeJob?.cancel()
        activeJob = serviceScope.launch {
            try {
                quiesceLinuxSession()
                val rootfs = LinuxRuntime.rootDir(this@BackupForegroundService)
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Could not open SAF input URI")

                val result = input.use { stream ->
                    BackupRestoreManager.restoreBackup(
                        inputStream = stream,
                        rootfsDir = rootfs,
                        passphrase = passphrase,
                        isCancelled = { cancelFlag.get() },
                        onProgress = { p ->
                            _state.value = BackupJobState.Running(isRestore = true, progress = p)
                            updateNotification("${p.phase} (${(p.progress * 100).toInt()}%)", (p.progress * 100).toInt())
                        },
                        onPostRestoreRepatch = { root -> NativeGuest.prepare(root) },
                    )
                }
                result.settings?.let { applyRestoredPrefs(SetupPrefs(this@BackupForegroundService), it) }
                val pkgNote = if (result.userPackagesToReplay.isNotEmpty()) {
                    " ${result.userPackagesToReplay.size} user package(s) queued for APT restore."
                } else ""
                _state.value = BackupJobState.Succeeded(
                    "Restore complete (${result.mode.wireName}, ${result.entriesRestored} entries).$pkgNote"
                )
            } catch (_: CancellationException) {
                _state.value = BackupJobState.Cancelled
            } catch (t: Throwable) {
                _state.value = BackupJobState.Failed(t.message ?: "Restore failed")
            } finally {
                if (passphrase != null) Arrays.fill(passphrase, '\u0000')
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun quiesceLinuxSession() {
        CompositorHost.stop()
        runCatching {
            startService(
                Intent(this, LinuxSessionService::class.java).setAction(LinuxSessionService.ACTION_STOP)
            )
        }
    }

    private fun snapshotPrefs(prefs: SetupPrefs): BackupSettingsSnapshot = BackupSettingsSnapshot(
        username = prefs.getUsername(),
        fullName = prefs.getFullName(),
        sudoPasswordRequired = prefs.isSudoPasswordRequired(),
        gpuBackend = prefs.getGpuBackend(),
        executionEngine = prefs.getExecutionEngine(),
        audioLatencyMode = prefs.getAudioLatencyMode(),
        micEnabled = prefs.isMicEnabled(),
        cameraEnabled = prefs.isCameraEnabled(),
        cameraLens = prefs.getCameraLens(),
        cameraProfile = prefs.getCameraProfile(),
        v4l2ShimEnabled = prefs.isV4l2ShimEnabled(),
        touchMode = prefs.getTouchMode(),
        desktopScalePercent = prefs.getDesktopScalePercent(),
        floatingOverlayVisible = prefs.isFloatingOverlayVisible(),
        themeMode = prefs.getThemeMode(),
        autoUpgradeOnAppUpdate = prefs.isAutoUpgradeOnAppUpdate(),
    )

    private fun applyRestoredPrefs(prefs: SetupPrefs, s: BackupSettingsSnapshot) {
        if (s.username.isNotBlank()) prefs.setUsername(s.username)
        if (s.fullName.isNotBlank()) prefs.setFullName(s.fullName)
        prefs.setSudoPasswordRequired(s.sudoPasswordRequired)
        prefs.setGpuBackend(s.gpuBackend)
        prefs.setExecutionEngine(s.executionEngine)
        prefs.setAudioLatencyMode(s.audioLatencyMode)
        prefs.setMicEnabled(s.micEnabled)
        prefs.setCameraEnabled(s.cameraEnabled)
        prefs.setCameraLens(s.cameraLens)
        prefs.setCameraProfile(s.cameraProfile)
        prefs.setV4l2ShimEnabled(s.v4l2ShimEnabled)
        prefs.setTouchMode(s.touchMode)
        prefs.setDesktopScalePercent(s.desktopScalePercent)
        prefs.setFloatingOverlayVisible(s.floatingOverlayVisible)
        prefs.setThemeMode(s.themeMode)
        prefs.setAutoUpgradeOnAppUpdate(s.autoUpgradeOnAppUpdate)
        prefs.setSetupComplete(true)
    }

    private fun buildNotification(text: String, progressPercent: Int): Notification =
        Notification.Builder(this, DroidLinuxApp.CHANNEL_BACKUP)
            .setSmallIcon(R.drawable.ic_shortcut_settings)
            .setContentTitle("DroidLinux Backup & Restore")
            .setContentText(text)
            .setProgress(100, progressPercent.coerceIn(0, 100), progressPercent == 0)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String, progressPercent: Int) {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text, progressPercent))
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 1003
        const val ACTION_BACKUP = "org.droidlinux.app.backup.ACTION_BACKUP"
        const val ACTION_RESTORE = "org.droidlinux.app.backup.ACTION_RESTORE"
        const val ACTION_CANCEL = "org.droidlinux.app.backup.ACTION_CANCEL"
        const val EXTRA_URI = "uri"
        const val EXTRA_MODE = "mode"
        const val EXTRA_ENCRYPTED = "encrypted"

        private val _state = MutableStateFlow<BackupJobState>(BackupJobState.Idle)
        val state: StateFlow<BackupJobState> = _state.asStateFlow()

        // In-memory handoff so passphrases are NEVER placed inside serialized Android Intents/Bundles
        private val passphraseLock = Any()
        private var pendingPassphrase: CharArray? = null

        private fun setPendingPassphrase(passphrase: CharArray?) {
            synchronized(passphraseLock) {
                pendingPassphrase?.let { Arrays.fill(it, '\u0000') }
                pendingPassphrase = passphrase?.copyOf()
            }
        }

        private fun takePendingPassphrase(): CharArray? = synchronized(passphraseLock) {
            val p = pendingPassphrase
            pendingPassphrase = null
            p
        }

        fun enqueueBackup(
            context: Context,
            uri: Uri,
            mode: BackupMode,
            encrypted: Boolean,
            passphrase: CharArray?,
        ) {
            setPendingPassphrase(passphrase)
            val intent = Intent(context, BackupForegroundService::class.java).apply {
                action = ACTION_BACKUP
                putExtra(EXTRA_URI, uri)
                putExtra(EXTRA_MODE, mode.wireName)
                putExtra(EXTRA_ENCRYPTED, encrypted)
            }
            context.startForegroundService(intent)
        }

        fun enqueueRestore(context: Context, uri: Uri, passphrase: CharArray?) {
            setPendingPassphrase(passphrase)
            val intent = Intent(context, BackupForegroundService::class.java).apply {
                action = ACTION_RESTORE
                putExtra(EXTRA_URI, uri)
            }
            context.startForegroundService(intent)
        }

        fun requestCancel(context: Context) {
            context.startService(
                Intent(context, BackupForegroundService::class.java).setAction(ACTION_CANCEL)
            )
        }
    }
}
