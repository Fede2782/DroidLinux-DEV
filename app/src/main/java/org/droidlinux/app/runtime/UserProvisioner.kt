/*
 * DroidLinux - Real non-root Linux user provisioning, identity lookup, and sudo policy.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Arrays

data class GuestUserIdentity(
    val username: String,
    val fullName: String,
    val homeDir: String,
    val shell: String = "/bin/bash",
    val uid: Int = 1000,
    val gid: Int = 1000,
    val groups: List<String> = UserProvisioner.STANDARD_GROUPS,
)

data class PasswdRecord(
    val name: String,
    val passwordField: String,
    val uid: Int,
    val gid: Int,
    val gecos: String,
    val homeDir: String,
    val shell: String,
)

data class GroupRecord(
    val name: String,
    val passwordField: String,
    val gid: Int,
    val members: List<String>,
)

sealed class UsernameValidationResult {
    data object Valid : UsernameValidationResult()
    data class Invalid(val reason: String) : UsernameValidationResult()
}

object UserProvisioner {
    val USERNAME_REGEX = Regex("^[a-z_][a-z0-9_-]{0,31}$")

    val RESERVED_USERNAMES = setOf(
        "root", "daemon", "bin", "sys", "sync", "games", "man", "lp", "mail", "news",
        "uucp", "proxy", "www-data", "backup", "list", "irc", "_apt", "nobody", "nogroup",
        "systemd-network", "systemd-resolve", "messagebus", "sshd", "_ssh", "polkitd", "rtkit",
    )

    /** Standard Linux desktop & hardware groups assigned to the configured DroidLinux user. */
    val STANDARD_GROUPS: List<String> = listOf(
        "sudo", "adm", "audio", "video", "plugdev", "netdev",
        "input", "render", "users", "cdrom", "dip",
    )

    private val DEFAULT_GROUP_GIDS: Map<String, Int> = mapOf(
        "adm" to 4,
        "cdrom" to 24,
        "sudo" to 27,
        "audio" to 29,
        "dip" to 30,
        "video" to 44,
        "plugdev" to 46,
        "users" to 100,
        "input" to 104,
        "render" to 105,
        "netdev" to 110,
    )

    private val HOME_SUBDIRS = listOf("Desktop", "Documents", "Downloads", "Pictures", "Videos")

    fun validateUsername(username: String): UsernameValidationResult {
        if (username.isEmpty()) return UsernameValidationResult.Invalid("Username cannot be empty")
        if (username.length > 32) return UsernameValidationResult.Invalid("Username must be 32 characters or fewer")
        if (!USERNAME_REGEX.matches(username)) {
            return UsernameValidationResult.Invalid(
                "Username must start with a lowercase letter or '_' and contain only a-z, 0-9, '_', '-'"
            )
        }
        if (username in RESERVED_USERNAMES) {
            return UsernameValidationResult.Invalid("'$username' is a reserved Linux system account")
        }
        return UsernameValidationResult.Valid
    }

    fun sanitizeGecos(fullName: String): String =
        fullName.replace(":", "").replace("\r", "").replace("\n", "").trim()

    /**
     * Provisions the configured non-root user into [root]:
     * - Updates /etc/passwd, /etc/group, and /etc/shadow (SHA-512 crypt, mode 0640)
     * - Adds user to all [STANDARD_GROUPS]
     * - Writes /etc/droidlinux/user.conf, /etc/droidlinux/sudo-policy, /etc/sudoers.d/10-droidlinux,
     *   and /etc/polkit-1/rules.d/50-droidlinux.rules
     * - Creates /home/<username> populated from /etc/skel and standard XDG folders
     *
     * Note: [password] is zeroized in memory immediately after hashing.
     */
    fun provisionUser(
        root: File,
        fullName: String,
        username: String,
        password: CharArray,
        requireSudoPassword: Boolean,
        uid: Int = 1000,
        gid: Int = uid,
        shell: String = "/bin/bash",
    ): GuestUserIdentity {
        val validation = validateUsername(username)
        require(validation is UsernameValidationResult.Valid) {
            (validation as UsernameValidationResult.Invalid).reason
        }
        require(password.isNotEmpty()) { "Password cannot be empty" }

        val gecos = sanitizeGecos(fullName).ifEmpty { username }
        val homeDir = "/home/$username"
        val shadowHash = try {
            Sha512Crypt.hash(password)
        } finally {
            Arrays.fill(password, '\u0000')
        }

        val etc = File(root, "etc").apply { mkdirs() }
        upsertPasswd(File(etc, "passwd"), PasswdRecord(username, "x", uid, gid, gecos, homeDir, shell))
        upsertGroups(File(etc, "group"), username, gid)
        upsertShadow(File(etc, "shadow"), username, shadowHash)

        // Write /etc/droidlinux/user.conf for libddnatv-hook.so identity.c
        val dlDir = File(etc, "droidlinux").apply { mkdirs() }
        File(dlDir, "user.conf").writeText(
            buildString {
                appendLine("USER=$username")
                appendLine("HOME=$homeDir")
                appendLine("GECOS=$gecos")
                appendLine("SHELL=$shell")
                appendLine("UID=$uid")
                appendLine("GID=$gid")
            }
        )

        updateSudoPolicy(root, requireSudoPassword)
        populateHomeDirectory(root, homeDir)

        return GuestUserIdentity(
            username = username,
            fullName = gecos,
            homeDir = homeDir,
            shell = shell,
            uid = uid,
            gid = gid,
            groups = STANDARD_GROUPS,
        )
    }

    /** Updates /etc/droidlinux/sudo-policy, /etc/sudoers.d/10-droidlinux, and Polkit rule immediately. */
    fun updateSudoPolicy(root: File, requireSudoPassword: Boolean) {
        val etc = File(root, "etc").apply { mkdirs() }
        val dlDir = File(etc, "droidlinux").apply { mkdirs() }
        File(dlDir, "sudo-policy").writeText("require_password=${if (requireSudoPassword) 1 else 0}\n")

        val sudoersDir = File(etc, "sudoers.d").apply { mkdirs() }
        val sudoersFile = File(sudoersDir, "10-droidlinux")
        val ruleLine = if (requireSudoPassword) {
            "%sudo ALL=(ALL:ALL) ALL\n"
        } else {
            "%sudo ALL=(ALL:ALL) NOPASSWD: ALL\n"
        }
        val tmpSudoers = File(sudoersDir, ".10-droidlinux.tmp")
        tmpSudoers.writeText("# Managed by DroidLinux\n$ruleLine")
        runCatching {
            Files.setPosixFilePermissions(tmpSudoers.toPath(), PosixFilePermissions.fromString("r--r-----"))
        }
        Files.move(
            tmpSudoers.toPath(),
            sudoersFile.toPath(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        )

        val polkitDir = File(etc, "polkit-1/rules.d").apply { mkdirs() }
        val polkitResult = if (requireSudoPassword) "polkit.Result.AUTH_SELF_KEEP" else "polkit.Result.YES"
        File(polkitDir, "50-droidlinux.rules").writeText(
            """
            /* Managed by DroidLinux */
            polkit.addRule(function(action, subject) {
                if (subject.isInGroup("sudo")) {
                    return $polkitResult;
                }
            });
            """.trimIndent() + "\n"
        )
    }

    /** Changes the Linux user's password in /etc/shadow without storing plaintext anywhere. */
    fun updatePassword(root: File, username: String, newPassword: CharArray) {
        require(newPassword.isNotEmpty()) { "New password cannot be empty" }
        val hash = try {
            Sha512Crypt.hash(newPassword)
        } finally {
            Arrays.fill(newPassword, '\u0000')
        }
        upsertShadow(File(root, "etc/shadow"), username, hash)
    }

    fun isSudoPasswordRequired(root: File): Boolean {
        val policy = File(root, "etc/droidlinux/sudo-policy")
        if (!policy.isFile) return true
        val value = policy.readLines()
            .map { it.trim() }
            .firstOrNull { it.startsWith("require_password=") }
            ?.substringAfter('=')
            ?.trim()
        return value != "0" && value != "false"
    }

    private fun upsertPasswd(file: File, record: PasswdRecord) {
        val existing = if (file.isFile) file.readLines().filter { it.isNotBlank() }.toMutableList() else mutableListOf(
            "root:x:0:0:root:/root:/bin/bash"
        )
        val formatted = "${record.name}:${record.passwordField}:${record.uid}:${record.gid}:${record.gecos}:${record.homeDir}:${record.shell}"
        val idx = existing.indexOfFirst { it.substringBefore(':') == record.name }
        if (idx >= 0) existing[idx] = formatted else existing.add(formatted)
        file.writeText(existing.joinToString("\n", postfix = "\n"))
    }

    private fun upsertGroups(file: File, username: String, primaryGid: Int) {
        val records = if (file.isFile) {
            file.readLines().filter { it.isNotBlank() }.mapNotNull { parseGroupLine(it) }.toMutableList()
        } else {
            mutableListOf(GroupRecord("root", "x", 0, emptyList()))
        }

        // Ensure primary group for <username>
        val primaryIdx = records.indexOfFirst { it.name == username }
        val primaryRecord = GroupRecord(username, "x", primaryGid, emptyList())
        if (primaryIdx >= 0) records[primaryIdx] = primaryRecord else records.add(primaryRecord)

        // Ensure membership in every standard desktop/hardware group
        for (groupName in STANDARD_GROUPS) {
            val idx = records.indexOfFirst { it.name == groupName }
            if (idx >= 0) {
                val cur = records[idx]
                if (username !in cur.members) {
                    records[idx] = cur.copy(members = cur.members + username)
                }
            } else {
                val gid = DEFAULT_GROUP_GIDS[groupName] ?: (200 + records.size)
                records.add(GroupRecord(groupName, "x", gid, listOf(username)))
            }
        }

        file.writeText(
            records.joinToString("\n", postfix = "\n") { rec ->
                "${rec.name}:${rec.passwordField}:${rec.gid}:${rec.members.joinToString(",")}"
            }
        )
    }

    private fun upsertShadow(file: File, username: String, shadowHash: String) {
        val existing = if (file.isFile) file.readLines().filter { it.isNotBlank() }.toMutableList() else mutableListOf(
            "root:*:20000:0:99999:7:::"
        )
        val daysSinceEpoch = System.currentTimeMillis() / 86_400_000L
        val formatted = "$username:$shadowHash:$daysSinceEpoch:0:99999:7:::"
        val idx = existing.indexOfFirst { it.substringBefore(':') == username }
        if (idx >= 0) existing[idx] = formatted else existing.add(formatted)
        file.parentFile?.mkdirs()
        file.writeText(existing.joinToString("\n", postfix = "\n"))
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-r-----"))
        }
    }

    private fun populateHomeDirectory(root: File, homeDir: String) {
        val home = File(root, homeDir.removePrefix("/")).apply { mkdirs() }
        val skel = File(root, "etc/skel")
        if (skel.isDirectory) {
            skel.listFiles()?.forEach { src ->
                val dst = File(home, src.name)
                if (!dst.exists()) {
                    if (src.isDirectory) src.copyRecursively(dst, overwrite = false)
                    else src.copyTo(dst, overwrite = false)
                }
            }
        }
        HOME_SUBDIRS.forEach { File(home, it).mkdirs() }
    }

    internal fun parsePasswdLine(line: String): PasswdRecord? {
        val parts = line.split(':')
        if (parts.size < 7) return null
        val uid = parts[2].toIntOrNull() ?: return null
        val gid = parts[3].toIntOrNull() ?: return null
        return PasswdRecord(parts[0], parts[1], uid, gid, parts[4], parts[5], parts[6])
    }

    internal fun parseGroupLine(line: String): GroupRecord? {
        val parts = line.split(':')
        if (parts.size < 4) return null
        val gid = parts[2].toIntOrNull() ?: return null
        val members = parts[3].split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return GroupRecord(parts[0], parts[1], gid, members)
    }
}

