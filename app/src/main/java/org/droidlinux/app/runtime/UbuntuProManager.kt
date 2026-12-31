// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.UUID

/**
 * Verified Ubuntu Pro attachment state returned by `pro status --format json`.
 */
data class UbuntuProStatus(
    val attached: Boolean = false,
    val esmInfraEnabled: Boolean = false,
    val esmAppsEnabled: Boolean = false,
    val expiresAt: String? = null,
    val accountName: String? = null,
    val errorMessage: String? = null,
) {
    /** True when attached and BOTH userspace ESM channels are active. */
    val isFullyEnabled: Boolean
        get() = attached && esmInfraEnabled && esmAppsEnabled

    /**
     * Human-readable expiry date, or `null` when Canonical returns the perpetual
     * sentinel (`9999-12-31...`, used for Ubuntu Pro Personal) or no expiry applies.
     */
    val formattedExpiresAt: String?
        get() = UbuntuProManager.formatExpiryForDisplay(expiresAt)
}

/**
 * Manages non-interactive Ubuntu Pro attachment exclusively for userspace
 * security update channels (`esm-infra` and `esm-apps` — 10 years of Ubuntu
 * LTS security updates), deliberately excluding kernel services (`livepatch`,
 * `fips`, `realtime-kernel`) that cannot run inside unrooted Android.
 *
 * Security invariants:
 * - Writes the `--attach-config` YAML to a private `0600` temp file inside
 *   Android's host tmp directory (`LinuxRuntime.tmpDir(context)`), which is
 *   bind-mounted to guest `/tmp`.
 * - Overwrites the temp file with zeros and unlinks it in `finally` immediately
 *   after `pro attach` finishes (whether it succeeded or failed).
 * - Never persists the raw Ubuntu Pro token to SharedPreferences or logs.
 */
object UbuntuProManager {
    const val PRO_DASHBOARD_URL = "https://ubuntu.com/pro/dashboard"

    /** Services enabled exclusively by DroidLinux (never livepatch or kernel modules). */
    val ALLOWED_SERVICES: List<String> = listOf("esm-infra", "esm-apps")

    /**
     * Generates the non-interactive `ubuntu-pro-client` attach configuration YAML.
     * Rejects empty or whitespace/newline-containing tokens.
     */
    fun buildAttachConfigYaml(rawToken: String): String {
        val token = rawToken.trim()
        require(token.isNotEmpty() && token.none { it.isWhitespace() || it == ':' || it == '"' || it == '\'' }) {
            "Invalid Ubuntu Pro token format."
        }
        return buildString {
            append("token: ").append(token).append('\n')
            append("enable_services:\n")
            ALLOWED_SERVICES.forEach { svc ->
                append("  - ").append(svc).append('\n')
            }
        }
    }

    /**
     * Formats an Ubuntu Pro `expires` timestamp for display, returning `null` for
     * Canonical's non-expiring sentinel (`9999-12-31...`, used on free Personal
     * subscriptions) or empty/`n/a` values so the UI omits the line cleanly.
     */
    fun formatExpiryForDisplay(rawExpires: String?, locale: Locale = Locale.getDefault()): String? {
        val trimmed = rawExpires?.trim().orEmpty()
        if (trimmed.isEmpty() ||
            trimmed.equals("n/a", ignoreCase = true) ||
            trimmed.equals("none", ignoreCase = true) ||
            trimmed.equals("null", ignoreCase = true)
        ) {
            return null
        }

        val date: LocalDate? = runCatching { OffsetDateTime.parse(trimmed).toLocalDate() }.getOrNull()
            ?: runCatching { LocalDate.parse(trimmed.take(10)) }.getOrNull()
        if (date != null) {
            if (date.year >= 9999) return null
            return runCatching {
                date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
            }.getOrElse { date.toString() }
        }
        if (trimmed.startsWith("9999-")) return null
        return trimmed
    }

