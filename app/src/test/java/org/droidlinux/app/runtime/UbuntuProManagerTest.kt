// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UbuntuProManagerTest {
    @Test
    fun generatesAttachConfigEnablingExclusivelyEsmInfraAndEsmApps() {
        val yaml = UbuntuProManager.buildAttachConfigYaml("  C1234567890abcdef  ")
        val expected = """
            token: C1234567890abcdef
            enable_services:
              - esm-infra
              - esm-apps
        """.trimIndent() + "\n"
        assertEquals(expected, yaml)
        assertFalse(yaml.contains("livepatch"))
        assertFalse(yaml.contains("fips"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedTokenWithWhitespace() {
        UbuntuProManager.buildAttachConfigYaml("bad token with spaces")
    }

    @Test
    fun parsesProStatusJsonAccurately() {
        val sampleJson = """
            {
              "attached": true,
              "expires": "2036-04-30T00:00:00+00:00",
              "account": {"name": "personal@example.com"},
              "services": [
                {"name": "esm-apps", "status": "enabled"},
                {"name": "esm-infra", "status": "enabled"},
                {"name": "livepatch", "status": "n/a"}
              ]
            }
        """.trimIndent()

        val status = UbuntuProManager.parseStatusJson(sampleJson)
        assertNull(status.errorMessage)
        assertTrue(status.attached)
        assertTrue(status.esmInfraEnabled)
        assertTrue(status.esmAppsEnabled)
        assertTrue(status.isFullyEnabled)
        assertEquals("2036-04-30T00:00:00+00:00", status.expiresAt)
        assertEquals("Apr 30, 2036", UbuntuProManager.formatExpiryForDisplay(status.expiresAt, java.util.Locale.US))
        assertEquals("personal@example.com", status.accountName)
    }

    @Test
    fun omitsCanonicalPerpetual9999ExpirySentinel() {
        val personalJson = """
            {
              "attached": true,
              "expires": "9999-12-31T00:00:00+00:00",
              "account": {"name": "personal@example.com"},
              "services": [
                {"name": "esm-apps", "status": "enabled"},
                {"name": "esm-infra", "status": "enabled"}
              ]
            }
        """.trimIndent()

        val status = UbuntuProManager.parseStatusJson(personalJson)
        assertTrue(status.isFullyEnabled)
        assertNull(status.expiresAt)
        assertNull(status.formattedExpiresAt)
        // Cached pre-fix sentinel values must also format to null.
        assertNull(UbuntuProStatus(attached = true, expiresAt = "9999-12-31T00:00:00+00:00").formattedExpiresAt)
        assertNull(UbuntuProManager.formatExpiryForDisplay("n/a"))
    }

    @Test
    fun redactsTokensAndShadowHashesFromLogs() {
        val dirty = "token: C12345SECRET\npro attach C99999SECRET --no-auto-enable\nalex:\$6\$salt\$abcdef123456:19000"
        val clean = UbuntuProManager.redactSecrets(dirty)
        assertFalse(clean.contains("C12345SECRET"))
        assertFalse(clean.contains("C99999SECRET"))
        assertFalse(clean.contains("abcdef123456"))
        assertNotNull(clean)
    }

    @Test
    fun ensuresPersistent32HexMachineIdForUbuntuPro() {
        val root = Files.createTempDirectory("dl-machine-id").toFile()
        try {
            LinuxRuntime.ensureMachineId(root)
            val etcId = File(root, "etc/machine-id").readText().trim()
            val dbusId = File(root, "var/lib/dbus/machine-id").readText().trim()
            assertTrue(etcId.matches(Regex("^[0-9a-f]{32}$")))
            assertEquals(etcId, dbusId)

            // Idempotent: second call preserves existing machine-id.
            LinuxRuntime.ensureMachineId(root)
            assertEquals(etcId, File(root, "etc/machine-id").readText().trim())
        } finally {
            root.deleteRecursively()
        }
    }
}
