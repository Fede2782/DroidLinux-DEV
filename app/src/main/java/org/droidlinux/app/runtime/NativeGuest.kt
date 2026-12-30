/*
 * DroidLinux - Native guest userland launcher (libddexec.so + libddnatv-hook.so).
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * app/src/main/java/com/droiddeck/launcher/runtime/NativeGuest.kt,
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Runs glibc arm64 Linux binaries directly on Android without PRoot ptrace overhead:
 * - libddexec.so (packaged in jniLibs) maps the guest's ld-linux-aarch64.so.1 to satisfy
 *   Android targetSdk >= 29 noexec restrictions.
 * - libddnatv-hook.so (LD_PRELOAD) translates rootfs paths, bind mounts, real user identity
 *   (DL_USER / DL_HOME / DL_GECOS), supplementary groups, and seccomp-blocked syscalls.
 * - ElfSeccompPatch patches ld.so and libc.so.6 call sites executed before preload runs.
 */
object NativeGuest {
    private const val TAG = "NativeGuest"
    const val HOOK = "usr/lib/libddnatv-hook.so"
    private const val RUNPATH_CONF = "etc/ld.so.conf.d/zz-droidlinux-native.conf"
    private const val RUNPATH_STAMP = "etc/droidlinux/native-runpath-signature"
    private const val RELINK_STAMP = "etc/droidlinux/native-symlinks"
    private const val PRELOAD_FILE = "etc/droidlinux/native-preload"

    private val LIB_DIRS = listOf(
        "usr/lib",
        "usr/lib/aarch64-linux-gnu",
        "usr/local/lib",
        "usr/lib/systemd",
    )
    private val SCAN_DIRS = listOf("usr/lib", "usr/local/lib", "opt")
    private val HOST_LINK_TARGETS = listOf(
        "/proc", "/dev", "/sys", "/sdcard", "/storage", "/data",
        "/system", "/vendor", "/apex", "/system_ext", "/product",
        "/odm", "/linkerconfig", "/mnt",
    )
    private val RELINK_SKIP_DIRS = setOf(
        listOf("proc"),
        listOf("sys"),
        listOf("dev"),
        listOf("run"),
        listOf("var", "cache"),
    )

    @Volatile
    var execLoader: String? = null
        internal set

    @Volatile
    var sessionMode: Boolean? = null

    fun init(context: Context) {
        val candidate = File(context.applicationInfo.nativeLibraryDir, "libddexec.so")
        execLoader = if (Build.VERSION.SDK_INT >= 29 && candidate.isFile) candidate.path else null
    }

    fun stableExecLoader(context: Context): String? {
        val target = execLoader ?: return null
        val link = File(context.filesDir, "libddexec.so")
        return try {
            val current = runCatching { Os.readlink(link.path) }.getOrNull()
            if (current != target) {
                link.delete()
                Os.symlink(target, link.path)
            }
            link.path
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create stable symlink for libddexec.so", e)
            null
        }
    }

    fun hook(root: File): File = File(root, HOOK)

    fun loader(root: File): File? =
        listOf("usr/lib/ld-linux-aarch64.so.1", "lib/ld-linux-aarch64.so.1")
            .map { File(root, it) }
            .firstOrNull { it.exists() }

    fun available(root: File): Boolean = hook(root).isFile && loader(root) != null

    fun enabled(context: Context): Boolean =
        LinuxRuntime.executionEngine(context) == ExecutionEngine.NATIVE &&
            available(LinuxRuntime.rootDir(context))

    fun forSession(context: Context): Boolean = sessionMode ?: enabled(context)

    fun libraryPath(root: File): String = LIB_DIRS.joinToString(":") { File(root, it).path }

    fun preloadList(root: File): List<String> {
        val file = File(root, PRELOAD_FILE)
        if (!file.isFile) return emptyList()
        return file.readLines()
            .map { it.trim() }
            .filter { it.startsWith("/") && File(root, it.removePrefix("/")).isFile }
    }

    fun execPrefix(path: String): List<String> = execLoader?.let { listOf(it, path) }.orEmpty()

    fun command(
        root: File,
        program: String,
        args: List<String>,
        libraryPath: String = libraryPath(root),
    ): List<String> {
        val ld = checkNotNull(loader(root)) { "No glibc loader found in ${root.path}" }
        val host = File(root, program.removePrefix("/"))
        val launch = listOf(ld.path, "--library-path", libraryPath, "--argv0", host.name, host.path) + args
        return execPrefix(ld.path) + launch
    }

