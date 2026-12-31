// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Result of an in-app elevated guest command run via [RootSpawner.runElevated]. */
data class ElevatedCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/**
 * UID-verified abstract Unix socket server (`<applicationId>.root`) that launches
 * elevated (fake UID 0) Linux commands for guest `sudo`/`droidlinux-root` and
 * in-app maintenance tasks such as APT language sync and Ubuntu Pro `pro attach`.
 *
 * When invoked by a guest terminal (`droidlinux-root`), [RootSpawner] attaches the
 * child's stdin/stdout/stderr directly to the caller's passed PTY file descriptors
 * via `libdlthreads.so` (`fork` + `dup2` + `execve`, falling back to `/proc/self/fd/<n>`
 * redirects) so `isatty()` returns 1 inside `apt`, `nano`, and `dpkg-reconfigure`
 * (eliminating APT's non-TTY CLI warning and preserving interactive curses TUIs and
 * progress bars).
 */
object RootSpawner {
    private const val TAG = "RootSpawner"
    private val seq = AtomicInteger()

    @Volatile
    private var serverSocket: LocalServerSocket? = null

    fun socketName(context: Context): String = "${context.packageName}.root"

    @Synchronized
    fun start(context: Context) {
        if (serverSocket != null) return
        val app = context.applicationContext
        val name = socketName(app)
        val socket = try {
            LocalServerSocket(name)
        } catch (e: IOException) {
            Log.e(TAG, "Cannot bind RootSpawner socket $name", e)
            return
        }
        serverSocket = socket
        Thread({
            while (serverSocket === socket) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                val id = seq.incrementAndGet()
                Thread({ handleClient(app, client, id) }, "dl-root-$id").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "dl-root-server").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Synchronously executes a guest command with fake root privileges and captures stdout/stderr.
     * Optionally streams every output line in real time to [onOutputLine] for expandable UI logs.
     * Must be called from a background thread.
     */
    fun runElevated(
        context: Context,
        guestArgv: List<String>,
        cwd: String = "/",
        extraEnv: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120L,
        onOutputLine: ((String) -> Unit)? = null,
    ): ElevatedCommandResult {
        val root = LinuxRuntime.rootDir(context)
        if (!LinuxRuntime.isInstalled(context)) {
            return ElevatedCommandResult(127, "", "Ubuntu 26.04 rootfs is not extracted yet.")
        }

        NativeGuest.prepare(root)
        GuestNameService.ensureStarted(root)
        GuestDnsServer.ensureStarted(root)
        val builder = buildElevatedProcess(context, root, guestArgv, cwd, extraEnv)
        val proc = builder.start()

        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val tOut = if (onOutputLine != null) {
            pumpLinesAsync(proc.inputStream, stdoutBuf, "dl-elev-out", onOutputLine)
        } else {
            pumpAsync(proc.inputStream, stdoutBuf, "dl-elev-out")
        }
        val tErr = if (onOutputLine != null) {
            pumpLinesAsync(proc.errorStream, stderrBuf, "dl-elev-err", onOutputLine)
        } else {
            pumpAsync(proc.errorStream, stderrBuf, "dl-elev-err")
        }

        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
        }
        tOut.join(2000)
        tErr.join(2000)

        val exitCode = if (finished) proc.exitValue() else 124
        return ElevatedCommandResult(
            exitCode = exitCode,
            stdout = stdoutBuf.toString(Charsets.UTF_8.name()),
            stderr = stderrBuf.toString(Charsets.UTF_8.name()),
        )
    }

    private fun buildElevatedProcess(
        context: Context,
        root: File,
        guestArgv: List<String>,
        cwd: String,
        extraEnv: Map<String, String>,
    ): ProcessBuilder {
        val useNative = NativeGuest.shouldUseNative(context, root)
        val hostCwd = File(root, cwd.removePrefix("/")).takeIf { it.isDirectory } ?: root

        if (useNative) {
            val wrapped = listOf("/usr/bin/env") + guestArgv
            val cmd = NativeGuest.buildNativeCommand(root, wrapped.first(), wrapped.drop(1))
            val env = NativeGuest.buildNativeEnvironment(
                context = context,
                root = root,
                guestProgram = wrapped.first(),
                asRoot = true,
                extraEnv = extraEnv,
            )
            return ProcessBuilder(cmd).directory(hostCwd).also { pb ->
                pb.environment().apply {
                    clear()
                    putAll(env)
                }
            }
        }

        val (cmd, env) = NativeGuest.buildProotLaunch(
            context = context,
            root = root,
            guestArgv = guestArgv,
            cwd = cwd,
            asRoot = true,
            extraEnv = extraEnv,
        )
        return ProcessBuilder(cmd).directory(root).also { pb ->
            pb.environment().apply {
                clear()
                putAll(env)
            }
        }
    }

    private fun handleClient(app: Context, client: LocalSocket, id: Int) {
        val receivedFds = ArrayList<FileDescriptor>()
        client.use { sock ->
            val out = DataOutputStream(sock.outputStream)
            try {
                // Strictly verify peer UID so no other Android app can invoke RootSpawner.
                if (sock.peerCredentials.uid != Process.myUid()) {
                    Log.w(TAG, "Refused RootSpawner connection from foreign UID ${sock.peerCredentials.uid}")
                    return
                }
                val input = DataInputStream(sock.inputStream)
                val kind = input.readUnsignedByte()
                sock.ancillaryFileDescriptors?.let { receivedFds.addAll(it) }
                val bodyLen = input.readInt()
                if (bodyLen <= 0 || bodyLen > 1024 * 1024) return
                val body = ByteArray(bodyLen).also { input.readFully(it) }
                if (receivedFds.isEmpty()) {
                    sock.ancillaryFileDescriptors?.let { receivedFds.addAll(it) }
                }
                if (kind != 'R'.code) return

                val request = JSONObject(String(body, Charsets.UTF_8))
                executeSocketRequest(app, request, receivedFds, input, out, id)
            } catch (e: Exception) {
                Log.e(TAG, "RootSpawner request $id failed", e)
                runCatching {
                    writeFrame(out, 'E', (e.message ?: e.toString()).toByteArray(Charsets.UTF_8))
                    writeFrame(out, 'X', "1".toByteArray(Charsets.UTF_8))
                }
            } finally {
                receivedFds.forEach { fd -> runCatching { Os.close(fd) } }
            }
        }
    }

    private class StdioBinding(
        val redirect: ProcessBuilder.Redirect?,
        val dup: ParcelFileDescriptor?,
    )

    /**
     * Attempts to bind a passed file descriptor (typically a `/dev/pts/N` PTY slave)
     * directly onto the spawned child process via `/proc/self/fd/<n>` so `isatty()`
     * succeeds inside `apt`, `nano`, and `dpkg-reconfigure`. Falls back to a Java pipe
     * pump when `/proc/self/fd/<n>` cannot be opened directly (e.g., anonymous pipes).
     */
    private fun bindStdio(fd: FileDescriptor?, write: Boolean): StdioBinding {
        if (fd == null) return StdioBinding(null, null)
        val dup = try {
            ParcelFileDescriptor.dup(fd)
        } catch (_: IOException) {
            return StdioBinding(null, null)
        }
        val procFdPath = File("/proc/self/fd/${dup.fd}")
        val canDirectOpen = try {
            if (write) FileOutputStream(procFdPath, true).close() else FileInputStream(procFdPath).close()
            true
        } catch (_: IOException) {
            false
        }
        if (!canDirectOpen) {
            return StdioBinding(null, dup)
        }
        val redirect = if (write) {
            ProcessBuilder.Redirect.appendTo(procFdPath)
        } else {
            ProcessBuilder.Redirect.from(procFdPath)
        }
        return StdioBinding(redirect, dup)
    }

    private fun executeSocketRequest(
        context: Context,
        request: JSONObject,
        fds: List<FileDescriptor>,
        input: DataInputStream,
        out: DataOutputStream,
        id: Int,
    ) {
        val argvArr = request.getJSONArray("argv")
        val argv = List(argvArr.length()) { argvArr.getString(it) }
        if (argv.isEmpty()) throw IOException("Empty command in RootSpawner request")

        val cwd = request.optString("cwd", "/").ifEmpty { "/" }
        val extraEnv = linkedMapOf<String, String>()
        request.optJSONObject("env")?.let { envObj ->
            envObj.keys().forEach { key -> extraEnv[key] = envObj.getString(key) }
        }

        val root = LinuxRuntime.rootDir(context)
        NativeGuest.prepare(root)
        GuestNameService.ensureStarted(root)
        GuestDnsServer.ensureStarted(root)
        val builder = buildElevatedProcess(context, root, argv, cwd, extraEnv)

        // Primary path: spawn directly via libdlthreads.so (fork + dup2 + execve) so the
        // elevated child inherits the caller's exact /dev/pts/N PTY descriptors without
        // Java pipes or SELinux-blocked /proc/self/fd reopens (guarantees isatty(0/1/2) == 1).
        val dupIn = fds.getOrNull(0)?.let { runCatching { ParcelFileDescriptor.dup(it) }.getOrNull() }
        val dupOut = fds.getOrNull(1)?.let { runCatching { ParcelFileDescriptor.dup(it) }.getOrNull() }
        val dupErr = fds.getOrNull(2)?.let { runCatching { ParcelFileDescriptor.dup(it) }.getOrNull() }

        if (ThreadSignals.isLoaded) {
            val childPid = try {
                val cmdArray = builder.command().toTypedArray()
                val envArray = builder.environment().entries.map { "${it.key}=${it.value}" }.toTypedArray()
                val dirPath = builder.directory()?.path ?: root.path
                ThreadSignals.spawnWithFds(
                    argv = cmdArray,
                    envp = envArray,
                    cwd = dirPath,
                    fdIn = dupIn?.fd ?: -1,
                    fdOut = dupOut?.fd ?: -1,
                    fdErr = dupErr?.fd ?: -1,
                )
            } finally {
                // Close our parent copies of the PTY FDs immediately after fork().
                runCatching { dupIn?.close() }
                runCatching { dupOut?.close() }
                runCatching { dupErr?.close() }
            }
            if (childPid > 0) {
                val exited = AtomicBoolean(false)
                Thread({
                    try {
                        while (!exited.get()) {
                            val kind = input.readUnsignedByte()
                            val len = input.readInt()
                            if (len < 0 || len > 4096) break
                            val payload = ByteArray(len).also { input.readFully(it) }
                            if (kind == 'S'.code) {
                                String(payload, Charsets.UTF_8).trim().toIntOrNull()?.let { sig ->
                                    runCatching { Process.sendSignal(childPid, sig) }
                                    Log.d(TAG, "Forwarded signal $sig to root task $id (pid $childPid)")
                                }
                            }
                        }
                    } catch (_: IOException) {
                        if (!exited.get()) {
                            runCatching { Process.sendSignal(childPid, OsConstants.SIGHUP) }
                            runCatching { Process.sendSignal(childPid, OsConstants.SIGTERM) }
                        }
                    }
                }, "dl-r$id-watch").apply {
                    isDaemon = true
                    start()
                }

                val exitCode = ThreadSignals.waitPid(childPid)
                exited.set(true)
                synchronized(out) {
                    writeFrame(out, 'X', exitCode.toString().toByteArray(Charsets.UTF_8))
                }
                return
            }
        } else {
            runCatching { dupIn?.close() }
            runCatching { dupOut?.close() }
            runCatching { dupErr?.close() }
        }

        // Fallback path if native libdlthreads.so is unavailable: ProcessBuilder with /proc/self/fd redirects.
        val stdioIn = bindStdio(fds.getOrNull(0), write = false)
        val stdioOut = bindStdio(fds.getOrNull(1), write = true)
        val stdioErr = bindStdio(fds.getOrNull(2), write = true)

        try {
            builder.redirectInput(stdioIn.redirect ?: ProcessBuilder.Redirect.PIPE)
            builder.redirectOutput(stdioOut.redirect ?: ProcessBuilder.Redirect.PIPE)
            builder.redirectError(stdioErr.redirect ?: ProcessBuilder.Redirect.PIPE)

            val process = builder.start()
            val pumps = mutableListOf<Thread>()
            if (stdioIn.redirect == null) {
                if (stdioIn.dup != null) {
                    pumps += pumpAsync(FileInputStream(stdioIn.dup.fileDescriptor), process.outputStream, "dl-r$id-in", closeDest = true)
                } else {
                    runCatching { process.outputStream.close() }
                }
            }
            if (stdioOut.redirect == null) {
                pumps += pumpAsync(
                    process.inputStream,
                    stdioOut.dup?.let { FileOutputStream(it.fileDescriptor) } ?: OutputStream.nullOutputStream(),
                    "dl-r$id-out",
                )
            }
            if (stdioErr.redirect == null) {
                pumps += pumpAsync(
                    process.errorStream,
                    stdioErr.dup?.let { FileOutputStream(it.fileDescriptor) } ?: OutputStream.nullOutputStream(),
                    "dl-r$id-err",
                )
            }

            // Watch client control frames for forwarded signals or disconnect.
            Thread({
                try {
                    while (true) {
                        val kind = input.readUnsignedByte()
                        val len = input.readInt()
                        if (len < 0 || len > 4096) break
                        val payload = ByteArray(len).also { input.readFully(it) }
                        if (kind == 'S'.code) {
                            String(payload, Charsets.UTF_8).trim().toIntOrNull()?.let { sig ->
                                runCatching { process.destroy() }
                                Log.d(TAG, "Forwarded signal $sig to root task $id")
                            }
                        }
                    }
                } catch (_: IOException) {
                    if (process.isAlive) process.destroy()
                }
            }, "dl-r$id-watch").apply {
                isDaemon = true
                start()
            }

            val exitCode = process.waitFor()
            pumps.forEach { it.join(1500) }
            synchronized(out) {
                writeFrame(out, 'X', exitCode.toString().toByteArray(Charsets.UTF_8))
            }
        } finally {
            runCatching { stdioIn.dup?.close() }
            runCatching { stdioOut.dup?.close() }
            runCatching { stdioErr.dup?.close() }
        }
    }

    private fun pumpAsync(
        from: InputStream,
        to: OutputStream,
        threadName: String,
        closeDest: Boolean = false,
    ): Thread = Thread({
        val buf = ByteArray(16 * 1024)
        try {
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                to.write(buf, 0, n)
                to.flush()
            }
        } catch (_: IOException) {
        } finally {
            if (closeDest) runCatching { to.close() }
        }
    }, threadName).apply {
        isDaemon = true
        start()
    }

    private fun pumpLinesAsync(
        from: InputStream,
        capture: ByteArrayOutputStream,
        threadName: String,
        onLine: (String) -> Unit,
    ): Thread = Thread({
        try {
            BufferedReader(InputStreamReader(from, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    val withNewline = "$line\n"
                    synchronized(capture) {
                        capture.write(withNewline.toByteArray(Charsets.UTF_8))
                    }
                    runCatching { onLine(line) }
                }
            }
        } catch (_: IOException) {
        }
    }, threadName).apply {
        isDaemon = true
        start()
    }

    private fun writeFrame(out: DataOutputStream, kind: Char, payload: ByteArray) {
        out.writeByte(kind.code)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }
}
