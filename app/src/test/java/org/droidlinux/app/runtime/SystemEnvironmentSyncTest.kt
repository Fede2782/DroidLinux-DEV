// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SystemEnvironmentSyncTest {
    @Test
    fun mapsBcp47LocalesToUbuntuPosixLanguagePacksAndXkb() {
        val italian = SystemEnvironmentSync.mapToLinuxConfig(
            bcp47LocaleTag = "it",
            keyboardLocaleTag = "it-IT",
            timezoneId = "Europe/Rome",
            isPerAppOverride = true,
        )
        assertEquals("it_IT.UTF-8", italian.posixLocale)
        assertEquals("it_IT:it:en_US:en", italian.languageEnv)
        assertEquals("it", italian.checkLanguageSupportCode)
        assertEquals(listOf("language-pack-it", "language-pack-en"), italian.languagePackPackages)
        val installCmd = SystemEnvironmentSync.buildLanguageInstallCommand(italian)
        assertTrue(installCmd.contains("language-selector-common"))
        assertTrue(installCmd.contains("check-language-support -l it"))
        assertEquals("it", italian.xkbLayout)
        assertEquals("", italian.xkbVariant)
        assertEquals("Europe/Rome", italian.timezoneId)
        assertTrue(italian.isPerAppOverride)

        val zhHant = SystemEnvironmentSync.mapToLinuxConfig(
            bcp47LocaleTag = "zh-Hant",
            keyboardLocaleTag = "en-US",
            timezoneId = "Asia/Taipei",
        )
        assertEquals("zh_TW.UTF-8", zhHant.posixLocale)
        assertEquals(listOf("language-pack-zh-hant", "language-pack-en"), zhHant.languagePackPackages)
        assertEquals("us", zhHant.xkbLayout)

        val zhHans = SystemEnvironmentSync.mapToLinuxConfig("zh-Hans")
        assertEquals("zh_CN.UTF-8", zhHans.posixLocale)
        assertEquals(listOf("language-pack-zh-hans", "language-pack-en"), zhHans.languagePackPackages)

        val swissFrench = SystemEnvironmentSync.mapToLinuxConfig("fr-CH")
        assertEquals("fr_CH.UTF-8", swissFrench.posixLocale)
        assertEquals("ch", swissFrench.xkbLayout)
        assertEquals("fr", swissFrench.xkbVariant)

        val brazil = SystemEnvironmentSync.mapToLinuxConfig("pt-BR")
        assertEquals("pt_BR.UTF-8", brazil.posixLocale)
        assertEquals("br", brazil.xkbLayout)
        assertEquals(listOf("language-pack-pt", "language-pack-en"), brazil.languagePackPackages)
    }

    @Test
    fun sanitizesTimezoneIdsSafely() {
        assertEquals("Asia/Kolkata", SystemEnvironmentSync.sanitizeTimezoneId("Asia/Kolkata"))
        assertEquals("America/Argentina/Buenos_Aires", SystemEnvironmentSync.sanitizeTimezoneId("America/Argentina/Buenos_Aires"))
        assertEquals("UTC", SystemEnvironmentSync.sanitizeTimezoneId("../../etc/passwd"))
        assertEquals("UTC", SystemEnvironmentSync.sanitizeTimezoneId("Europe/Rome; rm -rf /"))
        assertEquals("UTC", SystemEnvironmentSync.sanitizeTimezoneId(""))
    }

    @Test
    fun guardsCheckLanguageSupportCodeAgainstShellInjection() {
        val injected = SystemEnvironmentSync.mapToLinuxConfig("it").copy(
            checkLanguageSupportCode = "it; rm -rf /",
            languagePackPackages = listOf("language-pack-it", "bad;pkg"),
        )
        val cmd = SystemEnvironmentSync.buildLanguageInstallCommand(injected)
        assertTrue(cmd.contains("check-language-support -l en "))
        assertFalse(cmd.contains("rm -rf"))
        assertFalse(cmd.contains("bad;pkg"))

        val parsed = SystemEnvironmentSync.parseResolvedLanguagePackages(
            stdout = "Reading package lists...\nDL_LANG_PKGS:language-pack-fr language-pack-fr-base hunspell-fr\nSetting up...",
            fallback = listOf("language-pack-fr"),
        )
        assertEquals(listOf("language-pack-fr", "language-pack-fr-base", "hunspell-fr"), parsed)
    }

    @Test
    fun removesDpkgLocaleAndManExcludesOnOfflineSync() {
        val root = Files.createTempDirectory("dl-dpkg-excl").toFile()
        try {
            val excludes = File(root, "etc/dpkg/dpkg.cfg.d/excludes").apply { parentFile?.mkdirs() }
            excludes.writeText(
                "# Drop all translations\npath-exclude=/usr/share/locale/*/LC_MESSAGES/*.mo\npath-exclude=/usr/share/man/*\npath-exclude=/usr/share/doc/*\n",
            )
            SystemEnvironmentSync.applyOfflineFiles(root, SystemEnvironmentSync.mapToLinuxConfig("fr-FR"))
            val updated = excludes.readText()
            assertFalse(updated.contains("path-exclude=/usr/share/locale/"))
            assertFalse(updated.contains("path-exclude=/usr/share/man/"))
            assertTrue(updated.contains("path-exclude=/usr/share/doc/*"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun appliesOfflineLocaleKeyboardAndTimezoneFilesCleanly() {
        val root = Files.createTempDirectory("dl-locale-test").toFile()
        try {
            File(root, "etc").mkdirs()
            File(root, "etc/locale.gen").writeText("# it_IT.UTF-8 UTF-8\n# en_US.UTF-8 UTF-8\n")

            val cfg = SystemEnvironmentSync.mapToLinuxConfig(
                bcp47LocaleTag = "it-IT",
                keyboardLocaleTag = "it-IT",
                timezoneId = "Europe/Rome",
            )
            SystemEnvironmentSync.applyOfflineFiles(root, cfg)

            val localeFile = File(root, "etc/default/locale").readText()
            assertTrue(localeFile.contains("LANG=it_IT.UTF-8"))
            assertTrue(localeFile.contains("LANGUAGE=it_IT:it:en_US:en"))

            val localeGen = File(root, "etc/locale.gen").readText()
            assertTrue(localeGen.lines().any { it == "it_IT.UTF-8 UTF-8" })
            assertTrue(localeGen.lines().any { it == "en_US.UTF-8 UTF-8" })

            val keyboardFile = File(root, "etc/default/keyboard").readText()
            assertTrue(keyboardFile.contains("""XKBMODEL="pc105""""))
            assertTrue(keyboardFile.contains("""XKBLAYOUT="it""""))
            assertTrue(keyboardFile.contains("""XKBVARIANT="""""))

            assertEquals("Europe/Rome\n", File(root, "etc/timezone").readText())

            val syncConf = File(root, "etc/droidlinux/locale-sync.conf").readText()
            assertTrue(syncConf.contains("TZ=Europe/Rome"))
            assertTrue(syncConf.contains("XKBLAYOUT=it"))

            // Verify dpkg status helper
            val dpkgStatus = File(root, "var/lib/dpkg/status").apply { parentFile?.mkdirs() }
            dpkgStatus.writeText(
                """
                Package: language-pack-it
                Status: install ok installed

                Package: language-pack-de
                Status: deinstall ok config-files
                """.trimIndent() + "\n",
            )
            assertTrue(SystemEnvironmentSync.isDpkgPackageInstalled(root, "language-pack-it"))
            assertFalse(SystemEnvironmentSync.isDpkgPackageInstalled(root, "language-pack-de"))
            assertFalse(SystemEnvironmentSync.isDpkgPackageInstalled(root, "language-pack-fr"))
        } finally {
            root.deleteRecursively()
        }
    }
}
