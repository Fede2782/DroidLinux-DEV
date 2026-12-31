// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.content.Context
import android.content.SharedPreferences

/** Execution engine selectable in Settings -> User & Security. */
enum class ExecutionEngine(val key: String) {
    NATIVE("native"),
    PROOT("proot"),
    ;

    companion object {
        fun fromKey(key: String?): ExecutionEngine =
            entries.firstOrNull { it.key == key } ?: NATIVE
    }
}

/** Light / Dark / System theme override for Material 3 Expressive UI. */
enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/**
 * Persistent preferences for Milestone 1 configuration.
 *
 * Security invariant: plaintext user passwords and Ubuntu Pro subscription tokens
 * are NEVER stored in SharedPreferences.
 */
object DroidLinuxPrefs {
    private const val PREFS_NAME = "droidlinux_prefs"

    private const val KEY_SETUP_COMPLETE = "setup_complete"
    private const val KEY_FULL_NAME = "user_full_name"
    private const val KEY_USERNAME = "user_name"
    private const val KEY_SUDO_REQUIRE_PASSWORD = "sudo_require_password"
    private const val KEY_EXECUTION_ENGINE = "execution_engine"
    private const val KEY_TERMINAL_FONT_SP = "terminal_font_sp"
    private const val KEY_SHOW_EXTRA_KEYS = "show_extra_keys"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_HOSTNAME = "guest_hostname"
    private const val KEY_PRO_ATTACHED = "ubuntu_pro_attached"
    private const val KEY_PRO_ESM_INFRA = "ubuntu_pro_esm_infra"
    private const val KEY_PRO_ESM_APPS = "ubuntu_pro_esm_apps"
    private const val KEY_PRO_EXPIRES = "ubuntu_pro_expires"
    private const val KEY_SYNCED_LOCALE = "synced_locale_tag"
    private const val KEY_SYNCED_LOCALE_PACK_TAG = "synced_locale_pack_tag"
    private const val KEY_SYNCED_LOCALE_PACKAGES = "synced_locale_packages"
    private const val KEY_SYNCED_KEYBOARD = "synced_keyboard_spec"
    private const val KEY_SYNCED_TIMEZONE = "synced_timezone_id"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isSetupComplete(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SETUP_COMPLETE, false)

    fun setSetupComplete(context: Context, complete: Boolean) {
        prefs(context).edit().putBoolean(KEY_SETUP_COMPLETE, complete).apply()
    }

    fun fullName(context: Context): String =
        prefs(context).getString(KEY_FULL_NAME, "DroidLinux User") ?: "DroidLinux User"

    fun username(context: Context): String =
        prefs(context).getString(KEY_USERNAME, "user") ?: "user"

    fun saveUserAccount(context: Context, fullName: String, username: String, sudoRequirePassword: Boolean) {
        prefs(context).edit()
            .putString(KEY_FULL_NAME, fullName)
            .putString(KEY_USERNAME, username)
            .putBoolean(KEY_SUDO_REQUIRE_PASSWORD, sudoRequirePassword)
            .apply()
    }

    fun sudoRequirePassword(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SUDO_REQUIRE_PASSWORD, true)

    fun setSudoRequirePassword(context: Context, required: Boolean) {
        prefs(context).edit().putBoolean(KEY_SUDO_REQUIRE_PASSWORD, required).apply()
    }

    fun executionEngine(context: Context): ExecutionEngine =
        ExecutionEngine.fromKey(prefs(context).getString(KEY_EXECUTION_ENGINE, ExecutionEngine.NATIVE.key))

    fun setExecutionEngine(context: Context, engine: ExecutionEngine) {
        prefs(context).edit().putString(KEY_EXECUTION_ENGINE, engine.key).apply()
    }

    fun terminalFontSizeSp(context: Context): Int =
        prefs(context).getInt(KEY_TERMINAL_FONT_SP, 14).coerceIn(10, 24)

    fun setTerminalFontSizeSp(context: Context, sp: Int) {
        prefs(context).edit().putInt(KEY_TERMINAL_FONT_SP, sp.coerceIn(10, 24)).apply()
    }

    fun showExtraKeys(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_EXTRA_KEYS, true)

    fun setShowExtraKeys(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_EXTRA_KEYS, show).apply()
    }

    fun themeMode(context: Context): ThemeMode =
        ThemeMode.fromKey(prefs(context).getString(KEY_THEME_MODE, ThemeMode.SYSTEM.key))

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.key).apply()
    }

    fun hostname(context: Context): String =
        prefs(context).getString(KEY_HOSTNAME, "droidlinux") ?: "droidlinux"

    fun saveUbuntuProStatus(context: Context, status: UbuntuProStatus) {
        prefs(context).edit()
            .putBoolean(KEY_PRO_ATTACHED, status.attached)
            .putBoolean(KEY_PRO_ESM_INFRA, status.esmInfraEnabled)
            .putBoolean(KEY_PRO_ESM_APPS, status.esmAppsEnabled)
            .putString(KEY_PRO_EXPIRES, status.expiresAt.orEmpty())
            .apply()
    }

    fun cachedUbuntuProStatus(context: Context): UbuntuProStatus {
        val p = prefs(context)
        return UbuntuProStatus(
            attached = p.getBoolean(KEY_PRO_ATTACHED, false),
            esmInfraEnabled = p.getBoolean(KEY_PRO_ESM_INFRA, false),
            esmAppsEnabled = p.getBoolean(KEY_PRO_ESM_APPS, false),
            expiresAt = p.getString(KEY_PRO_EXPIRES, "")?.ifEmpty { null },
        )
    }

    fun lastSyncedLocaleTag(context: Context): String? =
        prefs(context).getString(KEY_SYNCED_LOCALE, null)?.ifBlank { null }

    fun languagePackInstalledForTag(context: Context): String? =
        prefs(context).getString(KEY_SYNCED_LOCALE_PACK_TAG, null)?.ifBlank { null }

    fun installedLanguagePackages(context: Context): List<String> =
        prefs(context).getString(KEY_SYNCED_LOCALE_PACKAGES, "")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    fun lastSyncedKeyboardLayout(context: Context): String? =
        prefs(context).getString(KEY_SYNCED_KEYBOARD, null)?.ifBlank { null }

    fun lastSyncedTimezone(context: Context): String? =
        prefs(context).getString(KEY_SYNCED_TIMEZONE, null)?.ifBlank { null }

    fun saveSyncedEnvironment(
        context: Context,
        localeTag: String,
        keyboardSpec: String,
        timezoneId: String,
        languagePackInstalled: Boolean,
        installedPackages: List<String> = emptyList(),
    ) {
        prefs(context).edit()
            .putString(KEY_SYNCED_LOCALE, localeTag)
            .putString(KEY_SYNCED_KEYBOARD, keyboardSpec)
            .putString(KEY_SYNCED_TIMEZONE, timezoneId)
            .apply {
                if (languagePackInstalled) {
                    putString(KEY_SYNCED_LOCALE_PACK_TAG, localeTag)
                    if (installedPackages.isNotEmpty()) {
                        putString(KEY_SYNCED_LOCALE_PACKAGES, installedPackages.joinToString(","))
                    }
                }
            }
            .apply()
    }
}
