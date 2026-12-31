// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Configures and launches Ubuntu 26.04 LTS arm64 programs natively on Android
 * (via `libddexec.so` + glibc `ld-linux-aarch64.so.1` + `libddnatv-hook.so`),
 * with clean fallback support for PRoot when selected in Settings.
 */
object NativeGuest {
    private const val TAG = "NativeGuest"
    const val HOOK_REL_PATH = "usr/lib/libddnatv-hook.so"
    const val DEFAULT_PATH =
        "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:/usr/local/games"

    private val LIB_DIRS = listOf(
        "usr/lib",
        "usr/lib/aarch64-linux-gnu",
        "usr/local/lib",
        "usr/lib/systemd",
    )

    private val HOST_LINK_PREFIXES = listOf(
        "/proc", "/dev", "/sys", "/sdcard", "/storage", "/data",
        "/system", "/vendor", "/apex", "/system_ext", "/product",
        "/odm", "/linkerconfig", "/mnt",
    )

    private val RELINK_SKIP_DIRS = setOf(
        listOf("proc"),
        listOf("sys"),
        listOf("dev"),
        listOf("var", "cache"),
        listOf("tmp"),
    )

    private const val RUNPATH_CONF = "etc/ld.so.conf.d/zz-droidlinux-native.conf"
    private const val RUNPATH_STAMP = "etc/droidlinux/native-runpath-signature"
    private const val RELINK_STAMP = "etc/droidlinux/native-symlinks-signature"

    /** Path to `libddexec.so` inside nativeLibraryDir (required on Android 10+ / targetSdk >= 29). */
    @Volatile
    var execLoaderPath: String? = null
        private set

    fun init(context: Context) {
        val candidate = File(context.applicationInfo.nativeLibraryDir, "libddexec.so")
        execLoaderPath = if (Build.VERSION.SDK_INT >= 29 && candidate.isFile) {
            candidate.path
        } else {
            null
        }
    }

    fun hook(root: File): File = File(root, HOOK_REL_PATH)

    fun loader(root: File): File? = listOf(
        "usr/lib/ld-linux-aarch64.so.1",
        "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
        "lib/ld-linux-aarch64.so.1",
    ).map { File(root, it) }.firstOrNull { it.exists() }

    fun isAvailable(root: File): Boolean = hook(root).isFile && loader(root) != null

    fun isProotAvailable(context: Context): Boolean =
        LinuxRuntime.prootBinary(context).isFile && LinuxRuntime.prootLoader(context).isFile

    /** True when the session should run via Native Userland rather than PRoot. */
    fun shouldUseNative(context: Context, root: File = LinuxRuntime.rootDir(context)): Boolean {
        val preference = DroidLinuxPrefs.executionEngine(context)
        if (preference == ExecutionEngine.PROOT && isProotAvailable(context)) {
            return false
        }
        return isAvailable(root)
    }

    fun libraryPath(root: File): String =
        LIB_DIRS.joinToString(":") { File(root, it).path }

    /**
     * Prepares an extracted rootfs for Native Userland execution:
     * 1. Converts absolute guest symlinks to relative symlinks so the kernel and ld.so resolve them cleanly.
     * 2. Patches Android seccomp-blocked syscall & termios2 sites in `ld.so` and `libc.so.6`.
     * 3. Stages the `libnss_droiddeck_android.so.2` NSS module symlink pointing to `libddnatv-hook.so`
     *    and ensures [GuestNameService] + [GuestDnsServer] are active for DNS resolution.
     * 4. Mirrors library `DT_RUNPATH` directories into `/etc/ld.so.conf.d/`.
     */
    @Synchronized
    fun prepare(root: File) {
        val relinked = relinkAbsoluteSymlinks(root)
        if (relinked > 0) {
            Log.i(TAG, "Rewrote $relinked absolute guest symlinks to relative paths")
        }

        val patched = patchSeccompBinaries(root)
        if (patched > 0) {
            Log.i(TAG, "Patched $patched seccomp/termios2 instruction sites in ld.so and libc.so.6")
        }

        prepareNameService(root)
        GuestNameService.ensureStarted(root)
        GuestDnsServer.ensureStarted(root)
        LinuxRuntime.ensureMachineId(root)
        // Mirror Ubuntu language-pack .mo catalogs into /usr/share/locale/ so both glibc
        // gettext and Python/Qt tools find installed translations immediately.
        SystemEnvironmentSync.linkLangpackCatalogs(root)
        syncLibraryDirs(root)
    }

