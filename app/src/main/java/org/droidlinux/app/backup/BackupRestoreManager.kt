/*
 * DroidLinux - Streaming .dlbak Backup & Restore engine (Mode 1 FULL + Mode 2 USERDATA_PKGS)
 * with zstd compression, optional Argon2id + chunked AES-256-GCM authenticated encryption,
 * atomic restore staging, path-traversal defense, cancellation, and live progress.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.backup

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import java.util.Arrays
import java.util.concurrent.CancellationException

data class BackupSettingsSnapshot(
    val username: String,
    val fullName: String,
    val sudoPasswordRequired: Boolean,
    val gpuBackend: String,
    val executionEngine: String,
    val audioLatencyMode: String,
    val micEnabled: Boolean,
    val cameraEnabled: Boolean,
    val cameraLens: String,
    val cameraProfile: String,
    val v4l2ShimEnabled: Boolean,
    val touchMode: String,
    val desktopScalePercent: Int,
    val floatingOverlayVisible: Boolean,
    val themeMode: String,
    val autoUpgradeOnAppUpdate: Boolean,
) {
    fun toJsonBytes(): ByteArray = JSONObject().apply {
        put("username", username)
        put("fullName", fullName)
        put("sudoPasswordRequired", sudoPasswordRequired)
        put("gpuBackend", gpuBackend)
        put("executionEngine", executionEngine)
        put("audioLatencyMode", audioLatencyMode)
        put("micEnabled", micEnabled)
        put("cameraEnabled", cameraEnabled)
        put("cameraLens", cameraLens)
        put("cameraProfile", cameraProfile)
        put("v4l2ShimEnabled", v4l2ShimEnabled)
        put("touchMode", touchMode)
        put("desktopScalePercent", desktopScalePercent)
        put("floatingOverlayVisible", floatingOverlayVisible)
        put("themeMode", themeMode)
        put("autoUpgradeOnAppUpdate", autoUpgradeOnAppUpdate)
    }.toString(2).toByteArray(StandardCharsets.UTF_8)

    companion object {
        fun fromJsonBytes(bytes: ByteArray): BackupSettingsSnapshot {
            val o = JSONObject(String(bytes, StandardCharsets.UTF_8))
            return BackupSettingsSnapshot(
                username = o.optString("username", ""),
                fullName = o.optString("fullName", ""),
                sudoPasswordRequired = o.optBoolean("sudoPasswordRequired", true),
                gpuBackend = o.optString("gpuBackend", "auto"),
                executionEngine = o.optString("executionEngine", "native"),
                audioLatencyMode = o.optString("audioLatencyMode", "auto"),
                micEnabled = o.optBoolean("micEnabled", true),
                cameraEnabled = o.optBoolean("cameraEnabled", true),
                cameraLens = o.optString("cameraLens", "auto"),
                cameraProfile = o.optString("cameraProfile", "720p30"),
                v4l2ShimEnabled = o.optBoolean("v4l2ShimEnabled", true),
                touchMode = o.optString("touchMode", "trackpad"),
                desktopScalePercent = o.optInt("desktopScalePercent", 125),
                floatingOverlayVisible = o.optBoolean("floatingOverlayVisible", true),
                themeMode = o.optString("themeMode", "system"),
                autoUpgradeOnAppUpdate = o.optBoolean("autoUpgradeOnAppUpdate", true),
            )
        }
    }
}

data class BackupProgress(
    val phase: String,
    val progress: Float,
    val currentItem: String = "",
    val entriesProcessed: Int = 0,
)

data class BackupResult(
    val mode: BackupMode,
    val encrypted: Boolean,
    val entriesWritten: Int,
    val header: DlbakHeader,
)

data class RestoreResult(
    val mode: BackupMode,
    val encrypted: Boolean,
    val entriesRestored: Int,
    val settings: BackupSettingsSnapshot?,
    val userPackagesToReplay: List<String>,
    val header: DlbakHeader,
)

object BackupRestoreManager {
    private const val META_SETTINGS_ENTRY = ".droidlinux-meta/settings.json"
    private const val IO_BUF_SIZE = 64 * 1024

    private val FULL_EXCLUDED_TOP_DIRS = setOf("proc", "sys", "dev", "run", "tmp")

    /**
     * Reads only the unencrypted preamble & JSON header of a `.dlbak` stream so the UI can
     * inspect backup mode, username, and whether a passphrase is required before restoring.
     */
    fun inspectHeader(input: InputStream): DlbakHeader =
        DlbakFormat.readHeader(input).header

    /**
     * Streams a `.dlbak` backup from [rootfsDir] + [settings] into [outputStream].
     * Always clears [passphrase] before returning.
     */
    fun createBackup(
        rootfsDir: File,
        mode: BackupMode,
        settings: BackupSettingsSnapshot,
        appVersionCode: Long,
        outputStream: OutputStream,
        encrypted: Boolean,
        passphrase: CharArray? = null,
        kdfMemKiB: Int = DlbakKdfSpec.DEFAULT_ARGON2_MEM_KIB,
        kdfIter: Int = DlbakKdfSpec.DEFAULT_ARGON2_ITER,
        kdfParallelism: Int = DlbakKdfSpec.DEFAULT_ARGON2_PARALLELISM,
        isCancelled: () -> Boolean = { false },
        onProgress: (BackupProgress) -> Unit = {},
    ): BackupResult {
        var derivedKey: ByteArray? = null
        try {
            if (encrypted) {
                require(passphrase != null && passphrase.isNotEmpty()) {
                    "Encrypted backup requires a non-empty passphrase"
                }
            }

            onProgress(BackupProgress("Preparing backup metadata", 0.02f))
            val kdfSpec = if (encrypted) {
                DlbakKdfSpec(
                    memKiB = kdfMemKiB,
                    iter = kdfIter,
                    parallelism = kdfParallelism,
                    salt = DlbakCrypto.randomBytes(DlbakKdfSpec.SALT_BYTES),
                )
            } else null

            val cipherSpec = if (encrypted) {
                DlbakCipherSpec(
                    chunkBytes = DlbakCipherSpec.DEFAULT_CHUNK_BYTES,
                    noncePrefix = DlbakCrypto.randomBytes(DlbakCipherSpec.NONCE_PREFIX_BYTES),
                )
            } else null

            val header = DlbakHeader(
                mode = mode,
                createdAt = Instant.now().toString(),
                appVersionCode = appVersionCode,
                distro = "ubuntu-26.04-arm64",
                username = settings.username,
                encrypted = encrypted,
                kdf = kdfSpec,
                cipher = cipherSpec,
                payloadCompression = "zstd",
            )

            if (encrypted) {
                onProgress(BackupProgress("Deriving Argon2id encryption key", 0.05f))
                derivedKey = DlbakCrypto.deriveKeyArgon2id(passphrase!!, kdfSpec!!)
            }

            val filesToPack = collectEntries(rootfsDir, mode, settings.username, isCancelled)
            val totalCount = (filesToPack.size + 1).coerceAtLeast(1)

            val bufferedOut = BufferedOutputStream(outputStream, IO_BUF_SIZE)
            val parsedHeader = DlbakFormat.writeHeader(bufferedOut, header)

            val protectedOut: OutputStream = if (encrypted) {
                DlbakEncryptingOutputStream(
                    downstream = bufferedOut,
                    keyBytes = derivedKey!!,
                    cipherSpec = cipherSpec!!,
                    headerJsonSha256 = parsedHeader.headerJsonSha256,
                )
            } else {
                Sha256TrailerOutputStream(bufferedOut, parsedHeader.headerJsonBytes)
            }

            var written = 0
            ZstdOutputStream(protectedOut).use { zstdOut ->
                TarArchiveOutputStream(zstdOut).use { tarOut ->
                    tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                    // 1. Write serialized Android settings snapshot
                    val settingsBytes = settings.toJsonBytes()
                    val settingsEntry = TarArchiveEntry(META_SETTINGS_ENTRY).apply {
                        size = settingsBytes.size.toLong()
                        this.mode = 0b110_100_100 // 0644
                    }
                    tarOut.putArchiveEntry(settingsEntry)
                    tarOut.write(settingsBytes)
                    tarOut.closeArchiveEntry()
                    written++

                    // 2. Stream rootfs / userdata entries
                    val ioBuf = ByteArray(IO_BUF_SIZE)
                    val rootPath = rootfsDir.toPath().toAbsolutePath().normalize()
                    for ((relPath, file) in filesToPack) {
                        if (isCancelled()) throw CancellationException("Backup cancelled by user")
                        writeTarEntry(tarOut, rootPath, relPath, file, ioBuf)
                        written++
                        val frac = 0.08f + 0.90f * (written.toFloat() / totalCount.toFloat())
                        onProgress(BackupProgress("Archiving ${mode.wireName}", frac, relPath, written))
                    }
                    tarOut.finish()
                }
            }

            onProgress(BackupProgress("Backup complete", 1f, entriesProcessed = written))
            return BackupResult(
                mode = mode,
                encrypted = encrypted,
                entriesWritten = written,
                header = header,
            )
        } finally {
            if (passphrase != null) Arrays.fill(passphrase, '\u0000')
            if (derivedKey != null) Arrays.fill(derivedKey, 0)
        }
    }

    /**
     * Authenticates, decompresses, and restores a `.dlbak` stream into [rootfsDir].
     * - For [BackupMode.FULL]: extracts into `<rootfs>.restore` first and swaps atomically
     *   ONLY after authentication & integrity verification succeed completely.
     * - For [BackupMode.USERDATA_PKGS]: stages into `<rootfs>.restore-user`, verifies integrity,
     *   then overlays user data, account files, custom APT sources/keyrings, and returns the
     *   package list to replay.
     */
    fun restoreBackup(
        inputStream: InputStream,
        rootfsDir: File,
        passphrase: CharArray? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (BackupProgress) -> Unit = {},
        onPostRestoreRepatch: (File) -> Unit = {},
    ): RestoreResult {
        var derivedKey: ByteArray? = null
        val parentDir = rootfsDir.parentFile ?: File(".")
        val stageDir = File(parentDir, "${rootfsDir.name}.restore")
        val oldDir = File(parentDir, "${rootfsDir.name}.old")

        try {
            onProgress(BackupProgress("Reading .dlbak header", 0.03f))
            val bufferedIn = BufferedInputStream(inputStream, IO_BUF_SIZE)
            val parsed = DlbakFormat.readHeader(bufferedIn)
            val header = parsed.header

            val payloadStream: InputStream = if (header.encrypted) {
                require(passphrase != null && passphrase.isNotEmpty()) {
                    "This backup is encrypted; a passphrase is required"
                }
                val kdf = requireNotNull(header.kdf) { "Missing KDF metadata in encrypted backup" }
                val cipher = requireNotNull(header.cipher) { "Missing cipher metadata in encrypted backup" }
                onProgress(BackupProgress("Deriving Argon2id decryption key", 0.08f))
                derivedKey = DlbakCrypto.deriveKeyArgon2id(passphrase, kdf)
                DlbakDecryptingInputStream(
                    upstream = bufferedIn,
                    keyBytes = derivedKey,
                    cipherSpec = cipher,
                    headerJsonSha256 = parsed.headerJsonSha256,
                )
            } else {
                Sha256TrailerInputStream(bufferedIn, parsed.headerJsonBytes)
            }

            stageDir.deleteRecursively()
            stageDir.mkdirs()

            var restoredSettings: BackupSettingsSnapshot? = null
            var count = 0
            val ioBuf = ByteArray(IO_BUF_SIZE)

            ZstdInputStream(payloadStream).use { zstdIn ->
                TarArchiveInputStream(zstdIn).use { tarIn ->
                    while (true) {
                        if (isCancelled()) throw CancellationException("Restore cancelled by user")
                        val entry = tarIn.nextEntry ?: break
                        val normName = sanitizeTarPath(entry.name)
                        if (normName == META_SETTINGS_ENTRY) {
                            val bytes = tarIn.readBytes()
                            restoredSettings = BackupSettingsSnapshot.fromJsonBytes(bytes)
                        } else if (normName.isNotEmpty()) {
                            extractTarEntry(tarIn, stageDir, normName, entry, ioBuf)
                        }
                        count++
                        if (count % 16 == 0 || count <= 5) {
                            onProgress(
                                BackupProgress(
                                    phase = "Extracting & authenticating",
                                    progress = (0.12f + 0.72f * (count / (count + 64f))).coerceAtMost(0.84f),
                                    currentItem = normName,
                                    entriesProcessed = count,
                                ),
                            )
                        }
                    }
                }
                // Drain & authenticate trailer / final GCM chunk BEFORE ZstdInputStream closes payloadStream
                when (payloadStream) {
                    is Sha256TrailerInputStream -> payloadStream.verifyAtEnd()
                    is DlbakDecryptingInputStream -> payloadStream.verifyAtEnd()
                }
            }

            onProgress(BackupProgress("Applying restored files", 0.88f, entriesProcessed = count))
            when (header.mode) {
                BackupMode.FULL -> {
                    oldDir.deleteRecursively()
                    if (rootfsDir.exists()) {
                        if (!rootfsDir.renameTo(oldDir)) {
                            throw IOException("Could not rotate existing rootfs at ${rootfsDir.absolutePath}")
                        }
                    }
                    if (!stageDir.renameTo(rootfsDir)) {
                        if (oldDir.exists()) oldDir.renameTo(rootfsDir)
                        throw IOException("Could not atomically swap restored rootfs into place")
                    }
                    oldDir.deleteRecursively()
                }
                BackupMode.USERDATA_PKGS -> {
                    rootfsDir.mkdirs()
                    mergeDirectoryTree(stageDir, rootfsDir)
                    stageDir.deleteRecursively()
                }
            }

            onProgress(BackupProgress("Re-patching Native Userland hooks", 0.95f, entriesProcessed = count))
            onPostRestoreRepatch(rootfsDir)

            val packagesToReplay = if (header.mode == BackupMode.USERDATA_PKGS) {
                readUserPackageList(rootfsDir, header.username.ifBlank { restoredSettings?.username.orEmpty() })
            } else {
                emptyList()
            }

            onProgress(BackupProgress("Restore complete", 1f, entriesProcessed = count))
            return RestoreResult(
                mode = header.mode,
                encrypted = header.encrypted,
                entriesRestored = count,
                settings = restoredSettings,
                userPackagesToReplay = packagesToReplay,
                header = header,
            )
        } catch (t: Throwable) {
            stageDir.deleteRecursively()
            throw t
        } finally {
            if (passphrase != null) Arrays.fill(passphrase, '\u0000')
            if (derivedKey != null) Arrays.fill(derivedKey, 0)
        }
    }

    private fun collectEntries(
        rootfsDir: File,
        mode: BackupMode,
        username: String,
        isCancelled: () -> Boolean,
    ): List<Pair<String, File>> {
        val result = mutableListOf<Pair<String, File>>()
        if (!rootfsDir.isDirectory) return result

        fun walk(dir: File, relPrefix: String, excludeCaches: Boolean) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (isCancelled()) throw CancellationException("Backup cancelled by user")
                val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                if (shouldExclude(mode, rel, excludeCaches)) continue
                result += (rel to child)
                if (!Files.isSymbolicLink(child.toPath()) && child.isDirectory) {
                    walk(child, rel, excludeCaches)
                }
            }
        }

        when (mode) {
            BackupMode.FULL -> walk(rootfsDir, "", excludeCaches = true)
            BackupMode.USERDATA_PKGS -> {
                val safeUser = username.trim()
                val rootsToInclude = buildList {
                    if (safeUser.isNotEmpty()) add("home/$safeUser")
                    add("etc/droidlinux")
                    add("etc/sudoers.d/10-droidlinux")
                    add("etc/polkit-1/rules.d/50-droidlinux.rules")
                    add("etc/passwd")
                    add("etc/group")
                    add("etc/shadow")
                    add("etc/apt/sources.list.d")
                    add("etc/apt/keyrings")
                    add("etc/apt/trusted.gpg.d")
                    add("var/lib/droidlinux/apt-state")
                }
                for (relRoot in rootsToInclude) {
                    val f = File(rootfsDir, relRoot)
                    if (!f.exists() && !Files.isSymbolicLink(f.toPath())) continue
                    result += (relRoot to f)
                    if (!Files.isSymbolicLink(f.toPath()) && f.isDirectory) {
                        walk(f, relRoot, excludeCaches = true)
                    }
                }
            }
        }
        return result
    }

    private fun shouldExclude(mode: BackupMode, relPath: String, excludeCaches: Boolean): Boolean {
        val top = relPath.substringBefore('/')
        if (mode == BackupMode.FULL && top in FULL_EXCLUDED_TOP_DIRS) return true
        if (relPath == "var/cache/apt/archives" || relPath.startsWith("var/cache/apt/archives/")) return true
        if (excludeCaches && Regex("^home/[^/]+/\\.cache(/.*)?$").matches(relPath)) return true
        return false
    }

    private fun writeTarEntry(
        tarOut: TarArchiveOutputStream,
        rootPath: Path,
        relPath: String,
        file: File,
        ioBuf: ByteArray,
    ) {
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) {
            val target = Files.readSymbolicLink(path).toString()
            val entry = TarArchiveEntry(relPath, TarArchiveEntry.LF_SYMLINK).apply {
                linkName = target
            }
            tarOut.putArchiveEntry(entry)
            tarOut.closeArchiveEntry()
            return
        }

        val unixMode = readPosixMode(path, file.isDirectory)
        if (file.isDirectory) {
            val entry = TarArchiveEntry("$relPath/").apply {
                mode = unixMode
            }
            tarOut.putArchiveEntry(entry)
            tarOut.closeArchiveEntry()
        } else if (file.isFile) {
            val entry = TarArchiveEntry(relPath).apply {
                size = file.length()
                mode = unixMode
            }
            tarOut.putArchiveEntry(entry)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(ioBuf)
                    if (n <= 0) break
                    tarOut.write(ioBuf, 0, n)
                }
            }
            tarOut.closeArchiveEntry()
        }
    }

    private fun extractTarEntry(
        tarIn: TarArchiveInputStream,
        destRoot: File,
        normName: String,
        entry: TarArchiveEntry,
        ioBuf: ByteArray,
    ) {
        val destRootCanon = destRoot.toPath().toAbsolutePath().normalize()
        val targetPath = destRootCanon.resolve(normName).normalize()
        if (!targetPath.startsWith(destRootCanon)) {
            throw IOException("Blocked tar path traversal entry: ${entry.name}")
        }
        val targetFile = targetPath.toFile()

        when {
            entry.isSymbolicLink -> {
                targetFile.parentFile?.mkdirs()
                Files.deleteIfExists(targetPath)
                Files.createSymbolicLink(targetPath, Path.of(entry.linkName))
            }
            entry.isDirectory -> {
                targetFile.mkdirs()
                applyPosixMode(targetPath, entry.mode)
            }
            else -> {
                targetFile.parentFile?.mkdirs()
                Files.deleteIfExists(targetPath)
                targetFile.outputStream().use { out ->
                    while (true) {
                        val n = tarIn.read(ioBuf)
                        if (n <= 0) break
                        out.write(ioBuf, 0, n)
                    }
                }
                applyPosixMode(targetPath, entry.mode)
            }
        }
    }

    private fun mergeDirectoryTree(srcDir: File, dstDir: File) {
        val children = srcDir.listFiles() ?: return
        for (child in children) {
            val target = File(dstDir, child.name)
            val srcPath = child.toPath()
            val dstPath = target.toPath()
            if (Files.isSymbolicLink(srcPath)) {
                target.parentFile?.mkdirs()
                Files.deleteIfExists(dstPath)
                Files.createSymbolicLink(dstPath, Files.readSymbolicLink(srcPath))
            } else if (child.isDirectory) {
                target.mkdirs()
                mergeDirectoryTree(child, target)
            } else if (child.isFile) {
                target.parentFile?.mkdirs()
                Files.deleteIfExists(dstPath)
                Files.move(srcPath, dstPath)
            }
        }
    }

    private fun readUserPackageList(rootfsDir: File, username: String): List<String> {
        val candidates = buildList {
            if (username.isNotBlank()) {
                add(File(rootfsDir, "home/$username/.local/share/droidlinux/apt/packages.txt"))
            }
            add(File(rootfsDir, "var/lib/droidlinux/apt-state/packages.txt"))
        }
        val file = candidates.firstOrNull { it.isFile } ?: return emptyList()
        return file.readLines(StandardCharsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .distinct()
    }

    private fun sanitizeTarPath(raw: String): String {
        val trimmed = raw.removePrefix("./").trimStart('/').trimEnd('/')
        if (trimmed.isEmpty() || trimmed == ".") return ""
        val parts = trimmed.split('/')
        if (parts.any { it == ".." || it.isEmpty() }) {
            throw IOException("Invalid tar entry path: $raw")
        }
        return parts.joinToString("/")
    }

    private fun readPosixMode(path: Path, isDir: Boolean): Int {
        val perms = runCatching {
            Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull() ?: return if (isDir) 0b111_101_101 else 0b110_100_100
        var bits = 0
        if (PosixFilePermission.OWNER_READ in perms) bits = bits or 0b100_000_000
        if (PosixFilePermission.OWNER_WRITE in perms) bits = bits or 0b010_000_000
        if (PosixFilePermission.OWNER_EXECUTE in perms) bits = bits or 0b001_000_000
        if (PosixFilePermission.GROUP_READ in perms) bits = bits or 0b000_100_000
        if (PosixFilePermission.GROUP_WRITE in perms) bits = bits or 0b000_010_000
        if (PosixFilePermission.GROUP_EXECUTE in perms) bits = bits or 0b000_001_000
        if (PosixFilePermission.OTHERS_READ in perms) bits = bits or 0b000_000_100
        if (PosixFilePermission.OTHERS_WRITE in perms) bits = bits or 0b000_000_010
        if (PosixFilePermission.OTHERS_EXECUTE in perms) bits = bits or 0b000_000_001
        return bits
    }

    private fun applyPosixMode(path: Path, modeBits: Int) {
        if (modeBits <= 0) return
        val perms = mutableSetOf<PosixFilePermission>()
        if ((modeBits and 0b100_000_000) != 0) perms += PosixFilePermission.OWNER_READ
        if ((modeBits and 0b010_000_000) != 0) perms += PosixFilePermission.OWNER_WRITE
        if ((modeBits and 0b001_000_000) != 0) perms += PosixFilePermission.OWNER_EXECUTE
        if ((modeBits and 0b000_100_000) != 0) perms += PosixFilePermission.GROUP_READ
        if ((modeBits and 0b000_010_000) != 0) perms += PosixFilePermission.GROUP_WRITE
        if ((modeBits and 0b000_001_000) != 0) perms += PosixFilePermission.GROUP_EXECUTE
        if ((modeBits and 0b000_000_100) != 0) perms += PosixFilePermission.OTHERS_READ
        if ((modeBits and 0b000_000_010) != 0) perms += PosixFilePermission.OTHERS_WRITE
        if ((modeBits and 0b000_000_001) != 0) perms += PosixFilePermission.OTHERS_EXECUTE
        runCatching { Files.setPosixFilePermissions(path, perms) }
    }
}
