// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.system.Os
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Provisions and manages the configured non-root Ubuntu user account, groups,
 * `/etc/shadow` password hash, `/home/<username>` home directory, and
 * `/etc/droidlinux/sudo-policy`.
 *
 * Security invariants:
 * - Passwords are hashed locally with standard SHA-512 crypt (`$6$`, Ulrich Drepper
 *   algorithm) into `/etc/shadow` (`0640`) and password [CharArray]s are zeroed immediately.
 * - Plaintext passwords are never logged or stored in SharedPreferences.
 */
object UserProvisioner {
    const val DEFAULT_UID = 1000
    const val DEFAULT_GID = 1000

    /** Standard Ubuntu desktop & hardware groups granted to the configured non-root user. */
    val REQUIRED_GROUPS: List<String> = listOf(
        "sudo",
        "adm",
        "audio",
        "video",
        "render",
        "input",
        "plugdev",
        "netdev",
        "users",
        "cdrom",
        "dip",
    )

    private val USERNAME_REGEX = Regex("^[a-z_][a-z0-9_-]{0,31}$")

    private val RESERVED_USERNAMES = setOf(
        "root", "daemon", "bin", "sys", "sync", "games", "man", "lp", "mail",
        "news", "uucp", "proxy", "www-data", "backup", "list", "irc", "gnats",
        "nobody", "nogroup", "sudo", "_apt", "messagebus", "sshd", "_ssh",
        "systemd-network", "systemd-resolve", "systemd-timesync", "ubuntu",
    )

    private const val CRYPT_B64 = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val SHA512_ROUNDS = 5000

    /**
     * Validate a Linux username (`^[a-z_][a-z0-9_-]{0,31}$`) and reject reserved system accounts.
     * Returns null if valid, or a user-facing validation error message.
     */
    fun validateUsername(username: String): String? {
        if (username.isEmpty()) return "Username is required."
        if (!USERNAME_REGEX.matches(username)) {
            return "Use 1-32 lowercase letters, digits, '_' or '-', starting with a letter or '_'."
        }
        if (username in RESERVED_USERNAMES || username.startsWith("systemd-")) {
            return "'$username' is a reserved system account name."
        }
        return null
    }