    /**
     * Stages `usr/lib/libnss_droiddeck_android.so.2 -> libddnatv-hook.so` so glibc's NSS
     * loader routes host resolution through `libddnatv-hook.so` + [GuestNameService].
     */
    internal fun prepareNameService(root: File) {
        val hookPath = hook(root).toPath()
        if (!Files.isRegularFile(hookPath)) return
        val nssModule = hookPath.resolveSibling("libnss_droiddeck_android.so.2")
        val relative = nssModule.parent.relativize(hookPath)
        runCatching {
            if (Files.isSymbolicLink(nssModule) && Files.readSymbolicLink(nssModule) == relative) return
            val staged = nssModule.resolveSibling(".${nssModule.fileName}.staged")
            Files.deleteIfExists(staged)
            try {
                Files.createSymbolicLink(staged, relative)
                Files.move(staged, nssModule, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(staged)
            }
        }.onFailure { err ->
            Log.w(TAG, "Could not stage ${nssModule.fileName}: ${err.message}")
        }
    }

    /**
     * Resolves a POSIX locale guaranteed to exist as an unpacked directory under
     * `<root>/usr/lib/locale/` (which glibc requires when `LOCPATH` is set in Native Userland),
     * preventing `bash: warning: setlocale: ...: No such file or directory`.
     */
    internal fun resolveAvailableNativeLocale(root: File, desiredPosixLocale: String): String {
        val localeDir = File(root, "usr/lib/locale")
        fun hasUnpacked(posix: String): Boolean {
            val base = posix.substringBefore('.')
            val candidates = listOf(posix, "$base.utf8", "$base.UTF-8", base)
            return candidates.any { File(localeDir, "$it/LC_CTYPE").isFile }
        }
        return when {
            hasUnpacked(desiredPosixLocale) -> desiredPosixLocale
            hasUnpacked("en_US.UTF-8") -> "en_US.UTF-8"
            hasUnpacked("C.UTF-8") -> "C.UTF-8"
            else -> "C.UTF-8"
        }
    }

    /**
     * Patches `ld-linux-aarch64.so.1` and `libc.so.6` via [ElfSeccompPatch].
     */
    fun patchSeccompBinaries(root: File): Int {
        val candidates = listOf(
            "usr/lib/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
            "usr/lib/aarch64-linux-gnu/libc.so.6",
            "usr/lib/libc.so.6",
        ).map { File(root, it) }
            .filter { it.exists() }
            .distinctBy { it.canonicalPath }

        return candidates.sumOf { file ->
            runCatching { ElfSeccompPatch.patchFile(file) }.getOrElse { err ->
                Log.e(TAG, "Failed to seccomp-patch ${file.path}", err)
                0
            }
        }
    }

    /**
     * Builds the host command line to execute [guestProgram] (absolute guest path)
     * with [guestArgs] using Native Userland (`libddexec.so` + glibc loader).
     */
    fun buildNativeCommand(root: File, guestProgram: String, guestArgs: List<String>): List<String> {
        val ldSo = checkNotNull(loader(root)) { "glibc dynamic linker not found in ${root.path}" }
        val hostBinary = resolveGuestExecutable(root, guestProgram)
        val loaderInvocation = listOf(
            ldSo.path,
            "--library-path",
            libraryPath(root),
            "--argv0",
            File(guestProgram).name,
            hostBinary.path,
        ) + guestArgs

        val execPrefix = execLoaderPath?.let { listOf(it, ldSo.path) }.orEmpty()
        return execPrefix + loaderInvocation
    }

    /**
     * Builds the host environment map for a Native Userland guest process.
     *
     * @param asRoot When false (normal terminal/session), sets `DDNATV_USER=app` and exports
     *   `DL_USER`/`DL_HOME`/`DL_GECOS` so generalized `identity.c` presents the real user account.
     *   When true (elevated `RootSpawner` / `sudo` / `pro attach`), runs with fake UID 0.
     */
    fun buildNativeEnvironment(
        context: Context,
        root: File,
        guestProgram: String,
        asRoot: Boolean,
        binds: List<String> = LinuxRuntime.defaultBinds(context),
        extraEnv: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val username = DroidLinuxPrefs.username(context)
        val homeDir = if (asRoot) "/root" else "/home/$username"
        val fullName = DroidLinuxPrefs.fullName(context)
        val hostname = DroidLinuxPrefs.hostname(context)
        val hostBinary = resolveGuestExecutable(root, guestProgram)
        val localeCfg = SystemEnvironmentSync.resolveHostConfig(context)
        // Internal background maintenance (asRoot without caller LANG) uses C.UTF-8 so
        // apt/dpkg/locale-gen never emit Perl locale warnings before the target locale
        // is generated. Interactive user shells and interactive `sudo` leave LC_ALL unset
        // and export LANG + LANGUAGE from the unpacked locale so every LC_* category and
        // GNU gettext catalog uses the chosen language cleanly.
        val isInteractiveSudo = asRoot && !extraEnv["LANG"].isNullOrBlank()
        val desiredLang = when {
            isInteractiveSudo -> extraEnv["LANG"]!!
            asRoot -> "C.UTF-8"
            else -> localeCfg.posixLocale
        }
        val effectiveLang = resolveAvailableNativeLocale(root, desiredLang)
        val effectiveLanguage = when {
            isInteractiveSudo -> extraEnv["LANGUAGE"]?.takeIf { it.isNotBlank() } ?: localeCfg.languageEnv
            asRoot -> "C"
            else -> localeCfg.languageEnv
        }
        val sessionId = GuestWorkers.currentSessionId()

        val env = linkedMapOf(
            "DDNATV_ROOT" to root.path,
            "DDNATV_EXEC" to execLoaderPath.orEmpty(),
            "DDNATV_REAL_EXE" to hostBinary.path,
            "DDNATV_LIBRARY_PATH" to libraryPath(root),
            "DDNATV_HOSTNAME" to hostname,
            "DDNATV_BINDS" to binds.joinToString("|"),
            "LD_PRELOAD" to hook(root).path,
            "DD_SPAWN" to GuestWorkers.socketName(context),
            "DD_SPAWN_SESSION" to if (sessionId > 0) sessionId.toString() else "",
            // Hand off long-lived daemons proactively while keeping interactive shells, sudo,
            // apt, and dpkg attached to the caller's controlling PTY (/dev/tty); hook/handoff.c
            // still automatically hands off children under Android's 32-process pressure limit.
            "DD_HANDOFF" to "dbus-daemon",
            "DROIDLINUX_ROOT_SOCKET" to RootSpawner.socketName(context),
            "DL_USER" to username,
            "DL_HOME" to "/home/$username",
            "DL_GECOS" to fullName,
            "USER" to if (asRoot) "root" else username,
            "LOGNAME" to if (asRoot) "root" else username,
            "HOME" to homeDir,
            "SHELL" to "/bin/bash",
            "TERM" to "xterm-256color",
            "LANG" to effectiveLang,
            "LANGUAGE" to effectiveLanguage,
            "TZ" to localeCfg.timezoneId,
            "XKB_DEFAULT_LAYOUT" to localeCfg.xkbLayout,
            "XKB_DEFAULT_VARIANT" to localeCfg.xkbVariant,
            "PATH" to DEFAULT_PATH,
        )

        if (!asRoot) {
            env["DDNATV_USER"] = "app"
        }

        env.putAll(extraEnv)
        // Re-apply resolved locale after extraEnv so interactive `sudo` never inherits an
        // unavailable LANG or stale LC_ALL=C.UTF-8 that disables GNU gettext translations.
        env["LANG"] = effectiveLang
        env["LANGUAGE"] = effectiveLanguage
        if (asRoot && !isInteractiveSudo) {
            env["LC_ALL"] = "C.UTF-8"
        } else if (env["LC_ALL"].isNullOrBlank() || env["LC_ALL"] == "C.UTF-8") {
            env.remove("LC_ALL")
        } else {
            env["LC_ALL"] = resolveAvailableNativeLocale(root, env["LC_ALL"]!!)
        }
        return env.filterValues { it.isNotEmpty() }
    }

    /**
     * Builds the host command line and environment for optional PRoot fallback execution.
     */
    fun buildProotLaunch(
        context: Context,
        root: File,
        guestArgv: List<String>,
        cwd: String,
        asRoot: Boolean,
        extraEnv: Map<String, String> = emptyMap(),
    ): Pair<List<String>, Map<String, String>> {
        val username = DroidLinuxPrefs.username(context)
        val homeDir = if (asRoot) "/root" else "/home/$username"
        val localeCfg = SystemEnvironmentSync.resolveHostConfig(context)
        val cmd = mutableListOf(
            LinuxRuntime.prootBinary(context).path,
            "--link2symlink",
            "-r", root.path,
            "-w", cwd,
        )
        if (asRoot) {
            cmd.add("-0")
        } else {
            cmd.addAll(listOf("-i", "1000:1000"))
        }
        LinuxRuntime.defaultBinds(context).forEach { bind ->
            cmd.add("-b")
            cmd.add(bind)
        }
        cmd.addAll(guestArgv)

        val isInteractiveSudo = asRoot && !extraEnv["LANG"].isNullOrBlank()
        val effectiveLang = when {
            isInteractiveSudo -> extraEnv["LANG"]!!
            asRoot -> "C.UTF-8"
            else -> localeCfg.posixLocale
        }
        val effectiveLanguage = when {
            isInteractiveSudo -> extraEnv["LANGUAGE"]?.takeIf { it.isNotBlank() } ?: localeCfg.languageEnv
            asRoot -> "C"
            else -> localeCfg.languageEnv
        }
        val env = linkedMapOf(
            "PROOT_LOADER" to LinuxRuntime.prootLoader(context).path,
            "PROOT_TMP_DIR" to LinuxRuntime.tmpDir(context).path,
            "DROIDLINUX_ROOT_SOCKET" to RootSpawner.socketName(context),
            "USER" to if (asRoot) "root" else username,
            "LOGNAME" to if (asRoot) "root" else username,
            "HOME" to homeDir,
            "SHELL" to "/bin/bash",
            "TERM" to "xterm-256color",
            "LANG" to effectiveLang,
            "LANGUAGE" to effectiveLanguage,
            "TZ" to localeCfg.timezoneId,
            "XKB_DEFAULT_LAYOUT" to localeCfg.xkbLayout,
            "XKB_DEFAULT_VARIANT" to localeCfg.xkbVariant,
            "PATH" to DEFAULT_PATH,
        )
        env.putAll(extraEnv)
        env["LANG"] = effectiveLang
        env["LANGUAGE"] = effectiveLanguage
        if (asRoot && !isInteractiveSudo) {
            env["LC_ALL"] = "C.UTF-8"
        } else if (env["LC_ALL"].isNullOrBlank() || env["LC_ALL"] == "C.UTF-8") {
            env.remove("LC_ALL")
        }
        return cmd to env.filterValues { it.isNotEmpty() }
    }

    /**
     * Resolves a guest executable path (following guest-relative symlinks inside [root])
     * to a concrete host [File].
     */
    fun resolveGuestExecutable(root: File, guestPath: String): File {
        val direct = File(root, guestPath.removePrefix("/"))
        return try {
            direct.canonicalFile.takeIf { it.isFile } ?: direct
        } catch (_: IOException) {
            direct
        }
    }

    /**
     * Rewrites absolute guest symlinks (e.g. `/usr/bin/sh -> /bin/dash`) into relative symlinks
     * so both Native Userland and PRoot resolve them identically inside [root].
     *
     * Keyed on `var/lib/dpkg/status` modification time + size so newly installed APT packages
     * automatically have their absolute symlinks relinked on the next [prepare] pass.
     */
    fun relinkAbsoluteSymlinks(root: File): Int {
        val stamp = File(root, RELINK_STAMP)
        val dpkgStatus = File(root, "var/lib/dpkg/status")
        val signature = "${dpkgStatus.lastModified()}:${dpkgStatus.length()}"
        if (stamp.isFile && runCatching { stamp.readText().trim() == signature }.getOrDefault(false)) {
            return 0
        }

        val rootPath = root.toPath()
        var rewritten = 0

        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != rootPath) {
                    val rel = rootPath.relativize(dir)
                    val parts = List(rel.nameCount) { rel.getName(it).toString() }
                    if (parts in RELINK_SKIP_DIRS) return FileVisitResult.SKIP_SUBTREE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                runCatching {
                    val target = Files.readSymbolicLink(file).toString()
                    val isHostTarget = HOST_LINK_PREFIXES.any { target == it || target.startsWith("$it/") }
                    if (target.startsWith("/") && !isHostTarget && !target.startsWith(root.path)) {
                        val relative = file.parent.relativize(rootPath.resolve(target.removePrefix("/")))
                        val staged = file.resolveSibling(".relink-${file.fileName}")
                        Files.deleteIfExists(staged)
                        Files.createSymbolicLink(staged, relative)
                        Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING)
                        rewritten++
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                FileVisitResult.CONTINUE
        })

        stamp.parentFile?.mkdirs()
        stamp.writeText("$signature\n")
        return rewritten
    }

