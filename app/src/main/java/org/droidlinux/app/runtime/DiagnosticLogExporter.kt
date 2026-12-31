// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import org.droidlinux.app.BuildConfig
import org.droidlinux.app.assets.AssetIntegrityChecker
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates a redacted diagnostic report (hardware/OS metadata, asset integrity
 * report, runtime preferences, Ubuntu Pro status, and recent app logcat lines)
 * and exports it via Android's share sheet using [FileProvider].
 */
object DiagnosticLogExporter {
    fun buildDiagnosticReport(context: Context): String {
        val root = LinuxRuntime.rootDir(context)
        val assets = AssetIntegrityChecker.check(context, root)
        val pro = DroidLinuxPrefs.cachedUbuntuProStatus(context)
        val localeCfg = SystemEnvironmentSync.resolveHostConfig(context)

        val logcatTail = runCatching {
            val proc = ProcessBuilder("logcat", "-d", "-t", "200", "*:I").redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            proc.waitFor()
            UbuntuProManager.redactSecrets(text)
        }.getOrElse { "(logcat unavailable: ${it.message})" }

        return buildString {
            append("=== DroidLinux Diagnostic Report ===\n")
            append("Timestamp: ").append(SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date())).append('\n')
            append("App Version: ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
            append("Package: ").append(context.packageName).append('\n')
            append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            append(" | SoC: ").append(Build.SOC_MODEL).append(" | ABIs: ").append(Build.SUPPORTED_ABIS.joinToString()).append('\n')
            append("Setup Complete: ").append(DroidLinuxPrefs.isSetupComplete(context)).append('\n')
            append("Username: ").append(DroidLinuxPrefs.username(context)).append('\n')
            append("Sudo Require Password: ").append(DroidLinuxPrefs.sudoRequirePassword(context)).append('\n')
            append("Execution Engine: ").append(DroidLinuxPrefs.executionEngine(context).key).append('\n')
            append("Active GuestWorkers: ").append(GuestWorkers.activeWorkerCount()).append('\n')
            append("Ubuntu Pro: attached=").append(pro.attached)
                .append(", esm-infra=").append(pro.esmInfraEnabled)
                .append(", esm-apps=").append(pro.esmAppsEnabled)
                .append(", expires=").append(pro.expiresAt ?: "n/a").append('\n')
            append("Locale & Regional: android=").append(localeCfg.bcp47Tag)
                .append(" (perApp=").append(localeCfg.isPerAppOverride).append(")")
                .append(", linux=").append(localeCfg.posixLocale)
                .append(", packs=").append(localeCfg.languagePackPackages.joinToString("+"))
                .append(", xkb=").append(localeCfg.xkbLayout)
                .append(if (localeCfg.xkbVariant.isNotEmpty()) "(${localeCfg.xkbVariant})" else "")
                .append(", tz=").append(localeCfg.timezoneId).append('\n')
            append("\n--- Asset Integrity ---\n")
            assets.items.forEach { item ->
                append(if (item.present) "[OK] " else "[MISSING/${item.severity}] ")
                append(item.displayName).append(" -> ").append(item.detail).append('\n')
            }
            append("\n--- Recent Logcat (Redacted) ---\n")
            append(logcatTail).append('\n')
        }
    }

    fun createShareIntent(context: Context): Intent {
        val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val file = File(dir, "droidlinux-diagnostics.txt")
        file.writeText(buildDiagnosticReport(context), Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "DroidLinux Diagnostics (${BuildConfig.VERSION_NAME})")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