    /**
     * Extracts a clean, all-lowercase Linux username from the first whitespace-separated
     * word of [fullName] (e.g., `"Marco Rossi"` -> `"marco"`, `"Éléna Dupont"` -> `"elena"`).
     * Returns an empty string if no valid non-reserved username can be derived.
     */
    fun deriveUsernameFromFullName(fullName: String): String {
        val firstWord = fullName.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (firstWord.isEmpty()) return ""

        // Strip diacritics (e.g. Marco -> marco, Éléna -> elena) and lowercase.
        val ascii = Normalizer.normalize(firstWord, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .lowercase(Locale.ROOT)

        // Keep only valid Linux username characters and strip leading digits/dashes.
        val filtered = ascii.replace(Regex("[^a-z0-9_-]"), "")
            .dropWhile { it !in 'a'..'z' && it != '_' }
            .take(32)

        return if (validateUsername(filtered) == null) filtered else ""
    }

    /**
     * Sanitize GECOS / Full Name by stripping `:` and control/newline characters.
     */
    fun sanitizeFullName(raw: String): String =
        raw.replace(":", "")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .take(64)
            .ifEmpty { "DroidLinux User" }

    /**
     * Validate password & confirmation fields. Returns null if valid, or an error message.
     */
    fun validatePassword(password: String, confirm: String): String? {
        if (password.length < 4) return "Password must be at least 4 characters."
        if (password != confirm) return "Passwords do not match."
        return null
    }

    /**
     * Provisions the configured user inside [rootDir]:
     * 1. Updates `/etc/passwd`, `/etc/shadow` (`0640`), and `/etc/group` (all [REQUIRED_GROUPS]).
     * 2. Writes `/etc/droidlinux/user.conf`, `/etc/droidlinux/sudo-policy`, and `/etc/sudoers.d/10-droidlinux`.
     * 3. Creates `/home/<username>` with clean `.bashrc` and `.profile`.
     */
    fun provisionUser(
        rootDir: File,
        fullNameRaw: String,
        username: String,
        passwordChars: CharArray,
        sudoRequirePassword: Boolean,
    ) {
        val usernameErr = validateUsername(username)
        require(usernameErr == null) { usernameErr ?: "Invalid username" }

        val fullName = sanitizeFullName(fullNameRaw)
        val homeRel = "home/$username"
        val homeGuest = "/$homeRel"

        val shadowHash = try {
            val passwordBytes = String(passwordChars).toByteArray(Charsets.UTF_8)
            try {
                sha512Crypt(passwordBytes, generateSalt(16))
            } finally {
                passwordBytes.fill(0)
            }
        } finally {
            passwordChars.fill('\u0000')
        }

        val etcDir = File(rootDir, "etc").apply { mkdirs() }
        val dlEtcDir = File(etcDir, "droidlinux").apply { mkdirs() }

        // 1. Update /etc/passwd.
        upsertColonRecord(
            file = File(etcDir, "passwd"),
            key = username,
            newLine = "$username:x:$DEFAULT_UID:$DEFAULT_GID:$fullName,,,:$homeGuest:/bin/bash",
        )

        // 2. Update /etc/shadow (0640).
        val daysSinceEpoch = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis())
        val shadowFile = File(etcDir, "shadow")
        upsertColonRecord(
            file = shadowFile,
            key = username,
            newLine = "$username:$shadowHash:$daysSinceEpoch:0:99999:7:::",
        )
        runCatching { Os.chmod(shadowFile.path, 0b110_100_000) } // 0640

        // 3. Update /etc/group with user primary group and all REQUIRED_GROUPS.
        val groupFile = File(etcDir, "group")
        upsertColonRecord(
            file = groupFile,
            key = username,
            newLine = "$username:x:$DEFAULT_GID:",
        )
        ensureUserInGroups(groupFile, username, REQUIRED_GROUPS)

        // 4. Write /etc/droidlinux/user.conf (read by generalized libddnatv-hook.so identity.c).
        File(dlEtcDir, "user.conf").writeText(
            buildString {
                append("# Managed by DroidLinux Setup & Settings\n")
                append("username=").append(username).append('\n')
                append("home=").append(homeGuest).append('\n')
                append("gecos=").append(fullName).append('\n')
                append("shell=/bin/bash\n")
            },
            Charsets.UTF_8,
        )

        // 5. Write sudo policy and /etc/sudoers.d/10-droidlinux.
        updateSudoPolicy(rootDir, username, sudoRequirePassword)

        // 6. Initialize /home/<username> with starter shell config.
        val homeDir = File(rootDir, homeRel).apply { mkdirs() }
        val bashrc = File(homeDir, ".bashrc")
        if (!bashrc.isFile) {
            bashrc.writeText(
                """
                # DroidLinux default user ~/.bashrc
                case $- in
                    *i*) ;;
                      *) return;;
                esac
                # Source Ubuntu system bashrc (enables command-not-found hook and default shell helpers).
                if [ -f /etc/bash.bashrc ]; then
                    . /etc/bash.bashrc
                fi
                HISTCONTROL=ignoreboth
                HISTSIZE=2000
                HISTFILESIZE=4000
                shopt -s histappend checkwinsize
                PS1='\[\033[01;32m\]\u@\h\[\033[00m\]:\[\033[01;34m\]\w\[\033[00m\]\$ '
                alias ll='ls -alF'
                alias la='ls -A'
                alias ls='ls --color=auto'
                if ! shopt -oq posix; then
                    if [ -f /usr/share/bash-completion/bash_completion ]; then
                        . /usr/share/bash-completion/bash_completion
                    elif [ -f /etc/bash_completion ]; then
                        . /etc/bash_completion
                    fi
                fi
                """.trimIndent() + "\n",
                Charsets.UTF_8,
            )
        }
        val profile = File(homeDir, ".profile")
        if (!profile.isFile) {
            profile.writeText(
                """
                # DroidLinux default user ~/.profile
                if [ -n "${'$'}BASH_VERSION" ] && [ -f "${'$'}HOME/.bashrc" ]; then
                    . "${'$'}HOME/.bashrc"
                fi
                PATH="${'$'}HOME/.local/bin:${'$'}PATH"
                """.trimIndent() + "\n",
                Charsets.UTF_8,
            )
        }
    }

