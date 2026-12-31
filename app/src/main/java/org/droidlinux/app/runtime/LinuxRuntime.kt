// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.droidlinux.app.assets.AssetCheckReport
import org.droidlinux.app.assets.AssetIntegrityChecker
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Manages the on-device Ubuntu 26.04 LTS rootfs directory layout, streaming
 * `.tar.zst` extraction with SHA-256 verification, and native hook staging.
 */
object LinuxRuntime {
    private const val TAG = "LinuxRuntime"

    fun rootDir(context: Context): File = File(context.filesDir, "rootfs")

    fun tmpDir(context: Context): File = File(context.filesDir, "tmp").apply { mkdirs() }

    fun stubsDir(context: Context): File = File(context.filesDir, "runtime-stubs").apply { mkdirs() }

    fun prootBinary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    fun prootLoader(context: Context): File = File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so")

    fun isInstalled(context: Context): Boolean {
        val root = rootDir(context)
        return File(root, "usr/bin/bash").isFile || File(root, "bin/bash").isFile
    }

    /**
     * Extracts the Milestone 1 Ubuntu 26.04 LTS rootfs from APK assets into [rootDir],
     * verifying its SHA-256 digest while streaming and staging `libddnatv-hook.so`.
     *
     * @param onProgress Called with progress in `0f..1f` and a human-readable phase label.
     */
    @Throws(IOException::class)
    fun extractRootfsFromAssets(
        context: Context,
        report: AssetCheckReport,
        onProgress: (Float, String) -> Unit,
    ) {
        if (!report.isReadyToRun) {
            throw IOException(
                "Cannot extract rootfs: missing required assets (${report.missingRequired.joinToString { it.displayName }})",
            )
        }

        val root = rootDir(context)
        if (isInstalled(context)) {
            onProgress(0.85f, "Rootfs already extracted; refreshing runtime hooks…")
            stageNativeHook(context, root)
            writeRootSocketConfig(context, root)
            onProgress(1.0f, "Runtime ready")
            return
        }

        val stagedRoot = File(context.filesDir, "rootfs.staging")
        stagedRoot.deleteRecursively()
        stagedRoot.mkdirs()

        val assetPath = "${AssetIntegrityChecker.ROOTFS_ASSET_DIR}/${report.rootfsArchiveName}"
        val expectedBytes = (report.rootfsExpectedSizeBytes ?: 1L).coerceAtLeast(1L)
        val sha256 = MessageDigest.getInstance("SHA-256")

        onProgress(0.05f, "Extracting Ubuntu 26.04 LTS (${report.rootfsArchiveName})…")

        try {
            context.assets.open(assetPath).use { rawStream ->
                val countingStream = CountingInputStream(rawStream)
                val digestStream = DigestInputStream(countingStream, sha256)
                ZstdInputStream(BufferedInputStream(digestStream, 64 * 1024)).use { zstdStream ->
                    TarArchiveInputStream(zstdStream).use { tarStream ->
                        var entryCount = 0
                        while (true) {
                            val entry: TarArchiveEntry = tarStream.nextEntry ?: break
                            extractTarEntry(stagedRoot, entry, tarStream)
                            entryCount++
                            if (entryCount % 120 == 0) {
                                val fraction = (countingStream.bytesRead.toFloat() / expectedBytes.toFloat())
                                    .coerceIn(0.05f, 0.85f)
                                onProgress(fraction, "Extracting Ubuntu 26.04 LTS ($entryCount files)…")
                            }
                        }
                    }
                }
            }

            // Verify SHA-256 if the manifest declared an expected digest.
            val expectedSha = report.rootfsExpectedSha256
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = sha256.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IOException("Rootfs SHA-256 verification failed: expected $expectedSha, got $actualSha")
                }
            }

            onProgress(0.88f, "Finalizing rootfs directory…")
            if (root.exists()) root.deleteRecursively()
            if (!stagedRoot.renameTo(root)) {
                throw IOException("Failed to move staged rootfs into ${root.path}")
            }

