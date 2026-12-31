// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class UserProvisionerTest {
    @Test
    fun validatesLinuxUsernamesAndRejectsReservedAccounts() {
        assertNull(UserProvisioner.validateUsername("alice"))
        assertNull(UserProvisioner.validateUsername("fede_2782-dev"))
        assertNotNull(UserProvisioner.validateUsername(""))
        assertNotNull(UserProvisioner.validateUsername("Root"))
        assertNotNull(UserProvisioner.validateUsername("root"))
        assertNotNull(UserProvisioner.validateUsername("www-data"))
        assertNotNull(UserProvisioner.validateUsername("systemd-journal"))
        assertNotNull(UserProvisioner.validateUsername("1starts-with-digit"))
        assertNotNull(UserProvisioner.validateUsername("has space"))
    }

    @Test
    fun derivesLowercaseUsernameFromFirstWordOfFullName() {
        assertEquals("marco", UserProvisioner.deriveUsernameFromFullName("Marco Rossi"))
        assertEquals("elena-marie", UserProvisioner.deriveUsernameFromFullName("  Éléna-Marie Dupont  "))
        assertEquals("fede", UserProvisioner.deriveUsernameFromFullName("Fede"))
        assertEquals("", UserProvisioner.deriveUsernameFromFullName("Root Admin"))
        assertEquals("", UserProvisioner.deriveUsernameFromFullName("   "))
    }

    @Test
    fun sanitizesGecosFullName() {
        assertEquals("Alex Rivera", UserProvisioner.sanitizeFullName("Alex Rivera:\n"))
        assertEquals("AlexRivera", UserProvisioner.sanitizeFullName("Alex:Rivera\r\n"))
        assertEquals("DroidLinux User", UserProvisioner.sanitizeFullName(":::\n"))
    }

    @Test
    fun sha512CryptMatchesOfficialUlrichDrepperTestVector() {
        // Official reference test vector from Ulrich Drepper's SHA-crypt specification (2008):
        // key="Hello world!", salt="saltstring", rounds=5000
        val expected = "\$6\$saltstring\$svn8UoSVapNtMuq1ukKS4tPQd8iKwSMHWjl/O817G3uBnIFNjnQJuesI68u4OTLiBFdcbYEdFCoEOfaS35inz1"
        val actual = UserProvisioner.sha512Crypt("Hello world!".toByteArray(Charsets.UTF_8), "saltstring")
        assertEquals(expected, actual)
    }

    @Test
    fun provisionsPasswdShadowGroupsSudoPolicyAndHomeDirectory() {
        val tempRoot = Files.createTempDirectory("dl-user-test").toFile()
        try {
            val pw = "secret123".toCharArray()
            UserProvisioner.provisionUser(
                rootDir = tempRoot,
                fullNameRaw = "Alex Rivera",
                username = "alex",
                passwordChars = pw,
                sudoRequirePassword = true,
            )

            // Password array must be zeroized in place.
            assertTrue(pw.all { it == '\u0000' })

            val passwdText = File(tempRoot, "etc/passwd").readText()
            assertTrue(passwdText.contains("alex:x:1000:1000:Alex Rivera,,,:/home/alex:/bin/bash"))

            val shadowText = File(tempRoot, "etc/shadow").readText()
            assertTrue(shadowText.contains("alex:\$6\$"))

            val groupText = File(tempRoot, "etc/group").readText()
            for (grp in UserProvisioner.REQUIRED_GROUPS) {
                assertTrue("Expected user in group $grp", groupText.lines().any { it.startsWith("$grp:") && it.endsWith(":alex") })
            }

            val userConf = File(tempRoot, "etc/droidlinux/user.conf").readText()
            assertTrue(userConf.contains("username=alex"))
            assertTrue(userConf.contains("home=/home/alex"))

            val policy1 = File(tempRoot, "etc/droidlinux/sudo-policy").readText()
            assertTrue(policy1.contains("require_password=1"))
            val sudoersFile = File(tempRoot, "etc/sudoers.d/10-droidlinux")
            assertTrue(sudoersFile.readText().contains("alex ALL=(ALL:ALL) ALL"))
            // Simulate Android's 0440 read-only mode on 10-droidlinux to verify atomic replacement never throws EACCES.
            assertTrue(sudoersFile.setReadOnly())

            // Toggle sudo to passwordless and verify live policy update.
            UserProvisioner.updateSudoPolicy(tempRoot, "alex", requirePassword = false)
            val policy0 = File(tempRoot, "etc/droidlinux/sudo-policy").readText()
            assertTrue(policy0.contains("require_password=0"))
            assertTrue(sudoersFile.readText().contains("NOPASSWD: ALL"))

            val bashrcFile = File(tempRoot, "home/alex/.bashrc")
            assertTrue(bashrcFile.isFile)
            val bashrcText = bashrcFile.readText()
            assertTrue(bashrcText.contains("/etc/bash.bashrc"))
            assertTrue(bashrcText.contains("bash_completion"))
            assertTrue(File(tempRoot, "home/alex/.profile").isFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