    /**
     * Updates `/etc/droidlinux/sudo-policy` and `/etc/sudoers.d/10-droidlinux` live.
     */
    fun updateSudoPolicy(rootDir: File, username: String, requirePassword: Boolean) {
        val dlEtcDir = File(rootDir, "etc/droidlinux").apply { mkdirs() }
        val policyValue = if (requirePassword) "1" else "0"
        File(dlEtcDir, "sudo-policy").writeText(
            "# Managed by DroidLinux Setup & Settings\nrequire_password=$policyValue\n",
            Charsets.UTF_8,
        )

        val sudoersDir = File(rootDir, "etc/sudoers.d").apply { mkdirs() }
        runCatching { Os.chmod(sudoersDir.path, 0b111_101_000) } // 0750
        val sudoersFile = File(sudoersDir, "10-droidlinux")
        val rule = if (requirePassword) {
            "$username ALL=(ALL:ALL) ALL\n"
        } else {
            "$username ALL=(ALL:ALL) NOPASSWD: ALL\n"
        }
        // Replace atomically via a staged temp file so updating an existing 0440 read-only
        // sudoers file as a non-root Android app UID never throws EACCES.
        val staged = File(sudoersDir, ".10-droidlinux.tmp")
        staged.writeText("# Managed by DroidLinux\n$rule", Charsets.UTF_8)
        runCatching { Os.chmod(staged.path, 0b100_100_000) } // 0440
        if (!staged.renameTo(sudoersFile)) {
            runCatching { Os.chmod(sudoersFile.path, 0b110_100_000) }
            sudoersFile.delete()
            if (!staged.renameTo(sudoersFile)) {
                staged.delete()
                throw java.io.IOException("Failed to update ${sudoersFile.path}")
            }
        }

        // Clear cached sudo timestamps when re-enabling password prompts so the change
        // takes effect immediately on the very next sudo invocation.
        if (requirePassword) {
            File(rootDir, "run/droidlinux-sudo").listFiles()?.forEach { stamp ->
                if (stamp.name.endsWith(".stamp")) stamp.delete()
            }
        }
    }