    /**
     * Parses `pro status --format json` output into [UbuntuProStatus].
     */
    fun parseStatusJson(rawJson: String): UbuntuProStatus {
        return try {
            val trimmed = rawJson.trim()
            val jsonStart = trimmed.indexOf('{')
            if (jsonStart < 0) {
                return UbuntuProStatus(errorMessage = "Unexpected pro status output (no JSON object).")
            }
            val root = JSONObject(trimmed.substring(jsonStart))
            val attached = root.optBoolean("attached", false)
            val rawExpires = root.optString("expires", "").ifBlank { null }
            val expires = rawExpires?.takeIf { formatExpiryForDisplay(it) != null }
            val accountName = root.optJSONObject("account")?.optString("name", "")?.ifBlank { null }

            var esmInfra = false
            var esmApps = false
            val services = root.optJSONArray("services")
            if (services != null) {
                for (i in 0 until services.length()) {
                    val svc = services.optJSONObject(i) ?: continue
                    val name = svc.optString("name", "")
                    val status = svc.optString("status", "")
                    if (name == "esm-infra") esmInfra = (status == "enabled")
                    if (name == "esm-apps") esmApps = (status == "enabled")
                }
            }

            UbuntuProStatus(
                attached = attached,
                esmInfraEnabled = esmInfra,
                esmAppsEnabled = esmApps,
                expiresAt = expires,
                accountName = accountName,
            )
        } catch (e: Exception) {
            UbuntuProStatus(errorMessage = "Failed to parse pro status JSON: ${e.message}")
        }
    }

    /**
     * Redacts Ubuntu Pro tokens and shadow hashes from diagnostic output.
     */
    fun redactSecrets(text: String): String {
        var cleaned = text
        cleaned = TOKEN_FIELD_REGEX.replace(cleaned, "token: [REDACTED]")
        cleaned = PRO_ATTACH_ARG_REGEX.replace(cleaned, "pro attach [REDACTED]")
        cleaned = SHADOW_HASH_REGEX.replace(cleaned, "[REDACTED_HASH]")
        return cleaned
    }

    /**
     * Prepares a tiny Python `sitecustomize.py` directory inside `<files>/tmp/.dl-pro-site`
     * (accessible inside the guest at `/tmp/.dl-pro-site`) so any unanticipated Android
     * SELinux `PermissionError` when `uaclient` probes read-only `/sys/` or `/proc/` files
     * degrades cleanly to `FileNotFoundError` (which `ubuntu-pro-client` already handles).
     */
    internal fun ensureProPythonCompatEnv(context: Context): Map<String, String> {
        val siteDir = File(LinuxRuntime.tmpDir(context), ".dl-pro-site").apply { mkdirs() }
        val shimFile = File(siteDir, "sitecustomize.py")
        if (!shimFile.isFile || runCatching { shimFile.readText() != PRO_SITECUSTOMIZE_PY }.getOrDefault(true)) {
            shimFile.writeText(PRO_SITECUSTOMIZE_PY, Charsets.UTF_8)
            shimFile.setReadable(true, false)
        }
        return mapOf("PYTHONPATH" to "/tmp/.dl-pro-site")
    }

    /**
     * Attaches Ubuntu Pro non-interactively, enabling ONLY `esm-infra` and `esm-apps`,
     * shreds the temporary YAML file immediately, and returns the verified [UbuntuProStatus].
     */
    fun attach(
        context: Context,
        rawToken: String,
        onLogLine: ((String) -> Unit)? = null,
    ): UbuntuProStatus {
        val token = rawToken.trim()
        val yaml = try {
            buildAttachConfigYaml(token)
        } catch (e: IllegalArgumentException) {
            return UbuntuProStatus(errorMessage = e.message)
        }

        val root = LinuxRuntime.rootDir(context)
        LinuxRuntime.ensureMachineId(root)
        LinuxNetworkLinkComponent(context, root).publishNow()
        val proEnv = ensureProPythonCompatEnv(context)

        // Write into the host directory bound to guest /tmp (LinuxRuntime.defaultBinds maps files/tmp -> /tmp).
        val tmpDir = LinuxRuntime.tmpDir(context)
        val tempFileName = ".dl-pro-${UUID.randomUUID()}.yaml"
        val hostTempFile = File(tmpDir, tempFileName)
        val guestTempPath = "/tmp/$tempFileName"
        val safeLog: ((String) -> Unit)? = onLogLine?.let { cb ->
            { line -> cb(redactSecrets(line)) }
        }

        val attachResult = try {
            hostTempFile.writeText(yaml, Charsets.UTF_8)
            runCatching { Os.chmod(hostTempFile.path, 0b110_000_000) } // 0600

            // Primary path: single atomic --attach-config invocation.
            val primary = RootSpawner.runElevated(
                context = context,
                guestArgv = listOf("pro", "attach", "--attach-config", guestTempPath),
                extraEnv = proEnv,
                timeoutSeconds = 180L,
                onOutputLine = safeLog,
            )

            if (primary.exitCode == 0) {
                primary
            } else {
                // Fallback path: attach --no-auto-enable then enable strictly esm-infra & esm-apps.
                val attachOnly = RootSpawner.runElevated(
                    context = context,
                    guestArgv = listOf("pro", "attach", token, "--no-auto-enable"),
                    extraEnv = proEnv,
                    timeoutSeconds = 180L,
                    onOutputLine = safeLog,
                )
                if (attachOnly.exitCode != 0) {
                    attachOnly
                } else {
                    RootSpawner.runElevated(
                        context = context,
                        guestArgv = listOf("pro", "enable", "esm-infra", "esm-apps", "--assume-yes"),
                        extraEnv = proEnv,
                        timeoutSeconds = 180L,
                        onOutputLine = safeLog,
                    )
                }
            }
        } finally {
            shredAndDelete(hostTempFile)
        }

        if (attachResult.exitCode != 0) {
            val message = redactSecrets((attachResult.stderr + "\n" + attachResult.stdout).trim())
                .ifEmpty { "Ubuntu Pro attach exited with code ${attachResult.exitCode}." }
            return UbuntuProStatus(errorMessage = message)
        }

        val verified = queryStatus(context)
        DroidLinuxPrefs.saveUbuntuProStatus(context, verified)
        return verified
    }

