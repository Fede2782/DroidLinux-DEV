// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.droidlinux.app.R

/**
 * Foreground notification service reporting active DroidLinux terminal tabs
 * (e.g., `"2 terminal tabs open"`) with a one-tap **"Close All"** action button.
 *
 * Keeps the Android process alive while tabs are running and cleanly tears down
 * all tabs and stops itself when the user taps **Close All** or closes the last tab.
 */
class TerminalSessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CLOSE_ALL -> {
                val handler = onCloseAllRequested
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                handler?.invoke()
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                val tabCount = intent?.getIntExtra(EXTRA_TAB_COUNT, 0) ?: 0
                if (tabCount <= 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureNotificationChannel()
                val notification = buildNotification(tabCount)
                runCatching {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                }.onFailure { err ->
                    Log.w(TAG, "Could not promote session notification to foreground: ${err.message}")
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Linux Terminal Sessions",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows the number of open DroidLinux terminal tabs with a quick Close All action."
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(tabCount: Int): Notification {
        val openAppIntent = Intent(this, MainSessionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val closeAllIntent = Intent(this, TerminalSessionService::class.java).apply {
            action = ACTION_CLOSE_ALL
        }
        val closeAllPending = PendingIntent.getService(
            this,
            1,
            closeAllIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("DroidLinux")
            .setContentText(formatSessionSummary(tabCount))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, "Close All", closeAllPending)
            .build()
    }

    companion object {
        private const val TAG = "TerminalSessionService"
        private const val CHANNEL_ID = "droidlinux_sessions"
        private const val NOTIFICATION_ID = 1001
        private const val EXTRA_TAB_COUNT = "tab_count"

        const val ACTION_UPDATE = "org.droidlinux.app.action.SESSION_UPDATE"
        const val ACTION_CLOSE_ALL = "org.droidlinux.app.action.SESSION_CLOSE_ALL"
        const val ACTION_STOP = "org.droidlinux.app.action.SESSION_STOP"

        @Volatile
        var onCloseAllRequested: (() -> Unit)? = null

        /** Formats the notification status line for [tabCount] open tabs. */
        internal fun formatSessionSummary(tabCount: Int): String = when (tabCount) {
            1 -> "1 terminal tab open"
            else -> "$tabCount terminal tabs open"
        }

        /** Updates (or dismisses when `tabCount <= 0`) the active session notification. */
        fun updateTabCount(context: Context, tabCount: Int) {
            val app = context.applicationContext
            if (tabCount <= 0) {
                stop(app)
                return
            }
            val intent = Intent(app, TerminalSessionService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_TAB_COUNT, tabCount)
            }
            runCatching {
                ContextCompat.startForegroundService(app, intent)
            }.onFailure { err ->
                Log.w(TAG, "Unable to start TerminalSessionService: ${err.message}")
            }
        }

        /** Stops the foreground service and clears the notification immediately. */
        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching {
                app.stopService(Intent(app, TerminalSessionService::class.java))
            }
        }
    }
}
