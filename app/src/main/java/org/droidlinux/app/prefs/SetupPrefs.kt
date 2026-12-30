/*
 * DroidLinux - Ubuntu 26.04 LTS + KDE Plasma 6 Wayland on unrooted Android.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.prefs

import android.content.Context

class SetupPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isSetupComplete(): Boolean = prefs.getBoolean(KEY_SETUP_COMPLETE, false)

    fun setSetupComplete(complete: Boolean) {
        prefs.edit().putBoolean(KEY_SETUP_COMPLETE, complete).apply()
    }

    fun getUsername(): String = prefs.getString(KEY_USERNAME, "") ?: ""

    fun setUsername(username: String) {
        prefs.edit().putString(KEY_USERNAME, username).apply()
    }

    fun getFullName(): String = prefs.getString(KEY_FULL_NAME, "") ?: ""

    fun setFullName(fullName: String) {
        prefs.edit().putString(KEY_FULL_NAME, fullName).apply()
    }

    fun isSudoPasswordRequired(): Boolean = prefs.getBoolean(KEY_SUDO_REQUIRE_PASSWORD, true)

    fun setSudoPasswordRequired(required: Boolean) {
        prefs.edit().putBoolean(KEY_SUDO_REQUIRE_PASSWORD, required).apply()
    }

    fun getGpuBackend(): String = prefs.getString(KEY_GPU_BACKEND, "auto") ?: "auto"

    fun setGpuBackend(backend: String) {
        prefs.edit().putString(KEY_GPU_BACKEND, backend).apply()
    }

    fun getExecutionEngine(): String = prefs.getString(KEY_EXECUTION_ENGINE, "native") ?: "native"

    fun setExecutionEngine(engine: String) {
        prefs.edit().putString(KEY_EXECUTION_ENGINE, engine).apply()
    }

    fun getTouchMode(): String = prefs.getString(KEY_TOUCH_MODE, "trackpad") ?: "trackpad"

    fun setTouchMode(mode: String) {
        prefs.edit().putString(KEY_TOUCH_MODE, mode).apply()
    }

    fun isFloatingOverlayVisible(): Boolean = prefs.getBoolean(KEY_FLOATING_OVERLAY, true)

    fun setFloatingOverlayVisible(visible: Boolean) {
        prefs.edit().putBoolean(KEY_FLOATING_OVERLAY, visible).apply()
    }

    fun getAudioLatencyMode(): String = prefs.getString(KEY_AUDIO_LATENCY_MODE, "auto") ?: "auto"

    fun setAudioLatencyMode(mode: String) {
        prefs.edit().putString(KEY_AUDIO_LATENCY_MODE, mode).apply()
    }

    fun isMicEnabled(): Boolean = prefs.getBoolean(KEY_MIC_ENABLED, true)

    fun setMicEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MIC_ENABLED, enabled).apply()
    }

    fun isCameraEnabled(): Boolean = prefs.getBoolean(KEY_CAMERA_ENABLED, true)

    fun setCameraEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CAMERA_ENABLED, enabled).apply()
    }

    fun getCameraLens(): String = prefs.getString(KEY_CAMERA_LENS, "auto") ?: "auto"

    fun setCameraLens(lens: String) {
        prefs.edit().putString(KEY_CAMERA_LENS, lens).apply()
    }

    fun getCameraProfile(): String = prefs.getString(KEY_CAMERA_PROFILE, "720p30") ?: "720p30"

    fun setCameraProfile(profile: String) {
        prefs.edit().putString(KEY_CAMERA_PROFILE, profile).apply()
    }

    fun isV4l2ShimEnabled(): Boolean = prefs.getBoolean(KEY_V4L2_SHIM_ENABLED, true)

    fun setV4l2ShimEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_V4L2_SHIM_ENABLED, enabled).apply()
    }

    fun getLastSyncedAppVersionCode(): Long = prefs.getLong(KEY_LAST_SYNCED_VERSION_CODE, 0L)

    fun setLastSyncedAppVersionCode(versionCode: Long) {
        prefs.edit().putLong(KEY_LAST_SYNCED_VERSION_CODE, versionCode).apply()
    }

    fun isPendingCustomPackageUpgrade(): Boolean = prefs.getBoolean(KEY_PENDING_CUSTOM_UPGRADE, false)

    fun setPendingCustomPackageUpgrade(pending: Boolean) {
        prefs.edit().putBoolean(KEY_PENDING_CUSTOM_UPGRADE, pending).apply()
    }

    fun isAutoUpgradeOnAppUpdate(): Boolean = prefs.getBoolean(KEY_AUTO_UPGRADE_ON_APP_UPDATE, true)

    fun setAutoUpgradeOnAppUpdate(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_UPGRADE_ON_APP_UPDATE, enabled).apply()
    }

    fun getThemeMode(): String = prefs.getString(KEY_THEME_MODE, "system") ?: "system"

    fun setThemeMode(mode: String) {
        prefs.edit().putString(KEY_THEME_MODE, mode).apply()
    }

    fun getDesktopScalePercent(): Int = prefs.getInt(KEY_DESKTOP_SCALE_PERCENT, 125).coerceIn(100, 200)

    fun setDesktopScalePercent(percent: Int) {
        prefs.edit().putInt(KEY_DESKTOP_SCALE_PERCENT, percent.coerceIn(100, 200)).apply()
    }

    companion object {
        private const val PREFS_NAME = "droidlinux_prefs"
        private const val KEY_SETUP_COMPLETE = "setup_complete"
        private const val KEY_USERNAME = "linux_username"
        private const val KEY_FULL_NAME = "linux_full_name"
        private const val KEY_SUDO_REQUIRE_PASSWORD = "sudo_require_password"
        private const val KEY_GPU_BACKEND = "gpu_backend"
        private const val KEY_EXECUTION_ENGINE = "execution_engine"
        private const val KEY_TOUCH_MODE = "touch_mode"
        private const val KEY_FLOATING_OVERLAY = "floating_overlay_visible"
        private const val KEY_AUDIO_LATENCY_MODE = "audio_latency_mode"
        private const val KEY_MIC_ENABLED = "mic_enabled"
        private const val KEY_CAMERA_ENABLED = "camera_enabled"
        private const val KEY_CAMERA_LENS = "camera_lens"
        private const val KEY_CAMERA_PROFILE = "camera_profile"
        private const val KEY_V4L2_SHIM_ENABLED = "v4l2_shim_enabled"
        private const val KEY_LAST_SYNCED_VERSION_CODE = "last_synced_app_version_code"
        private const val KEY_PENDING_CUSTOM_UPGRADE = "pending_custom_package_upgrade"
        private const val KEY_AUTO_UPGRADE_ON_APP_UPDATE = "auto_upgrade_on_app_update"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_DESKTOP_SCALE_PERCENT = "desktop_scale_percent"
    }
}