    /**
     * Builds the environment for a native guest process.
     * When [asRoot] is false (the default for the desktop session), configures real non-root user
     * mode (`DDNATV_USER=app`, `DL_USER`, `DL_HOME`, `DL_GECOS`, `DL_SHELL`) rather than root.
     */
    fun sessionEnvironment(
        root: File,
        binds: List<String>,
        program: String,
        user: GuestUserIdentity? = null,
        asRoot: Boolean = false,
        hostname: String = "droidlinux",
        extraPreload: List<String> = emptyList(),
    ): Map<String, String> {
        val preload = (preloadList(root) + extraPreload).distinct()
        val hostPreload = (preload.map { File(root, it.removePrefix("/")).path } + hook(root).path)
            .joinToString(":")
        val env = linkedMapOf<String, String>()
        env["DDNATV_ROOT"] = root.path
        execLoader?.takeIf { it.isNotEmpty() }?.let { env["DDNATV_EXEC"] = it }
        env["DDNATV_REAL_EXE"] = File(root, program.removePrefix("/")).path
        if (hostname.isNotBlank()) env["DDNATV_HOSTNAME"] = hostname
        if (binds.isNotEmpty()) {
            env["DDNATV_BINDS"] = binds.joinToString("|") { if (it.contains(':')) it else "$it:$it" }
        }
        if (preload.isNotEmpty()) env["DDNATV_PRELOAD"] = preload.joinToString(":")
        env["LD_PRELOAD"] = hostPreload

        if (user != null) {
            env["DL_USER"] = user.username
            env["DL_HOME"] = user.homeDir
            env["DL_GECOS"] = user.fullName
            env["DL_SHELL"] = user.shell
        }
        if (!asRoot && user != null) {
            env["DDNATV_USER"] = "app"
            env["USER"] = user.username
            env["LOGNAME"] = user.username
            env["HOME"] = user.homeDir
            env["SHELL"] = user.shell
        } else {
            env["USER"] = "root"
            env["LOGNAME"] = "root"
            env["HOME"] = "/root"
        }
        return env
    }

    fun processBuilder(
        root: File,
        binds: List<String>,
        guestArgv: List<String>,
        cwd: String,
        user: GuestUserIdentity? = null,
        asRoot: Boolean = false,
        hostname: String = "droidlinux",
    ): ProcessBuilder {
        val parsedBinds = binds.map { BindMount.parse(it) }
        val workDir = File(LinuxRuntime.hostPath(parsedBinds, root.path, cwd))
            .takeIf { it.isDirectory } ?: root
        return ProcessBuilder(command(root, guestArgv.first(), guestArgv.drop(1)))
            .directory(workDir)
            .also { builder ->
                builder.environment().apply {
                    remove("LD_AUDIT")
                    putAll(sessionEnvironment(root, binds, guestArgv.first(), user, asRoot, hostname))
                }
            }
    }

    @Synchronized
    fun prepare(root: File, runtimeStamp: String = "v1"): PrepareReport {
        val relinked = relinkAbsoluteSymlinks(root, runtimeStamp)
        val patched = patchForSeccomp(root)
        prepareNameService(root)
        val runpathDirs = syncLibraryDirs(root)
        return PrepareReport(relinkedSymlinks = relinked, patchedSeccompSites = patched, runpathDirs = runpathDirs)
    }

    data class PrepareReport(
        val relinkedSymlinks: Int,
        val patchedSeccompSites: Int,
        val runpathDirs: Int,
    )

    fun patchForSeccomp(root: File): Int =
        listOf(
            "usr/lib/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/libc.so.6",
            "usr/lib/libc.so.6",
        )
            .map { File(root, it) }
            .filter { it.exists() }
            .distinctBy { it.canonicalPath }
            .sumOf { file ->
                runCatching { ElfSeccompPatch.patchFile(file) }.getOrElse {
                    Log.e(TAG, "Failed to seccomp-patch ${file.path}", it)
                    0
                }
            }

