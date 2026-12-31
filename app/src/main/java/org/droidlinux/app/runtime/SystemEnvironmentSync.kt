// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.app.LocaleManager
import android.content.Context
import android.system.Os
import android.util.Log
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * Resolved Linux locale, Ubuntu language pack list, XKB keyboard configuration,
 * and IANA timezone derived from Android's per-app language (Android 13+ `LocaleManager`),
 * active IME/keyboard locale, and device timezone.
 */
data class LinuxLocaleConfig(
    /** Canonical BCP-47 tag read from Android (e.g., `it-IT`, `en-GB`, `zh-Hans-CN`). */
    val bcp47Tag: String,
    /** Human-readable display label (e.g., `Italian (Italy)`). */
    val displayName: String,
    /** True when the user explicitly set a per-app language in Android Settings. */
    val isPerAppOverride: Boolean,
    /** Ubuntu POSIX UTF-8 locale identifier (e.g., `it_IT.UTF-8`). */
    val posixLocale: String,
    /** GNU gettext `LANGUAGE` fallback chain (e.g., `it_IT:it:en_US:en`). */
    val languageEnv: String,
    /** Language code passed to Ubuntu's `check-language-support -l <code>` (e.g., `it`, `pt_BR`, `zh_CN`). */
    val checkLanguageSupportCode: String,
    /** Primary Ubuntu APT language-pack packages (fallback if check-language-support returns empty). */
    val languagePackPackages: List<String>,
    /** XKB keyboard model (`pc105`). */
    val xkbModel: String,
    /** XKB keyboard layout code matching Android's keyboard/locale (e.g., `it`, `us`, `gb`, `de`). */
    val xkbLayout: String,
    /** Optional XKB layout variant (e.g., `mac`, `intl`, or empty string). */
    val xkbVariant: String,
    /** Sanitized IANA timezone identifier (e.g., `Europe/Rome`, `Asia/Kolkata`, `UTC`). */
    val timezoneId: String,
)

/** Outcome of [SystemEnvironmentSync.syncAndInstall]. */
data class EnvironmentSyncResult(
    val config: LinuxLocaleConfig,
    val offlineFilesApplied: Boolean,
    val languagePackInstalled: Boolean,
    val tzdataConfigured: Boolean,
    val installedPackages: List<String> = emptyList(),
    val message: String,
    val warning: String? = null,
)

/**
 * Synchronizes Android's per-app custom language (`LocaleManager`, Android 13+),
 * keyboard layout, and timezone (`tzdata`) into the Ubuntu 26.04 LTS guest environment.
 *
 * Sync runs automatically:
 *  - During First-Boot Setup Wizard provisioning.
 *  - Whenever the user changes DroidLinux's language in Android Settings or the timezone changes.
 *  - On demand via Settings -> Language, Keyboard & Timezone -> Sync Now.
 */
object SystemEnvironmentSync {
    private const val TAG = "SystemEnvironmentSync"

    private val TIMEZONE_REGEX = Regex("^[A-Za-z0-9_+\\-]+(?:/[A-Za-z0-9_+\\-]+){0,2}$")
    private val CHECK_LANG_CODE_REGEX = Regex("^[a-z]{2,3}(?:_[A-Z]{2})?$")

    /** Default region code when Android supplies a bare language tag (e.g., `it` -> `IT`). */
    private val DEFAULT_COUNTRY_FOR_LANG = mapOf(
        "en" to "US",
        "it" to "IT",
        "de" to "DE",
        "fr" to "FR",
        "es" to "ES",
        "pt" to "PT",
        "nl" to "NL",
        "pl" to "PL",
        "ru" to "RU",
        "uk" to "UA",
        "tr" to "TR",
        "ar" to "EG",
        "hi" to "IN",
        "ja" to "JP",
        "ko" to "KR",
        "zh" to "CN",
        "sv" to "SE",
        "cs" to "CZ",
        "ro" to "RO",
        "el" to "GR",
        "vi" to "VN",
        "id" to "ID",
    )

