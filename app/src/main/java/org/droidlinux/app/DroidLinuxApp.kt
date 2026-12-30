/*
 * DroidLinux - Ubuntu 26.04 LTS + KDE Plasma 6 Wayland on unrooted Android.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class DroidLinuxApp : Application() {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val sessionChannel = NotificationChannel(
            CHANNEL_SESSION,
            getString(R.string.session_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.session_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(sessionChannel)

        val backupChannel = NotificationChannel(
            CHANNEL_BACKUP,
            "Backup & Restore",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Progress notifications for encrypted and unencrypted DroidLinux backups"
            setShowBadge(false)
        }
        manager.createNotificationChannel(backupChannel)
    }

    companion object {
        const val CHANNEL_SESSION = "droidlinux_session"
        const val CHANNEL_BACKUP = "droidlinux_backup"
    }
}