            onProgress(0.92f, "Staging Native Userland hook…")
            stageNativeHook(context, root)
            writeRootSocketConfig(context, root)
            onProgress(1.0f, "Ubuntu 26.04 LTS extracted")
        } catch (e: Exception) {
            stagedRoot.deleteRecursively()
            throw if (e is IOException) e else IOException("Rootfs extraction failed: ${e.message}", e)
        }
    }

    /**
     * Copies `assets/nativeguest/libddnatv-hook.so` into `<rootfs>/usr/lib/libddnatv-hook.so`
     * whenever the hook is missing or its SHA-256 differs from the bundled APK asset.
     *
     * Comparing the actual SHA-256 digest guarantees every updated APK build immediately
     * deploys the latest `libddnatv-hook.so` even when `versionCode` has not changed.
     */
    fun stageNativeHook(context: Context, root: File, force: Boolean = true): Boolean {
        val target = NativeGuest.hook(root)
        return try {
            val assetSha = context.assets.open(AssetIntegrityChecker.NATIVE_HOOK_ASSET).use { input ->
                AssetIntegrityChecker.sha256Hex(input)
            }
            if (!force && target.isFile) {
                val diskSha = target.inputStream().use { AssetIntegrityChecker.sha256Hex(it) }
                if (diskSha == assetSha) return true
            }
            context.assets.open(AssetIntegrityChecker.NATIVE_HOOK_ASSET).use { input ->
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, ".libddnatv-hook.so.tmp")
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
                tmp.setReadable(true, false)
                tmp.setExecutable(true, false)
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return false
                }
            }
            Log.i(TAG, "Staged updated libddnatv-hook.so (sha256=${assetSha.take(12)}…)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Native hook asset not staged (${e.message})")
            target.isFile
        }
    }

    /**
     * Writes `/etc/droidlinux/root-socket` so guest `droidlinux-root` and `sudo` connect
     * to the active package's [RootSpawner] socket (supports both release and `.debug` builds).
     */
    fun writeRootSocketConfig(context: Context, root: File) {
        val file = File(root, "etc/droidlinux/root-socket")
        file.parentFile?.mkdirs()
        file.writeText(RootSpawner.socketName(context) + "\n")
        file.setReadable(true, false)
    }

    /**
     * Ensures `/etc/machine-id` and `/var/lib/dbus/machine-id` contain a persistent
     * 32-hex-character identifier required by `ubuntu-pro-client` and D-Bus.
     */
    fun ensureMachineId(root: File) {
        val etcMachineId = File(root, "etc/machine-id")
        val existing = runCatching { etcMachineId.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        val validId = if (MACHINE_ID_REGEX.matches(existing)) {
            existing
        } else {
            val generated = UUID.randomUUID().toString().replace("-", "")
            etcMachineId.parentFile?.mkdirs()
            etcMachineId.writeText("$generated\n", Charsets.UTF_8)
            etcMachineId.setReadable(true, false)
            generated
        }
        val dbusMachineId = File(root, "var/lib/dbus/machine-id")
        val dbusExisting = runCatching { dbusMachineId.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        if (dbusExisting != validId) {
            dbusMachineId.parentFile?.mkdirs()
            dbusMachineId.writeText("$validId\n", Charsets.UTF_8)
            dbusMachineId.setReadable(true, false)
        }
    }

    /**
     * Creates readable synthetic files for `/sys` and `/proc` paths that Android 15–17
     * SELinux blocks unprivileged apps from reading (`EACCES`), such as:
     *  - `/sys/firmware/devicetree/base/model` (read by `ubuntu-pro-client`)
     *  - `/proc/1/{environ,cgroup,comm,cmdline}` (container detection)
     *  - `/proc/cmdline`, `/proc/version`, `/proc/stat`, `/proc/uptime`, `/proc/loadavg`,
     *    `/proc/sys/kernel/random/boot_id`
     *
     * Returns only the bind specifications needed for paths that are actually unreadable
     * on the current host kernel, leaving readable kernel files untouched. Works identically
     * in both Native Userland (`DDNATV_BINDS`) and PRoot (`-b`).
     */
    fun buildSelinuxSafeSystemBinds(context: Context): List<String> {
        val dir = stubsDir(context)
        val binds = mutableListOf<String>()

        // 1. /sys/firmware/devicetree/base/model (and /proc/device-tree/model symlink target)
        val modelText = "${Build.MANUFACTURER.orEmpty()} ${Build.MODEL.orEmpty()}".trim()
            .ifEmpty { "Android ARM64 Device" }
        val dtModel = writeStubFile(File(dir, "sys_devicetree_model"), "$modelText\u0000")
        if (isPathBlockedBySelinux("/sys/firmware/devicetree/base/model") ||
            !isHostFileReadable("/sys/firmware/devicetree/base/model")
        ) {
            binds += "${dtModel.path}:/sys/firmware/devicetree/base/model"
            binds += "${dtModel.path}:/proc/device-tree/model"
        }

        // 2. /proc/1/* (Android init is unreadable to apps; container tools & pro inspect /proc/1/environ & cgroup)
        if (!isHostFileReadable("/proc/1/environ") || !isHostFileReadable("/proc/1/cgroup")) {
            val proc1Dir = File(dir, "proc_1").apply { mkdirs() }
            writeStubFile(File(proc1Dir, "environ"), "container=droidlinux\u0000")
            writeStubFile(File(proc1Dir, "cgroup"), "0::/\n")
            writeStubFile(File(proc1Dir, "comm"), "init\n")
            writeStubFile(File(proc1Dir, "cmdline"), "/sbin/init\u0000")
            binds += "${proc1Dir.path}:/proc/1"
        }

        // 3. Individual /proc files restricted by Android SELinux on API 35–37.
        val uname = runCatching { Os.uname() }.getOrNull()
        val release = uname?.release ?: "6.6.0-android"
        val version = uname?.version ?: "#1 SMP PREEMPT"
        val uptimeSec = (SystemClock.elapsedRealtime() / 1000.0)
        val cpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

        if (!isHostFileReadable("/proc/cmdline")) {
            val f = writeStubFile(File(dir, "proc_cmdline"), "androidboot.mode=normal\n")
            binds += "${f.path}:/proc/cmdline"
        }
        if (!isHostFileReadable("/proc/version")) {
            val f = writeStubFile(File(dir, "proc_version"), "Linux version $release (droidlinux@android) $version\n")
            binds += "${f.path}:/proc/version"
        }
        if (!isHostFileReadable("/proc/uptime")) {
            val f = writeStubFile(File(dir, "proc_uptime"), "%.2f %.2f\n".format(java.util.Locale.US, uptimeSec, uptimeSec * cpus))
            binds += "${f.path}:/proc/uptime"
        }
        if (!isHostFileReadable("/proc/loadavg")) {
            val f = writeStubFile(File(dir, "proc_loadavg"), "0.10 0.10 0.10 1/64 100\n")
            binds += "${f.path}:/proc/loadavg"
        }
        if (!isHostFileReadable("/proc/stat")) {
            val statBody = buildString {
                append("cpu  100 0 100 10000 0 0 0 0 0 0\n")
                for (i in 0 until cpus) {
                    append("cpu").append(i).append(" 10 0 10 1000 0 0 0 0 0 0\n")
                }
                append("intr 0\nctxt 1000\nbtime 1700000000\nprocesses 100\nprocs_running 1\nprocs_blocked 0\n")
            }
            val f = writeStubFile(File(dir, "proc_stat"), statBody)
            binds += "${f.path}:/proc/stat"
        }
        if (!isHostFileReadable("/proc/sys/kernel/random/boot_id")) {
            val bootIdFile = File(dir, "proc_boot_id")
            if (!bootIdFile.isFile) {
                writeStubFile(bootIdFile, "${UUID.randomUUID()}\n")
            }
            binds += "${bootIdFile.path}:/proc/sys/kernel/random/boot_id"
        }

        return binds
    }

    /**
     * Default host-to-guest bind specifications used by Native Userland and PRoot.
     * Includes SELinux-safe `/sys` and `/proc` stand-ins so `ubuntu-pro-client` (`pro`),
     * `uptime`, `htop`, and container detectors never fail with `EACCES`.
     */
    fun defaultBinds(context: Context): List<String> {
        val binds = mutableListOf(
            "/dev:/dev",
            "/proc:/proc",
            "/sys:/sys",
            "${tmpDir(context).path}:/tmp",
        )
        binds += buildSelinuxSafeSystemBinds(context)
        return binds
    }

    private fun writeStubFile(file: File, content: String): File {
        file.parentFile?.mkdirs()
        if (!file.isFile || runCatching { file.readText(Charsets.UTF_8) != content }.getOrDefault(true)) {
            file.writeText(content, Charsets.UTF_8)
            file.setReadable(true, false)
        }
        return file
    }

    private fun isHostFileReadable(path: String): Boolean = runCatching {
        FileInputStream(path).use { it.read() }
        true
    }.getOrDefault(false)

    private fun isPathBlockedBySelinux(path: String): Boolean {
        return try {
            Os.access(path, OsConstants.R_OK)
            false
        } catch (e: ErrnoException) {
            e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM
        } catch (_: Exception) {
            false
        }
    }

    private val MACHINE_ID_REGEX = Regex("^[0-9a-f]{32}$")

    private fun extractTarEntry(root: File, entry: TarArchiveEntry, tarStream: TarArchiveInputStream) {
        val cleanName = entry.name.removePrefix("./").removePrefix("/")
        if (cleanName.isEmpty() || cleanName == ".") return

        val dest = File(root, cleanName)
        val canonicalRoot = root.canonicalPath
        val canonicalParent = dest.parentFile?.canonicalPath ?: canonicalRoot
        val insideRoot = canonicalParent == canonicalRoot ||
            canonicalParent.startsWith("$canonicalRoot${File.separator}")
        if (!insideRoot) {
            throw IOException("Blocked tar path traversal outside rootfs: ${entry.name}")
        }

        when {
            entry.isDirectory -> {
                dest.mkdirs()
                applyModeBestEffort(dest, entry.mode)
            }
            entry.isSymbolicLink -> {
                dest.parentFile?.mkdirs()
                if (dest.exists() || isSymlink(dest)) dest.delete()
                runCatching { Os.symlink(entry.linkName, dest.path) }
            }
            entry.isLink -> {
                // Emulate hardlinks via relative symlinks or copy (Android F2FS/sdcardfs may block link()).
                val linkTarget = File(root, entry.linkName.removePrefix("./").removePrefix("/"))
                dest.parentFile?.mkdirs()
                if (dest.exists() || isSymlink(dest)) dest.delete()
                val linked = runCatching { Os.link(linkTarget.path, dest.path); true }.getOrDefault(false)
                if (!linked && linkTarget.isFile) {
                    linkTarget.copyTo(dest, overwrite = true)
                    applyModeBestEffort(dest, entry.mode)
                }
            }
            entry.isFile -> {
                dest.parentFile?.mkdirs()
                if (dest.exists() || isSymlink(dest)) dest.delete()
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = tarStream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                applyModeBestEffort(dest, entry.mode)
            }
            else -> {
                // Skip device nodes / FIFOs inside unrooted app storage.
            }
        }
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { Os.lstat(file.path).st_mode and 0xf000 == 0xa000 }.getOrDefault(false)

    private fun applyModeBestEffort(file: File, mode: Int) {
        val permBits = mode and 0x1ff
        if (permBits != 0) {
            runCatching { Os.chmod(file.path, permBits) }
        }
    }

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0) bytesRead++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }
}