    /**
     * Scans shared libraries in [root] for `DT_RUNPATH`/`DT_RPATH` directories and lists them
     * in `/etc/ld.so.conf.d/zz-droidlinux-native.conf` so ld.so finds them under Native Userland.
     */
    fun syncLibraryDirs(root: File) {
        ensureLdConfIncludesCustomDir(root)

        val conf = File(root, RUNPATH_CONF)
        val stamp = File(root, RUNPATH_STAMP)
        val signature = listOf("var/lib/dpkg/status", "usr/lib", "usr/local/lib", "usr/lib/aarch64-linux-gnu")
            .joinToString(",") { File(root, it).lastModified().toString() }

        if (conf.isFile && stamp.isFile && runCatching { stamp.readText() == signature }.getOrDefault(false)) {
            return
        }

        val discovered = sortedSetOf<String>()
        for (dirName in listOf("usr/lib", "usr/local/lib", "opt")) {
            val base = File(root, dirName)
            if (!base.isDirectory) continue
            base.walkTopDown()
                .maxDepth(6)
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && ".so" in it.name }
                .forEach { file ->
                    runCatching { ElfRunpath.read(file) }.getOrNull()?.let { discovered.addAll(it) }
                }
        }

        val kept = discovered.filter { it.startsWith("/usr") || it.startsWith("/lib") || it.startsWith("/opt") }
        conf.parentFile?.mkdirs()
        conf.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
        stamp.parentFile?.mkdirs()
        stamp.writeText(signature)
    }

    private fun ensureLdConfIncludesCustomDir(root: File) {
        val ldConf = File(root, "etc/ld.so.conf")
        val existing = if (ldConf.isFile) ldConf.readText() else ""
        if (existing.contains("/$RUNPATH_CONF") || existing.contains("ld.so.conf.d/*.conf")) return
        ldConf.parentFile?.mkdirs()
        val suffix = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
        ldConf.writeText(existing + suffix + "include /$RUNPATH_CONF\n")
    }
}
