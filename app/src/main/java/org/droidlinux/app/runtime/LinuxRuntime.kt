/*
 * DroidLinux - Guest runtime paths, bind mount resolution, and PRoot fallback command builder.
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import android.content.Context
import org.droidlinux.app.prefs.SetupPrefs
import java.io.File

enum class ExecutionEngine(val key: String) {
    NATIVE("native"),
    PROOT("proot");

    companion object {
        fun fromKey(key: String?): ExecutionEngine =
            entries.firstOrNull { it.key == key } ?: NATIVE
    }
}

data class BindMount(val source: String, val target: String) {
    fun spec(): String = if (source == target) source else "$source:$target"

    companion object {
        fun parse(spec: String): BindMount {
            val idx = spec.indexOf(':')
            return if (idx < 0) {
                BindMount(spec, spec)
            } else {
                BindMount(spec.substring(0, idx), spec.substring(idx + 1))
            }
        }
    }
}

object LinuxRuntime {
    private const val ROOTFS_DIR = "rootfs"
    private const val PROOT_TMP_DIR = "proot-tmp"
    private const val PROOT_BIN = "libproot.so"
    private const val PROOT_LOADER_BIN = "libproot-loader.so"
    private const val FASTPATH_LIB = "usr/lib/libddfastpath.so"

    @Volatile
    private var activeBinds: List<String> = emptyList()

    fun rootDir(context: Context): File = File(context.filesDir, ROOTFS_DIR)

    fun isInstalled(context: Context): Boolean = isRootInstalled(rootDir(context))

    fun isRootInstalled(root: File): Boolean =
        File(root, "etc/os-release").isFile && File(root, "bin/bash").exists()

    fun executionEngine(context: Context): ExecutionEngine =
        ExecutionEngine.fromKey(SetupPrefs(context).getExecutionEngine())

    fun prootBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, PROOT_BIN)

    fun prootLoader(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, PROOT_LOADER_BIN)

    fun prootTempDir(context: Context): File =
        File(context.cacheDir, PROOT_TMP_DIR).apply { mkdirs() }

    fun fastpathLibrary(root: File): File = File(root, FASTPATH_LIB)

    fun prootAvailable(context: Context): Boolean =
        prootBinary(context).isFile && prootLoader(context).isFile

    fun recordActiveBinds(binds: List<String>) {
        activeBinds = binds.toList()
    }

    fun lastBinds(): List<String> = activeBinds

    fun defaultBinds(context: Context, root: File): List<String> {
        val binds = mutableListOf(
            "/dev",
            "/proc",
            "/sys",
            "${File(root, "tmp").apply { mkdirs() }.path}:/tmp",
            "${File(root, "dev/shm").apply { mkdirs() }.path}:/dev/shm",
        )
        val mali = File("/dev/mali0")
        if (mali.exists()) {
            binds.add("/dev/mali0:/dev/mali0")
        }
        val dmaHeap = File("/dev/dma_heap")
        if (dmaHeap.isDirectory) {
            binds.add("/dev/dma_heap:/dev/dma_heap")
        }
        return binds
    }

    /**
     * Resolves guest path [guestPath] to its host filesystem path under [root] and [binds].
     */
    fun hostPath(binds: List<BindMount>, root: String, guestPath: String): String {
        val normalized = if (guestPath.startsWith("/")) guestPath else "/$guestPath"
        var best: BindMount? = null
        for (bind in binds) {
            val dst = bind.target.trimEnd('/').ifEmpty { "/" }
            val matches = dst == "/" || normalized == dst || normalized.startsWith("$dst/")
            if (matches && (best == null || dst.length > best.target.trimEnd('/').length)) {
                best = bind
            }
        }
        if (best != null) {
            val dst = best.target.trimEnd('/').ifEmpty { "/" }
            val suffix = if (dst == "/") normalized else normalized.removePrefix(dst)
            return best.source.trimEnd('/') + suffix
        }
        return root.trimEnd('/') + normalized
    }

    /**
     * Builds a PRoot command line for fallback or fake-root execution.
     */
    fun prootCommand(
        prootBin: File,
        root: File,
        cwd: String,
        binds: List<String>,
        guestArgv: List<String>,
        fakeRoot: Boolean = true,
    ): List<String> {
        val cmd = mutableListOf(
            prootBin.path,
            "--link2symlink",
            "--kill-on-exit",
            "-r", root.path,
            "-w", cwd.ifBlank { "/" },
        )
        if (fakeRoot) {
            cmd.add("-0")
        }
        binds.forEach { spec ->
            cmd.add("-b")
            cmd.add(spec)
        }
        cmd.addAll(guestArgv)
        return cmd
    }

    fun prootEnvironment(context: Context, root: File, extraEnv: Map<String, String> = emptyMap()): Map<String, String> {
        val env = linkedMapOf<String, String>()
        env["PROOT_LOADER"] = prootLoader(context).path
        env["PROOT_TMP_DIR"] = prootTempDir(context).path
        env["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
        if (fastpathLibrary(root).isFile) {
            env["PROOT_FASTPATH"] = "/$FASTPATH_LIB"
        }
        env.putAll(extraEnv)
        return env
    }
}