    internal fun prepareNameService(root: File) {
        val hookPath = hook(root).toPath()
        if (!Files.isRegularFile(hookPath)) return
        val module = hookPath.resolveSibling("libnss_droidlinux_android.so.2")
        val relative = module.parent.relativize(hookPath)
        runCatching {
            if (Files.isSymbolicLink(module) && Files.readSymbolicLink(module) == relative) return
            Files.createDirectories(module.parent)
            val staged = module.resolveSibling(".${module.fileName}.staged")
            Files.deleteIfExists(staged)
            try {
                Files.createSymbolicLink(staged, relative)
                Files.move(staged, module, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(staged)
            }
        }
    }

    fun syncLibraryDirs(root: File): Int {
        includeRunpathConf(root)
        val conf = File(root, RUNPATH_CONF)
        val signature = listOf(
            "var/lib/dpkg/status",
            "usr/lib",
            "usr/local/lib",
            "usr/lib/aarch64-linux-gnu",
        ).joinToString(",") { File(root, it).lastModified().toString() } + "," + (conf.parentFile?.list()?.size ?: 0)
        val stamp = File(root, RUNPATH_STAMP)
        if (conf.isFile && stamp.isFile && stamp.readText() == signature) {
            return conf.readLines().count { it.isNotBlank() }
        }
        val dirs = sortedSetOf<String>()
        for (name in SCAN_DIRS) {
            val base = File(root, name)
            if (!base.isDirectory) continue
            base.walkTopDown().maxDepth(6)
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && ".so" in it.name }
                .forEach { file ->
                    runCatching { ElfRunpath.read(file) }.getOrNull()?.let { dirs.addAll(it) }
                }
        }
        val kept = dirs.filter { it.startsWith("/usr") || it.startsWith("/lib") || it.startsWith("/opt") }
        conf.parentFile?.mkdirs()
        conf.writeText(if (kept.isEmpty()) "" else kept.joinToString("\n", postfix = "\n"))
        stamp.parentFile?.mkdirs()
        stamp.writeText(signature)
        return kept.size
    }

    private fun includeRunpathConf(root: File) {
        val ldConf = File(root, "etc/ld.so.conf")
        val text = if (ldConf.isFile) ldConf.readText() else ""
        if (ldConfIncludes(text, "/$RUNPATH_CONF")) return
        ldConf.parentFile?.mkdirs()
        ldConf.writeText(
            text + (if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + "include /$RUNPATH_CONF\n"
        )
    }

    internal fun ldConfIncludes(text: String, file: String): Boolean {
        val targetDir = Paths.get(file.substringBeforeLast('/'))
        val targetName = Paths.get(file.substringAfterLast('/'))
        return text.lineSequence()
            .map { it.substringBefore('#').trim() }
            .filter { it.length > 8 && it.startsWith("include") && it[7].isWhitespace() }
            .flatMap { it.substring(8).trim().split(Regex("\\s+")).asSequence() }
            .map { if (it.startsWith("/")) it else "/etc/$it" }
            .any { pattern ->
                val slash = pattern.lastIndexOf('/')
                if (slash <= 0) return@any false
                val dir = pattern.substring(0, slash)
                val name = pattern.substring(slash + 1).replace("{", "\\{").replace("}", "\\}")
                dir.none { it in "*?[" } &&
                    Paths.get(dir).normalize() == targetDir &&
                    runCatching {
                        FileSystems.getDefault().getPathMatcher("glob:$name").matches(targetName)
                    }.getOrDefault(false)
            }
    }

    internal fun shouldSkipRelinkDir(relative: Path): Boolean {
        val count = relative.nameCount
        if (count == 0) return false
        val parts = List(count) { relative.getName(it).toString() }
        if (parts in RELINK_SKIP_DIRS) return true
        // Skip per-user caches inside /home/<user>/.cache
        if (parts.size == 3 && parts[0] == "home" && parts[2] == ".cache") return true
        return false
    }

    /**
     * Rewrites absolute guest symlinks into relative links so both the kernel (ld.so)
     * and the preload hook resolve them inside the rootfs without root/chroot.
     */
    fun relinkAbsoluteSymlinks(root: File, stampValue: String = "v1"): Int {
        val stamp = File(root, RELINK_STAMP)
        if (stamp.isFile && stamp.readText() == stampValue) return 0
        val rootPath = root.toPath()
        var rewritten = 0
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != rootPath && shouldSkipRelinkDir(rootPath.relativize(dir))) {
                    return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    try {
                        val target = Files.readSymbolicLink(file).toString()
                        val isHostTarget = HOST_LINK_TARGETS.any { target == it || target.startsWith("$it/") }
                        if (target.startsWith("/") && !isHostTarget && !target.startsWith(root.path)) {
                            val relative = file.parent.relativize(rootPath.resolve(target.removePrefix("/")))
                            val temp = file.resolveSibling(".relink-${file.fileName}")
                            Files.deleteIfExists(temp)
                            Files.createSymbolicLink(temp, relative)
                            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                            rewritten++
                        }
                    } catch (_: IOException) {
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        stamp.parentFile?.mkdirs()
        stamp.writeText(stampValue)
        return rewritten
    }

    fun invalidateRelinkStamp(root: File) {
        File(root, RELINK_STAMP).delete()
    }
}