/**
 * JVM-side mirror of `tools/nativeguest/hook/identity.c` resolution semantics:
 * reads DL_USER/DL_HOME/DL_GECOS/DL_SHELL, /etc/droidlinux/user.conf, /etc/passwd, /etc/group,
 * and /etc/shadow inside [root].
 */
class GuestIdentityLookup(
    private val root: File,
    private val env: Map<String, String> = emptyMap(),
) {
    fun resolveConfiguredUser(appUid: Int = 1000, appGid: Int = appUid): GuestUserIdentity {
        val conf = readUserConf()
        val username = env["DL_USER"]?.takeIf { it.isNotBlank() }
            ?: conf["USER"]?.takeIf { it.isNotBlank() }
            ?: "user"
        val passwd = lookupPasswdByName(username)

        val homeDir = env["DL_HOME"]?.takeIf { it.startsWith("/") }
            ?: conf["HOME"]?.takeIf { it.startsWith("/") }
            ?: passwd?.homeDir?.takeIf { it.startsWith("/") }
            ?: "/home/$username"
        val gecos = env["DL_GECOS"]?.takeIf { it.isNotBlank() }
            ?: conf["GECOS"]?.takeIf { it.isNotBlank() }
            ?: passwd?.gecos?.takeIf { it.isNotBlank() }
            ?: username
        val shell = env["DL_SHELL"]?.takeIf { it.startsWith("/") }
            ?: conf["SHELL"]?.takeIf { it.startsWith("/") }
            ?: passwd?.shell?.takeIf { it.startsWith("/") }
            ?: "/bin/bash"

        val groups = collectUserGroupNames(username)
        return GuestUserIdentity(
            username = username,
            fullName = gecos,
            homeDir = homeDir,
            shell = shell,
            uid = appUid,
            gid = appGid,
            groups = groups,
        )
    }

    fun lookupPasswdByName(name: String): PasswdRecord? {
        val file = File(root, "etc/passwd")
        if (!file.isFile) return null
        return file.readLines().mapNotNull { UserProvisioner.parsePasswdLine(it) }.firstOrNull { it.name == name }
    }

    fun lookupShadowHash(username: String): String? {
        val file = File(root, "etc/shadow")
        if (!file.isFile) return null
        return file.readLines()
            .firstOrNull { it.substringBefore(':') == username }
            ?.split(':')
            ?.getOrNull(1)
    }

    fun collectUserGroupGids(username: String, primaryGid: Int): List<Int> {
        val result = LinkedHashSet<Int>()
        result.add(primaryGid)
        val file = File(root, "etc/group")
        if (file.isFile) {
            file.readLines().mapNotNull { UserProvisioner.parseGroupLine(it) }.forEach { grp ->
                if (username in grp.members) result.add(grp.gid)
            }
        }
        return result.toList()
    }

    fun collectUserGroupNames(username: String): List<String> {
        val file = File(root, "etc/group")
        if (!file.isFile) return emptyList()
        return file.readLines()
            .mapNotNull { UserProvisioner.parseGroupLine(it) }
            .filter { username in it.members }
            .map { it.name }
    }

    private fun readUserConf(): Map<String, String> {
        val file = File(root, "etc/droidlinux/user.conf")
        if (!file.isFile) return emptyMap()
        return file.readLines()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
    }
}