    /**
     * Queries live Ubuntu Pro status via `pro status --format json` and updates the UI cache.
     */
    fun queryStatus(context: Context): UbuntuProStatus {
        val root = LinuxRuntime.rootDir(context)
        LinuxRuntime.ensureMachineId(root)
        val result = RootSpawner.runElevated(
            context = context,
            guestArgv = listOf("pro", "status", "--format", "json"),
            extraEnv = ensureProPythonCompatEnv(context),
            timeoutSeconds = 60L,
        )
        if (result.exitCode != 0 && result.stdout.isBlank()) {
            val err = redactSecrets(result.stderr.trim())
                .ifEmpty { "Could not run 'pro status' (exit ${result.exitCode})." }
            return DroidLinuxPrefs.cachedUbuntuProStatus(context).copy(errorMessage = err)
        }
        val parsed = parseStatusJson(result.stdout)
        if (parsed.errorMessage == null) {
            DroidLinuxPrefs.saveUbuntuProStatus(context, parsed)
        }
        return parsed
    }

    /**
     * Detaches the Ubuntu Pro subscription cleanly via `pro detach --assume-yes`.
     */
    fun detach(context: Context): UbuntuProStatus {
        val result = RootSpawner.runElevated(
            context = context,
            guestArgv = listOf("pro", "detach", "--assume-yes"),
            extraEnv = ensureProPythonCompatEnv(context),
            timeoutSeconds = 90L,
        )
        if (result.exitCode != 0) {
            return DroidLinuxPrefs.cachedUbuntuProStatus(context).copy(
                errorMessage = redactSecrets(result.stderr.trim())
                    .ifEmpty { "Detach failed (exit ${result.exitCode})." },
            )
        }
        val detached = UbuntuProStatus(attached = false)
        DroidLinuxPrefs.saveUbuntuProStatus(context, detached)
        return detached
    }

    private fun shredAndDelete(file: File) {
        if (!file.exists()) return
        runCatching {
            val length = file.length().toInt().coerceAtLeast(1)
            RandomAccessFile(file, "rws").use { raf ->
                raf.seek(0L)
                raf.write(ByteArray(length))
            }
        }
        file.delete()
    }

    private val TOKEN_FIELD_REGEX = Regex("""(?im)^(\s*token\s*:\s*).*$""")
    private val PRO_ATTACH_ARG_REGEX = Regex("""pro\s+attach\s+(?!-)\S+""")
    private val SHADOW_HASH_REGEX = Regex("""\$(?:y|6|5|2[aby])\$[^\s:]+""")

    internal val PRO_SITECUSTOMIZE_PY = """
        # SPDX-License-Identifier: GPL-3.0-only
        # Android SELinux compatibility guard for ubuntu-pro-client:
        # Converts unexpected PermissionError on read-only /sys/ and /proc/ probes
        # into FileNotFoundError, which uaclient handles gracefully.
        import builtins
        import errno
        import io
        import os

        _orig_open = builtins.open
        _orig_io_open = io.open

        def _is_sys_or_proc(file):
            try:
                path = os.fspath(file)
            except TypeError:
                return False
            if isinstance(path, bytes):
                return path.startswith((b"/sys/", b"/proc/"))
            return isinstance(path, str) and path.startswith(("/sys/", "/proc/"))

        def _safe_open(file, mode="r", *args, **kwargs):
            try:
                return _orig_open(file, mode, *args, **kwargs)
            except PermissionError as exc:
                if _is_sys_or_proc(file) and ("r" in mode or mode == ""):
                    raise FileNotFoundError(errno.ENOENT, "Inaccessible on Android", file) from exc
                raise

        builtins.open = _safe_open
        io.open = _safe_open
    """.trimIndent() + "\n"
}
