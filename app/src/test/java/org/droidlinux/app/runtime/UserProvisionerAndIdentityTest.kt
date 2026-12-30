/*
 * DroidLinux - Unit tests for SHA-512 crypt, real user provisioning, and identity lookup.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UserProvisionerAndIdentityTest {

    @Test
    fun sha512CryptMatchesOfficialGlibcReferenceVectors() {
        // Official Ulrich Drepper / glibc SHA-512 crypt test vector 1 (default 5000 rounds)
        val expected1 =
            "\$6\$saltstring\$svn8UoSVapNtMuq1ukKS4tPQd8iKwSMHWjl/O817G3uBnIFNjnQJuesI68u4OTLiBFdcbYEdFCoEOfaS35inz1"
        val actual1 = Sha512Crypt.hash("Hello world!".toCharArray(), salt = "saltstring", rounds = 5000)
        assertEquals(expected1, actual1)
        assertTrue(Sha512Crypt.verify("Hello world!".toCharArray(), expected1))
        assertFalse(Sha512Crypt.verify("Wrong password".toCharArray(), expected1))

        // Official glibc SHA-512 crypt test vector 2 (custom rounds=10000)
        val expected2 =
            "\$6\$rounds=10000\$saltstringsaltst\$OW1/O6BYHV6BcXZu8QVeXbDWra3Oeqh0sbHbbMCVNSnCM/UrjmM0Dp8vOuZeHBy/YTBmSK6H9qs/y3RnOaw5v."
        val actual2 = Sha512Crypt.hash("Hello world!".toCharArray(), salt = "saltstringsaltst", rounds = 10000)
        assertEquals(expected2, actual2)
        assertTrue(Sha512Crypt.verify("Hello world!".toCharArray(), expected2))
    }

    @Test
    fun validatesPosixAndReservedUsernames() {
        assertTrue(UserProvisioner.validateUsername("alice") is UsernameValidationResult.Valid)
        assertTrue(UserProvisioner.validateUsername("dev_user-1") is UsernameValidationResult.Valid)

        assertTrue(UserProvisioner.validateUsername("") is UsernameValidationResult.Invalid)
        assertTrue(UserProvisioner.validateUsername("Alice") is UsernameValidationResult.Invalid)
        assertTrue(UserProvisioner.validateUsername("1user") is UsernameValidationResult.Invalid)
        assertTrue(UserProvisioner.validateUsername("root") is UsernameValidationResult.Invalid)
        assertTrue(UserProvisioner.validateUsername("_apt") is UsernameValidationResult.Invalid)
        assertTrue(UserProvisioner.validateUsername("nobody") is UsernameValidationResult.Invalid)
        assertTrue(UserProvisioner.validateUsername("a".repeat(33)) is UsernameValidationResult.Invalid)
    }

    @Test
    fun provisionsRealUserGroupsShadowAndResolvesIdentity() {
        val root = Files.createTempDirectory("droidlinux-user-test").toFile()
        try {
            val skel = File(root, "etc/skel").apply { mkdirs() }
            File(skel, ".bashrc").writeText("# default bashrc\n")

            val passwordChars = "S3cur3!Pass".toCharArray()
            val provisioned = UserProvisioner.provisionUser(
                root = root,
                fullName = "Ada: Lovelace\n",
                username = "ada",
                password = passwordChars,
                requireSudoPassword = true,
                uid = 10240,
                gid = 10240,
            )

            // Password CharArray must be zeroized after provisioning
            assertTrue(passwordChars.all { it == '\u0000' })
            assertEquals("ada", provisioned.username)
            assertEquals("Ada Lovelace", provisioned.fullName)
            assertEquals("/home/ada", provisioned.homeDir)

            // Verify home directory & skel populated
            assertTrue(File(root, "home/ada/.bashrc").isFile)
            assertTrue(File(root, "home/ada/Desktop").isDirectory)
            assertTrue(File(root, "home/ada/Documents").isDirectory)
            assertTrue(File(root, "home/ada/Downloads").isDirectory)

            // Verify /etc/shadow stores hashed password (never plaintext)
            val shadowText = File(root, "etc/shadow").readText()
            assertFalse(shadowText.contains("S3cur3!Pass"))
            val lookupFromConf = GuestIdentityLookup(root)
            val shadowHash = lookupFromConf.lookupShadowHash("ada")
            assertNotNull(shadowHash)
            assertTrue(shadowHash!!.startsWith("\$6\$"))
            assertTrue(Sha512Crypt.verify("S3cur3!Pass".toCharArray(), shadowHash))

            // Verify identity lookup from /etc/droidlinux/user.conf + /etc/passwd + /etc/group
            val resolved = lookupFromConf.resolveConfiguredUser(appUid = 10240, appGid = 10240)
            assertEquals("ada", resolved.username)
            assertEquals("Ada Lovelace", resolved.fullName)
            assertEquals("/home/ada", resolved.homeDir)
            assertEquals("/bin/bash", resolved.shell)

            // Verify every standard Linux desktop & hardware group is assigned
            assertTrue(resolved.groups.containsAll(UserProvisioner.STANDARD_GROUPS))
            val gids = lookupFromConf.collectUserGroupGids("ada", primaryGid = 10240)
            assertEquals(10240, gids.first())
            // Primary GID + 11 standard groups = 12 distinct GIDs
            assertEquals(1 + UserProvisioner.STANDARD_GROUPS.size, gids.size)

            // Verify DL_USER/DL_HOME env overrides take precedence over user.conf
            val envLookup = GuestIdentityLookup(
                root = root,
                env = mapOf("DL_USER" to "ada", "DL_HOME" to "/home/ada", "DL_GECOS" to "Env Override"),
            )
            val fromEnv = envLookup.resolveConfiguredUser(appUid = 10240, appGid = 10240)
            assertEquals("Env Override", fromEnv.fullName)
            assertEquals("/home/ada", fromEnv.homeDir)
        } finally {
            root.deleteRecursively()
        }
    }
}