/**
 * Policy & timestamp-cache authenticator mirroring `/usr/local/bin/sudo` behavior.
 */
class SudoAuthenticator(
    private val root: File,
    private val stampTtlMillis: Long = 300_000L,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    enum class Outcome {
        AUTHORIZED_PASSWORDLESS,
        AUTHORIZED_CACHED_TIMESTAMP,
        AUTHORIZED_PASSWORD,
        DENIED_PASSWORD_REQUIRED_NONINTERACTIVE,
        DENIED_INVALID_PASSWORD,
    }

    private val lookup = GuestIdentityLookup(root)

    fun authorize(
        username: String,
        sessionKey: String,
        nonInteractive: Boolean = false,
        passwordProvider: () -> CharArray? = { null },
    ): Outcome {
        if (!UserProvisioner.isSudoPasswordRequired(root)) {
            return Outcome.AUTHORIZED_PASSWORDLESS
        }
        val stampFile = stampFile(username, sessionKey)
        val now = clockMillis()
        if (isStampValid(stampFile, now)) {
            writeStamp(stampFile, now)
            return Outcome.AUTHORIZED_CACHED_TIMESTAMP
        }
        if (nonInteractive) {
            return Outcome.DENIED_PASSWORD_REQUIRED_NONINTERACTIVE
        }
        val storedHash = lookup.lookupShadowHash(username) ?: return Outcome.DENIED_INVALID_PASSWORD
        repeat(3) {
            val candidate = passwordProvider() ?: return Outcome.DENIED_INVALID_PASSWORD
            val ok = try {
                Sha512Crypt.verify(candidate, storedHash)
            } finally {
                Arrays.fill(candidate, '\u0000')
            }
            if (ok) {
                writeStamp(stampFile, now)
                return Outcome.AUTHORIZED_PASSWORD
            }
        }
        return Outcome.DENIED_INVALID_PASSWORD
    }

    fun resetTimestamp(username: String, sessionKey: String) {
        stampFile(username, sessionKey).delete()
    }

    private fun stampFile(username: String, sessionKey: String): File {
        val safeKey = sessionKey.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(root, "run/droidlinux-sudo/$username-$safeKey")
    }

    private fun isStampValid(file: File, nowMillis: Long): Boolean {
        if (!file.isFile) return false
        val stampedAt = file.readText().trim().toLongOrNull() ?: return false
        return nowMillis >= stampedAt && (nowMillis - stampedAt) < stampTtlMillis
    }

    private fun writeStamp(file: File, nowMillis: Long) {
        file.parentFile?.mkdirs()
        file.writeText("$nowMillis\n")
    }
}