    /**
     * Inspects Android's per-app language (`LocaleManager.applicationLocales`),
     * active IME subtype locale, and device timezone to build a [LinuxLocaleConfig].
     */
    fun resolveHostConfig(context: Context): LinuxLocaleConfig {
        val localeManager = context.getSystemService(LocaleManager::class.java)
        val appLocales = runCatching { localeManager?.applicationLocales }.getOrNull()
        val isPerAppOverride = appLocales != null && !appLocales.isEmpty
        val activeLocale = if (isPerAppOverride) {
            appLocales!!.get(0) ?: Locale.getDefault()
        } else {
            Locale.getDefault()
        }

        // Prefer the active Android keyboard/IME subtype language tag (API 24+, always present on minSdk 35),
        // falling back to the effective app/system locale.
        val imeLocaleTag = runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.currentInputMethodSubtype?.languageTag?.takeIf { it.isNotBlank() }
        }.getOrNull()

        val timezoneId = TimeZone.getDefault().id
        return mapToLinuxConfig(
            bcp47LocaleTag = activeLocale.toLanguageTag(),
            keyboardLocaleTag = imeLocaleTag ?: activeLocale.toLanguageTag(),
            timezoneId = timezoneId,
            isPerAppOverride = isPerAppOverride,
        )
    }

    /**
     * Pure deterministic mapper from Android BCP-47 locale, keyboard locale, and IANA timezone
     * into Ubuntu POSIX locale, APT `language-pack-*` names, XKB layout, and sanitized timezone.
     */
    fun mapToLinuxConfig(
        bcp47LocaleTag: String,
        keyboardLocaleTag: String = bcp47LocaleTag,
        timezoneId: String = "UTC",
        isPerAppOverride: Boolean = false,
    ): LinuxLocaleConfig {
        val locale = Locale.forLanguageTag(bcp47LocaleTag.ifBlank { "en-US" })
        val lang = locale.language.lowercase(Locale.ROOT).ifBlank { "en" }
        val script = locale.script
        val rawCountry = locale.country.uppercase(Locale.ROOT)

        val country = when {
            rawCountry.isNotEmpty() -> rawCountry
            lang == "zh" && script.equals("Hant", ignoreCase = true) -> "TW"
            lang == "zh" -> "CN"
            else -> DEFAULT_COUNTRY_FOR_LANG[lang] ?: "US"
        }

        val posixBase = "${lang}_${country}"
        val posixLocale = "$posixBase.UTF-8"

        val languageEnv = if (lang == "en") {
            "${posixBase}:en"
        } else {
            "${posixBase}:${lang}:en_US:en"
        }

        val checkLangCode = when {
            lang == "zh" && (script.equals("Hant", ignoreCase = true) || country in setOf("TW", "HK", "MO")) -> "zh_TW"
            lang == "zh" -> "zh_CN"
            lang == "pt" && country == "BR" -> "pt_BR"
            lang == "en" && country == "GB" -> "en_GB"
            else -> lang
        }

        val primaryPack = when {
            lang == "zh" && (script.equals("Hant", ignoreCase = true) || country in setOf("TW", "HK", "MO")) ->
                "language-pack-zh-hant"
            lang == "zh" -> "language-pack-zh-hans"
            else -> "language-pack-$lang"
        }
        val languagePacks = if (primaryPack == "language-pack-en") {
            listOf("language-pack-en")
        } else {
            listOf(primaryPack, "language-pack-en")
        }

        val (xkbLayout, xkbVariant) = mapLocaleToXkb(keyboardLocaleTag.ifBlank { bcp47LocaleTag })
        val safeTz = sanitizeTimezoneId(timezoneId)
        val display = locale.getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
            .ifBlank { bcp47LocaleTag }

        return LinuxLocaleConfig(
            bcp47Tag = locale.toLanguageTag().ifBlank { "en-US" },
            displayName = display,
            isPerAppOverride = isPerAppOverride,
            posixLocale = posixLocale,
            languageEnv = languageEnv,
            checkLanguageSupportCode = checkLangCode,
            languagePackPackages = languagePacks,
            xkbModel = "pc105",
            xkbLayout = xkbLayout,
            xkbVariant = xkbVariant,
            timezoneId = safeTz,
        )
    }

    /**
     * Maps a BCP-47 Android locale/IME tag to a standard Linux XKB `(layout, variant)` pair.
     */
    internal fun mapLocaleToXkb(tag: String): Pair<String, String> {
        val loc = Locale.forLanguageTag(tag)
        val lang = loc.language.lowercase(Locale.ROOT)
        val country = loc.country.uppercase(Locale.ROOT)

        return when (lang) {
            "en" -> when (country) {
                "GB", "UK" -> "gb" to ""
                else -> "us" to ""
            }
            "it" -> "it" to ""
            "de" -> when (country) {
                "CH" -> "ch" to ""
                "AT" -> "at" to ""
                else -> "de" to ""
            }
            "fr" -> when (country) {
                "CA" -> "ca" to ""
                "CH" -> "ch" to "fr"
                "BE" -> "be" to ""
                else -> "fr" to ""
            }
            "es" -> when (country) {
                "ES", "" -> "es" to ""
                else -> "latam" to ""
            }
            "pt" -> when (country) {
                "BR" -> "br" to ""
                else -> "pt" to ""
            }
            "nl" -> if (country == "BE") "be" to "" else "nl" to ""
            "pl" -> "pl" to ""
            "ru" -> "ru" to ""
            "uk" -> "ua" to ""
            "tr" -> "tr" to ""
            "ar" -> "ara" to ""
            "hi" -> "in" to ""
            "ja" -> "jp" to ""
            "ko" -> "kr" to ""
            "sv" -> "se" to ""
            "cs" -> "cz" to ""
            "ro" -> "ro" to ""
            "el" -> "gr" to ""
            "vi" -> "vn" to ""
            else -> "us" to ""
        }
    }

    /** Validates and sanitizes an IANA timezone string against path traversal. */
    internal fun sanitizeTimezoneId(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || !TIMEZONE_REGEX.matches(trimmed)) {
            return "UTC"
        }
        return trimmed
    }

    /**
     * Immediately writes Linux locale, keyboard, and timezone configuration files
     * directly inside [rootDir] (works 100% offline with zero subprocess overhead):
     *  - `/etc/default/locale`
     *  - `/etc/locale.gen` (uncomments/adds `<posixLocale> UTF-8`)
     *  - `/etc/default/keyboard`
     *  - `/etc/timezone` and `/etc/localtime` relative symlink into `/usr/share/zoneinfo/`
     *  - `/etc/droidlinux/locale-sync.conf`
     */
    fun applyOfflineFiles(rootDir: File, config: LinuxLocaleConfig) {
        val etcDir = File(rootDir, "etc").apply { mkdirs() }
        val defaultDir = File(etcDir, "default").apply { mkdirs() }
        val dlEtcDir = File(etcDir, "droidlinux").apply { mkdirs() }

        // 1. /etc/default/locale
        File(defaultDir, "locale").writeText(
            buildString {
                append("# Managed by DroidLinux SystemEnvironmentSync\n")
                append("LANG=").append(config.posixLocale).append('\n')
                append("LANGUAGE=").append(config.languageEnv).append('\n')
            },
            Charsets.UTF_8,
        )

        // 2. Ensure /etc/locale.gen enables the target UTF-8 locale plus en_US.UTF-8 fallback.
        ensureLocaleGenEntries(File(etcDir, "locale.gen"), listOf(config.posixLocale, "en_US.UTF-8"))

        // 3. /etc/default/keyboard (Debian/Ubuntu console-setup & X11/Wayland standard format)
        File(defaultDir, "keyboard").writeText(
            buildString {
                append("# Managed by DroidLinux SystemEnvironmentSync\n")
                append("XKBMODEL=\"").append(config.xkbModel).append("\"\n")
                append("XKBLAYOUT=\"").append(config.xkbLayout).append("\"\n")
                append("XKBVARIANT=\"").append(config.xkbVariant).append("\"\n")
                append("XKBOPTIONS=\"\"\n")
                append("BACKSPACE=\"guess\"\n")
            },
            Charsets.UTF_8,
        )

        // 4. /etc/timezone and /etc/localtime symlink
        File(etcDir, "timezone").writeText(config.timezoneId + "\n", Charsets.UTF_8)
        val zoneInfoTarget = File(rootDir, "usr/share/zoneinfo/${config.timezoneId}")
        if (zoneInfoTarget.isFile) {
            val localtime = File(etcDir, "localtime")
            if (localtime.exists() || isSymlink(localtime)) {
                localtime.delete()
            }
            runCatching {
                Os.symlink("../usr/share/zoneinfo/${config.timezoneId}", localtime.path)
            }
        }

        // 5. /etc/droidlinux/locale-sync.conf (machine-readable snapshot for guest tools)
        File(dlEtcDir, "locale-sync.conf").writeText(
            buildString {
                append("# Managed by DroidLinux SystemEnvironmentSync\n")
                append("ANDROID_LOCALE=").append(config.bcp47Tag).append('\n')
                append("LANG=").append(config.posixLocale).append('\n')
                append("LANGUAGE=").append(config.languageEnv).append('\n')
                append("XKBLAYOUT=").append(config.xkbLayout).append('\n')
                append("XKBVARIANT=").append(config.xkbVariant).append('\n')
                append("TZ=").append(config.timezoneId).append('\n')
            },
            Charsets.UTF_8,
        )

        // 6. Ensure dpkg does not strip .mo translations or manpages on Ubuntu base images.
        val dpkgExcludes = File(etcDir, "dpkg/dpkg.cfg.d/excludes")
        if (dpkgExcludes.isFile) {
            val original = dpkgExcludes.readLines(Charsets.UTF_8)
            val filtered = original.filterNot { line ->
                val trimmed = line.trim()
                trimmed == "# Drop all translations" ||
                    trimmed.startsWith("path-exclude=/usr/share/locale/") ||
                    trimmed.startsWith("path-exclude=/usr/share/man/")
            }
            if (filtered.size != original.size) {
                dpkgExcludes.writeText(filtered.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
            }
        }
    }

    /**
     * Checks whether Android's active language, keyboard layout, or timezone differs
     * from what was last synced into the guest rootfs.
     */
    fun needsSync(context: Context, config: LinuxLocaleConfig = resolveHostConfig(context)): Boolean {
        val lastLocale = DroidLinuxPrefs.lastSyncedLocaleTag(context)
        val lastKb = DroidLinuxPrefs.lastSyncedKeyboardLayout(context)
        val lastTz = DroidLinuxPrefs.lastSyncedTimezone(context)
        val packInstalled = DroidLinuxPrefs.languagePackInstalledForTag(context) == config.bcp47Tag
        return !packInstalled ||
            lastLocale != config.bcp47Tag ||
            lastKb != "${config.xkbLayout}:${config.xkbVariant}" ||
            lastTz != config.timezoneId
    }

    /**
     * Builds the non-interactive shell command that ensures `language-selector-common` is
     * installed, prints the resolved package list (prefixed with `DL_LANG_PKGS:`), and installs
     * all recommended language packages returned by Ubuntu's `check-language-support -l <code>`.
     */
    internal fun buildLanguageInstallCommand(config: LinuxLocaleConfig): String {
        val code = config.checkLanguageSupportCode.takeIf { CHECK_LANG_CODE_REGEX.matches(it) } ?: "en"
        val fallback = config.languagePackPackages
            .filter { it.matches(Regex("^[a-z0-9][a-z0-9+.-]+$")) }
            .joinToString(" ")
        return buildString {
            append("export DEBIAN_FRONTEND=noninteractive; ")
            append("apt-get update && ")
            append("if ! command -v check-language-support >/dev/null 2>&1; then ")
            append("apt-get install -y --no-install-recommends language-selector-common; fi && ")
            append("pkgs=\$(check-language-support -l ").append(code).append(" 2>/dev/null || true); ")
            append("if [ -z \"\$pkgs\" ]; then pkgs=\"").append(fallback).append("\"; fi; ")
            append("echo \"DL_LANG_PKGS:\$pkgs\"; ")
            append("if [ -n \"\$pkgs\" ]; then ")
            append("apt-get install -y --no-install-recommends \$pkgs; fi")
        }
    }

    /** Parses the `DL_LANG_PKGS:` marker emitted by [buildLanguageInstallCommand]. */
    internal fun parseResolvedLanguagePackages(stdout: String, fallback: List<String>): List<String> {
        val markerLine = stdout.lineSequence()
            .firstOrNull { it.startsWith("DL_LANG_PKGS:") }
            ?.removePrefix("DL_LANG_PKGS:")
            ?.trim()
            .orEmpty()
        val parsed = markerLine.split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()
        return parsed.ifEmpty { fallback }
    }

    /**
     * Mirrors Ubuntu's `/usr/share/locale-langpack/<loc>/LC_MESSAGES/` `.mo` files into
     * `/usr/share/locale/<loc>/LC_MESSAGES/` using relative symlinks (without overwriting
     * existing catalogs) so GNU gettext finds all language-pack translations cleanly under
     * Native Userland's `bindtextdomain()` bridge as well as PRoot.
     */
    internal fun linkLangpackCatalogs(rootDir: File): Int {
        val langpackRoot = File(rootDir, "usr/share/locale-langpack")
        val localeRoot = File(rootDir, "usr/share/locale")
        if (!langpackRoot.isDirectory) return 0

        var linked = 0
        langpackRoot.listFiles()?.filter { it.isDirectory }?.forEach { locDir ->
            val srcMessages = File(locDir, "LC_MESSAGES")
            if (!srcMessages.isDirectory) return@forEach
            val dstMessages = File(localeRoot, "${locDir.name}/LC_MESSAGES").apply { mkdirs() }
            srcMessages.listFiles()?.filter { it.isFile && it.name.endsWith(".mo") }?.forEach { mo ->
                val target = File(dstMessages, mo.name)
                if (!target.exists() && !isSymlink(target)) {
                    val rel = dstMessages.toPath().relativize(mo.toPath()).toString()
                    if (runCatching { Os.symlink(rel, target.path); true }.getOrDefault(false)) {
                        linked++
                    }
                }
            }
        }
        return linked
    }

    /**
     * Full sync flow:
     *  1. Writes `/etc/default/locale`, `/etc/default/keyboard`, `/etc/timezone`, `/etc/localtime`,
     *     and ensures `/etc/dpkg/dpkg.cfg.d/excludes` does not strip `.mo` translations.
     *  2. Ensures `language-selector-common` is installed and installs all packages reported by
     *     Ubuntu's language support selector via APT (elevated via [RootSpawner]).
     *  3. Generates unpacked POSIX UTF-8 locale directories (`locale-gen --no-archive`) so BOTH
     *     Native Userland (`LOCPATH`) and PRoot load the locale cleanly, links langpack `.mo`
     *     catalogs into `/usr/share/locale`, and reconfigures `tzdata`.
     *  4. Records synced state and actual installed package names in [DroidLinuxPrefs].
     *
     * Must be invoked on a background thread. Streams real-time command output to [onLogLine].
     */
    fun syncAndInstall(
        context: Context,
        rootDir: File,
        config: LinuxLocaleConfig = resolveHostConfig(context),
        onStatus: (String) -> Unit = {},
        onLogLine: (String) -> Unit = {},
    ): EnvironmentSyncResult {
        onStatus("Applying locale (${config.posixLocale}), keyboard (${config.xkbLayout}), and timezone (${config.timezoneId})…")
        onLogLine("==> Applying offline locale (${config.posixLocale}), keyboard (${config.xkbLayout}), timezone (${config.timezoneId})")
        applyOfflineFiles(rootDir, config)

        if (!LinuxRuntime.isInstalled(context)) {
            return EnvironmentSyncResult(
                config = config,
                offlineFilesApplied = true,
                languagePackInstalled = false,
                tzdataConfigured = false,
                message = "Saved offline config; rootfs not extracted yet.",
            )
        }

        // Ensure Android-backed DNS services are active before running APT (critical for Native Userland).
        LinuxNetworkLinkComponent(context, rootDir).publishNow()

        // Install language packages via Ubuntu's language support tool (language-selector-common).
        var packOk = false
        var warning: String? = null
        var resolvedPackages: List<String> = DroidLinuxPrefs.installedLanguagePackages(context)
            .ifEmpty { config.languagePackPackages }
        val alreadySyncedSameTag = DroidLinuxPrefs.languagePackInstalledForTag(context) == config.bcp47Tag &&
            isDpkgPackageInstalled(rootDir, "language-selector-common") &&
            config.languagePackPackages.all { isDpkgPackageInstalled(rootDir, it) }

        if (alreadySyncedSameTag) {
            packOk = true
            onLogLine("==> Language packages already installed: ${resolvedPackages.joinToString(", ")}")
        } else {
            onStatus("Installing Ubuntu language packages for ${config.displayName}…")
            onLogLine("==> Resolving and installing Ubuntu language packages for ${config.displayName} (${config.bcp47Tag})")
            val installScript = buildLanguageInstallCommand(config)
            val aptRes = RootSpawner.runElevated(
                context = context,
                guestArgv = listOf("/bin/bash", "-c", installScript),
                timeoutSeconds = 300L,
                onOutputLine = { line ->
                    if (!line.startsWith("DL_LANG_PKGS:")) {
                        onLogLine(line)
                    } else {
                        val pkgs = line.removePrefix("DL_LANG_PKGS:").trim()
                        if (pkgs.isNotEmpty()) {
                            onLogLine("==> Selected packages: $pkgs")
                            onStatus("Installing language packages: $pkgs…")
                        }
                    }
                },
            )
            if (aptRes.exitCode == 0) {
                packOk = true
                resolvedPackages = parseResolvedLanguagePackages(aptRes.stdout, config.languagePackPackages)
                // Relink symlinks & refresh RUNPATHs for newly installed packages.
                NativeGuest.prepare(rootDir)
            } else {
                Log.w(TAG, "Language pack install failed (exit=${aptRes.exitCode}): ${aptRes.stderr}")
                onLogLine("!! Language package install exited with code ${aptRes.exitCode}")
                warning = "Could not install language packages for ${config.displayName} (offline or APT error). Local config applied; will retry when online."
            }
        }

        // Link Ubuntu language-pack .mo catalogs into /usr/share/locale/ for Native Userland gettext.
        val linkedMo = linkLangpackCatalogs(rootDir)
        if (linkedMo > 0) {
            onLogLine("==> Linked $linkedMo translation catalogs into /usr/share/locale")
        }

        // Generate unpacked POSIX UTF-8 locale directories (--no-archive) directly via
        // localedef + locale-gen so BOTH Native Userland (LOCPATH) and PRoot load every
        // LC_* category cleanly, and reconfigure tzdata.
        onStatus("Generating locale ${config.posixLocale} and configuring tzdata (${config.timezoneId})…")
        onLogLine("==> Generating unpacked UTF-8 locales (--no-archive) and reconfiguring tzdata (${config.timezoneId})")
        val localeBase = config.posixLocale.substringBefore('.')
        val configureScript = buildString {
            append("export DEBIAN_FRONTEND=noninteractive; ")
            append("rm -f /usr/lib/locale/locale-archive; ")
            append("(localedef --no-archive -i ").append(localeBase)
            append(" -f UTF-8 ").append(config.posixLocale)
            append(" || locale-gen --no-archive ").append(config.posixLocale).append(") && ")
            append("(localedef --no-archive -i en_US -f UTF-8 en_US.UTF-8 || true) && ")
            append("locale-gen --no-archive && ")
            append("update-locale LANG=").append(config.posixLocale)
            append(" LANGUAGE=").append(config.languageEnv).append(" && ")
            append("ln -snf /usr/share/zoneinfo/").append(config.timezoneId).append(" /etc/localtime && ")
            append("dpkg-reconfigure -f noninteractive tzdata")
        }
        val cfgRes = RootSpawner.runElevated(
            context = context,
            guestArgv = listOf("/bin/bash", "-c", configureScript),
            timeoutSeconds = 120L,
            onOutputLine = onLogLine,
        )
        val tzOk = cfgRes.exitCode == 0
        if (!tzOk) {
            onLogLine("!! Locale / tzdata configuration exited with code ${cfgRes.exitCode}")
        }

        DroidLinuxPrefs.saveSyncedEnvironment(
            context = context,
            localeTag = config.bcp47Tag,
            keyboardSpec = "${config.xkbLayout}:${config.xkbVariant}",
            timezoneId = config.timezoneId,
            languagePackInstalled = packOk,
            installedPackages = if (packOk) resolvedPackages else emptyList(),
        )

        val summary = if (packOk) {
            "Synced ${config.posixLocale}, keyboard '${config.xkbLayout}', and timezone ${config.timezoneId}."
        } else {
            "Configured locale '${config.posixLocale}', keyboard '${config.xkbLayout}', and timezone ${config.timezoneId} (language packages pending network)."
        }
        onLogLine("==> Done: $summary")

        return EnvironmentSyncResult(
            config = config,
            offlineFilesApplied = true,
            languagePackInstalled = packOk,
            tzdataConfigured = tzOk,
            installedPackages = if (packOk) resolvedPackages else emptyList(),
            message = summary,
            warning = warning,
        )
    }

    /**
     * Checks `<rootfs>/var/lib/dpkg/status` for an installed package cleanly without spawning dpkg.
     */
    internal fun isDpkgPackageInstalled(rootDir: File, packageName: String): Boolean {
        val statusFile = File(rootDir, "var/lib/dpkg/status")
        if (!statusFile.isFile) return false
        var inTarget = false
        var installed = false
        statusFile.forEachLine(Charsets.UTF_8) { line ->
            when {
                line.startsWith("Package: ") -> inTarget = (line.removePrefix("Package: ").trim() == packageName)
                inTarget && line == "Status: install ok installed" -> installed = true
                line.isEmpty() -> inTarget = false
            }
        }
        return installed
    }

    private fun ensureLocaleGenEntries(localeGenFile: File, locales: List<String>) {
        val lines = if (localeGenFile.isFile) {
            localeGenFile.readLines(Charsets.UTF_8).toMutableList()
        } else {
            mutableListOf()
        }

        for (loc in locales.distinct()) {
            val targetEntry = "$loc UTF-8"
            val commentedIdx = lines.indexOfFirst { it.trim().removePrefix("#").trim() == targetEntry }
            if (commentedIdx >= 0) {
                lines[commentedIdx] = targetEntry
            } else if (lines.none { it.trim() == targetEntry }) {
                lines.add(targetEntry)
            }
        }
        localeGenFile.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { Os.lstat(file.path).st_mode and 0xf000 == 0xa000 }.getOrDefault(false)
}