    /**
     * Updates the stored `/etc/shadow` password hash for [username] and zeroes [newPasswordChars].
     */
    fun changePassword(rootDir: File, username: String, newPasswordChars: CharArray) {
        val shadowHash = try {
            val bytes = String(newPasswordChars).toByteArray(Charsets.UTF_8)
            try {
                sha512Crypt(bytes, generateSalt(16))
            } finally {
                bytes.fill(0)
            }
        } finally {
            newPasswordChars.fill('\u0000')
        }

        val daysSinceEpoch = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis())
        val shadowFile = File(rootDir, "etc/shadow")
        shadowFile.parentFile?.mkdirs()
        upsertColonRecord(
            file = shadowFile,
            key = username,
            newLine = "$username:$shadowHash:$daysSinceEpoch:0:99999:7:::",
        )
        runCatching { Os.chmod(shadowFile.path, 0b110_100_000) }
    }

    /**
     * Standard glibc-compatible SHA-512 crypt (`$6$`, Ulrich Drepper 2008 specification).
     * Verified against official RFC/Drepper test vectors in `UserProvisionerTest`.
     */
    internal fun sha512Crypt(key: ByteArray, saltRaw: String, rounds: Int = SHA512_ROUNDS): String {
        val saltStr = saltRaw.take(16)
        val salt = saltStr.toByteArray(Charsets.US_ASCII)
        val effectiveRounds = rounds.coerceIn(1000, 999_999_999)

        // Step 1-8: Digest B = SHA512(key + salt + key)
        val bDigest = MessageDigest.getInstance("SHA-512").apply {
            update(key)
            update(salt)
            update(key)
        }.digest()

        // Step 1-12: Digest A
        val mdA = MessageDigest.getInstance("SHA-512")
        mdA.update(key)
        mdA.update(salt)

        var cnt = key.size
        while (cnt > 64) {
            mdA.update(bDigest, 0, 64)
            cnt -= 64
        }
        mdA.update(bDigest, 0, cnt)

        var bitLen = key.size
        while (bitLen > 0) {
            if ((bitLen and 1) != 0) mdA.update(bDigest) else mdA.update(key)
            bitLen = bitLen ushr 1
        }
        var digestA = mdA.digest()

        // Step 13-15: Digest DP (key repeated key.size times)
        val mdDP = MessageDigest.getInstance("SHA-512")
        repeat(key.size) { mdDP.update(key) }
        val dp = mdDP.digest()
        val pBytes = repeatBytes(dp, key.size)

        // Step 17-19: Digest DS (salt repeated 16 + digestA[0] times)
        val mdDS = MessageDigest.getInstance("SHA-512")
        repeat(16 + (digestA[0].toInt() and 0xff)) { mdDS.update(salt) }
        val ds = mdDS.digest()
        val sBytes = repeatBytes(ds, salt.size)

        // Step 21: N rounds of SHA-512 mixing
        val mdC = MessageDigest.getInstance("SHA-512")
        for (i in 0 until effectiveRounds) {
            mdC.reset()
            if ((i and 1) != 0) mdC.update(pBytes) else mdC.update(digestA)
            if (i % 3 != 0) mdC.update(sBytes)
            if (i % 7 != 0) mdC.update(pBytes)
            if ((i and 1) != 0) mdC.update(digestA) else mdC.update(pBytes)
            digestA = mdC.digest()
        }

        val out = StringBuilder(128)
        out.append("\$6\$")
        if (rounds != SHA512_ROUNDS) {
            out.append("rounds=").append(effectiveRounds).append('$')
        }
        out.append(saltStr).append('$')

        fun b64From24(b2: Byte, b1: Byte, b0: Byte, n: Int) {
            var w = ((b2.toInt() and 0xff) shl 16) or ((b1.toInt() and 0xff) shl 8) or (b0.toInt() and 0xff)
            repeat(n) {
                out.append(CRYPT_B64[w and 0x3f])
                w = w ushr 6
            }
        }

        val a = digestA
        b64From24(a[0], a[21], a[42], 4)
        b64From24(a[22], a[43], a[1], 4)
        b64From24(a[44], a[2], a[23], 4)
        b64From24(a[3], a[24], a[45], 4)
        b64From24(a[25], a[46], a[4], 4)
        b64From24(a[47], a[5], a[26], 4)
        b64From24(a[6], a[27], a[48], 4)
        b64From24(a[28], a[49], a[7], 4)
        b64From24(a[50], a[8], a[29], 4)
        b64From24(a[9], a[30], a[51], 4)
        b64From24(a[31], a[52], a[10], 4)
        b64From24(a[53], a[11], a[32], 4)
        b64From24(a[12], a[33], a[54], 4)
        b64From24(a[34], a[55], a[13], 4)
        b64From24(a[56], a[14], a[35], 4)
        b64From24(a[15], a[36], a[57], 4)
        b64From24(a[37], a[58], a[16], 4)
        b64From24(a[59], a[17], a[38], 4)
        b64From24(a[18], a[39], a[60], 4)
        b64From24(a[40], a[61], a[19], 4)
        b64From24(a[62], a[20], a[41], 4)
        b64From24(0, 0, a[63], 2)

        return out.toString()
    }

    private fun repeatBytes(source: ByteArray, totalLen: Int): ByteArray {
        val out = ByteArray(totalLen)
        var offset = 0
        while (offset < totalLen) {
            val copyLen = minOf(source.size, totalLen - offset)
            System.arraycopy(source, 0, out, offset, copyLen)
            offset += copyLen
        }
        return out
    }

    private fun generateSalt(length: Int): String {
        val rng = SecureRandom()
        return buildString(length) {
            repeat(length) { append(CRYPT_B64[rng.nextInt(CRYPT_B64.length)]) }
        }
    }

    private fun upsertColonRecord(file: File, key: String, newLine: String) {
        val lines = if (file.isFile) {
            file.readLines(Charsets.UTF_8).toMutableList()
        } else {
            mutableListOf()
        }
        val prefix = "$key:"
        val idx = lines.indexOfFirst { it.startsWith(prefix) }
        if (idx >= 0) {
            lines[idx] = newLine
        } else {
            lines.add(newLine)
        }
        file.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }

    private fun ensureUserInGroups(groupFile: File, username: String, groupNames: List<String>) {
        val lines = if (groupFile.isFile) {
            groupFile.readLines(Charsets.UTF_8).toMutableList()
        } else {
            mutableListOf()
        }

        val usedGids = lines.mapNotNull { line ->
            val parts = line.split(':')
            if (parts.size >= 3) parts[2].toIntOrNull() else null
        }.toMutableSet()

        var nextGid = 900
        fun allocateGid(): Int {
            while (nextGid in usedGids) nextGid++
            usedGids += nextGid
            return nextGid++
        }

        for (group in groupNames) {
            val idx = lines.indexOfFirst { it.startsWith("$group:") }
            if (idx >= 0) {
                val parts = lines[idx].split(':').toMutableList()
                while (parts.size < 4) parts.add("")
                val members = parts[3].split(',').filter { it.isNotBlank() }.toMutableList()
                if (username !in members) {
                    members.add(username)
                    parts[3] = members.joinToString(",")
                    lines[idx] = parts.joinToString(":")
                }
            } else {
                lines.add("$group:x:${allocateGid()}:$username")
            }
        }

        groupFile.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }
}
