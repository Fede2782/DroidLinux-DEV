/*
 * DroidLinux - Unit tests for sudo password vs passwordless policy and timestamp caching.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SudoPolicyTest {

    @Test
    fun enforcesPasswordVerificationTimestampCachingAndPolicyToggle() {
        val root = Files.createTempDirectory("droidlinux-sudo-test").toFile()
        try {
            UserProvisioner.provisionUser(
                root = root,
                fullName = "Linus",
                username = "linus",
                password = "correct-horse".toCharArray(),
                requireSudoPassword = true,
            )

            assertTrue(UserProvisioner.isSudoPasswordRequired(root))
            assertTrue(File(root, "etc/sudoers.d/10-droidlinux").readText().contains("%sudo ALL=(ALL:ALL) ALL"))
            assertTrue(File(root, "etc/polkit-1/rules.d/50-droidlinux.rules").readText().contains("AUTH_SELF_KEEP"))

            var now = 1_000_000L
            val auth = SudoAuthenticator(root, stampTtlMillis = 300_000L, clockMillis = { now })

            // 1. Non-interactive (-n) without cached stamp must be denied
            assertEquals(
                SudoAuthenticator.Outcome.DENIED_PASSWORD_REQUIRED_NONINTERACTIVE,
                auth.authorize("linus", "pts0", nonInteractive = true)
            )

            // 2. Wrong password (3 attempts) must fail
            var wrongCount = 0
            assertEquals(
                SudoAuthenticator.Outcome.DENIED_INVALID_PASSWORD,
                auth.authorize("linus", "pts0") {
                    wrongCount++
                    "wrong-$wrongCount".toCharArray()
                }
            )
            assertEquals(3, wrongCount)

            // 3. Correct password authorizes and caches timestamp
            assertEquals(
                SudoAuthenticator.Outcome.AUTHORIZED_PASSWORD,
                auth.authorize("linus", "pts0") { "correct-horse".toCharArray() }
            )

            // 4. Re-invoking within 5-minute TTL succeeds via timestamp cache without prompting
            now += 60_000L
            assertEquals(
                SudoAuthenticator.Outcome.AUTHORIZED_CACHED_TIMESTAMP,
                auth.authorize("linus", "pts0", nonInteractive = true)
            )

            // 5. Resetting timestamp (sudo -k) requires password again
            auth.resetTimestamp("linus", "pts0")
            assertEquals(
                SudoAuthenticator.Outcome.DENIED_PASSWORD_REQUIRED_NONINTERACTIVE,
                auth.authorize("linus", "pts0", nonInteractive = true)
            )

            // 6. Password change updates /etc/shadow cleanly
            UserProvisioner.updatePassword(root, "linus", "battery-staple".toCharArray())
            assertEquals(
                SudoAuthenticator.Outcome.DENIED_INVALID_PASSWORD,
                auth.authorize("linus", "pts0") { "correct-horse".toCharArray() }
            )
            assertEquals(
                SudoAuthenticator.Outcome.AUTHORIZED_PASSWORD,
                auth.authorize("linus", "pts0") { "battery-staple".toCharArray() }
            )

            // 7. After TTL expires (> 300s), timestamp is no longer valid
            now += 301_000L
            assertEquals(
                SudoAuthenticator.Outcome.DENIED_PASSWORD_REQUIRED_NONINTERACTIVE,
                auth.authorize("linus", "pts0", nonInteractive = true)
            )

            // 8. Toggling "Require password for sudo" OFF enables passwordless elevation immediately
            UserProvisioner.updateSudoPolicy(root, requireSudoPassword = false)
            assertFalse(UserProvisioner.isSudoPasswordRequired(root))
            assertTrue(File(root, "etc/sudoers.d/10-droidlinux").readText().contains("NOPASSWD: ALL"))
            assertTrue(File(root, "etc/polkit-1/rules.d/50-droidlinux.rules").readText().contains("polkit.Result.YES"))
            assertEquals(
                SudoAuthenticator.Outcome.AUTHORIZED_PASSWORDLESS,
                auth.authorize("linus", "pts0", nonInteractive = true)
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
