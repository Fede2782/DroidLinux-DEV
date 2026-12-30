/*
 * DroidLinux - Foreground service owning the active Ubuntu 26.04 + KDE Plasma 6 session.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import org.droidlinux.app.DroidLinuxApp
import org.droidlinux.app.MainSessionActivity
import org.droidlinux.app.R
import org.droidlinux.app.SettingsActivity

class LinuxSessionService : Service() {
    inner class LocalBinder : Binder() {
        fun service(): LinuxSessionService = this@LinuxSessionService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val openDesktopIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainSessionActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openSettingsIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, DroidLinuxApp.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_shortcut_settings)
            .setContentTitle(getString(R.string.session_notification_title))
            .setContentText(getString(R.string.session_notification_body))
            .setContentIntent(openDesktopIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.shortcut_settings_short),
                    openSettingsIntent
                ).build()
            )
            .build()
    }

    companion object {
        const val ACTION_START = "org.droidlinux.app.action.START_SESSION"
        const val ACTION_STOP = "org.droidlinux.app.action.STOP_SESSION"
        private const val NOTIFICATION_ID = 1001
    }
}
