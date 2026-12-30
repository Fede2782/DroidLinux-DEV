/*
 * DroidLinux - RootSpawner service for elevated guest commands (sudo/apt/pkexec).
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * app/src/main/java/com/droiddeck/launcher/runtime/RootSpawner.kt,
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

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
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Listens on abstract Unix socket `<packageName>.root` (peer UID verified via SO_PEERCRED)
 * and runs elevated guest commands in fake-root mode (NativeGuest or PRoot fallback) with
 * passed stdio FDs and signal forwarding.
 */
object RootSpawner {
    private const val TAG = "RootSpawner"
    private val seq = AtomicInteger()

    @Volatile
    private var server: LocalServerSocket? = null

    fun socketName(context: Context): String = "${context.packageName}.root"

    @Synchronized
    fun start(context: Context) {
        if (server != null) return
        val app = context.applicationContext
        val name = socketName(app)
        val listening = try {
            LocalServerSocket(name)
        } catch (e: IOException) {
            Log.e(TAG, "Cannot listen on abstract socket $name", e)
            return
        }
        server = listening
        // Persist socket name inside rootfs for /usr/local/bin/droidlinux-root
        runCatching {
            val file = File(LinuxRuntime.rootDir(app), "etc/droidlinux/root-socket")
            file.parentFile?.mkdirs()
            file.writeText("$name\n")
        }
        Thread({
            while (server === listening) {
                val client = try {
                    listening.accept()
                } catch (e: IOException) {
                    if (server === listening) Log.e(TAG, "accept failed", e)
                    break
                }
                val id = seq.incrementAndGet()
                Thread({ serve(app, client, id) }, "root-spawn-$id").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "root-spawner").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        val current = server ?: return
        server = null
        runCatching { current.close() }
    }

    private fun serve(context: Context, client: LocalSocket, id: Int) {
        val received = ArrayList<FileDescriptor>()
        client.use {
            val out = DataOutputStream(client.outputStream)
            try {
                if (client.peerCredentials.uid != Process.myUid()) {
                    Log.w(TAG, "Refused root request from foreign uid ${client.peerCredentials.uid}")
                    return
                }
                val input = DataInputStream(client.inputStream)
                val kind = input.readUnsignedByte()
                client.ancillaryFileDescriptors?.let { received.addAll(it) }
                val bodyLen = input.readInt()
                if (bodyLen <= 0 || bodyLen > 4 * 1024 * 1024) {
                    throw IOException("Invalid request length $bodyLen")
                }
                val body = ByteArray(bodyLen).also { input.readFully(it) }
                client.ancillaryFileDescriptors?.let { received.addAll(it) }
                if (kind != 'R'.code) return
                execute(context, JSONObject(String(body, Charsets.UTF_8)), received, input, out, id)
            } catch (e: Exception) {
                Log.e(TAG, "root $id failed", e)
                runCatching {
                    frame(out, 'E', (e.message ?: e.toString()).toByteArray())
                    frame(out, 'X', "1".toByteArray())
                }
            } finally {
                received.forEach { fd -> runCatching { Os.close(fd) } }
            }
        }
    }

    private class Stdio(
        val redirect: ProcessBuilder.Redirect?,
        val fd: FileDescriptor?,
        val dup: ParcelFileDescriptor?,
    )

    private fun stdio(fd: FileDescriptor?, write: Boolean): Stdio {
        if (fd == null) return Stdio(null, null, null)
        val dup = try {
            ParcelFileDescriptor.dup(fd)
        } catch (_: IOException) {
            return Stdio(null, fd, null)
        }
        val path = File("/proc/self/fd/${dup.fd}")
        val opens = try {
            if (write) FileOutputStream(path, true).close() else FileInputStream(path).close()
            true
        } catch (_: IOException) {
            false
        }
        if (!opens) return Stdio(null, fd, dup)
        val redirect = if (write) ProcessBuilder.Redirect.appendTo(path) else ProcessBuilder.Redirect.from(path)
        return Stdio(redirect, fd, dup)
    }

    private fun pump(from: InputStream, to: OutputStream, name: String) =
        Thread({
            val buffer = ByteArray(16384)
            try {
                while (true) {
                    val n = from.read(buffer)
                    if (n < 0) break
                    to.write(buffer, 0, n)
                    to.flush()
                }
            } catch (_: IOException) {
            } finally {
                runCatching { to.close() }
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun execute(
        context: Context,
        request: JSONObject,
        fds: List<FileDescriptor>,
        input: DataInputStream,
        out: DataOutputStream,
        id: Int,
    ) {
        val root = LinuxRuntime.rootDir(context)
        val argv = request.getJSONArray("argv").let { arr -> (0 until arr.length()).map { arr.getString(it) } }
        if (argv.isEmpty()) throw IOException("Empty argv in root request")
        val cwd = request.optString("cwd", "/root").ifBlank { "/root" }
        val binds = LinuxRuntime.lastBinds().ifEmpty { LinuxRuntime.defaultBinds(context, root) }
            .filterNot { it.startsWith("/proc/self/fd/") }

        val guest = mutableListOf("/usr/bin/env", "-i")
        request.optJSONObject("env")?.let { envObj ->
            envObj.keys().forEach { k ->
                if (k != "DDNATV_USER") {
                    guest.add("$k=${envObj.getString(k)}")
                }
            }
        }
        guest.addAll(argv)

        val builder = if (NativeGuest.forSession(context)) {
            NativeGuest.processBuilder(
                root = root,
                binds = binds,
                guestArgv = guest,
                cwd = cwd,
                user = null,
                asRoot = true,
            )
        } else {
            val cmd = LinuxRuntime.prootCommand(
                prootBin = LinuxRuntime.prootBinary(context),
                root = root,
                cwd = cwd,
                binds = binds,
                guestArgv = guest,
                fakeRoot = true,
            )
            ProcessBuilder(cmd).directory(root).also { pb ->
                pb.environment().apply {
                    clear()
                    putAll(LinuxRuntime.prootEnvironment(context, root))
                }
            }
        }

        val streams = listOf(
            stdio(fds.getOrNull(0), write = false),
            stdio(fds.getOrNull(1), write = true),
            stdio(fds.getOrNull(2), write = true),
        )
        try {
            builder.redirectInput(streams[0].redirect ?: ProcessBuilder.Redirect.PIPE)
            builder.redirectOutput(streams[1].redirect ?: ProcessBuilder.Redirect.PIPE)
            builder.redirectError(streams[2].redirect ?: ProcessBuilder.Redirect.PIPE)

            val process = builder.start()
            val pid = pidOf(process)
            if (pid > 0) HostWatchdog.trackExtra(pid)
            synchronized(out) { frame(out, 'P', pid.toString().toByteArray()) }

            val pumps = ArrayList<Thread>()
            if (streams[0].redirect == null) {
                val fd = streams[0].fd
                if (fd != null) pumps.add(pump(FileInputStream(fd), process.outputStream, "root-$id-in"))
                else runCatching { process.outputStream.close() }
            }
            if (streams[1].redirect == null) {
                val target = streams[1].fd?.let { FileOutputStream(it) } ?: OutputStream.nullOutputStream()
                pumps.add(pump(process.inputStream, target, "root-$id-out"))
            }
            if (streams[2].redirect == null) {
                val target = streams[2].fd?.let { FileOutputStream(it) } ?: OutputStream.nullOutputStream()
                pumps.add(pump(process.errorStream, target, "root-$id-err"))
            }

            Thread({
                try {
                    while (true) {
                        val kind = input.readUnsignedByte()
                        val len = input.readInt()
                        if (len < 0 || len > 1024) break
                        val body = ByteArray(len).also { input.readFully(it) }
                        if (kind == 'S'.code && pid > 0) {
                            String(body).trim().toIntOrNull()?.let { sig -> signalTree(pid, sig) }
                        }
                    }
                } catch (_: IOException) {
                }
                if (process.isAlive && pid > 0) {
                    signalTree(pid, OsConstants.SIGHUP)
                    Process.sendSignal(pid, OsConstants.SIGQUIT)
                }
            }, "root-$id-watch").apply {
                isDaemon = true
                start()
            }

            val status = process.waitFor()
            pumps.filter { it.name.endsWith("-out") || it.name.endsWith("-err") }.forEach { it.join(2000) }
            if (pid > 0) HostWatchdog.releaseExtra(pid)
            runCatching { synchronized(out) { frame(out, 'X', status.toString().toByteArray()) } }
        } finally {
            streams.forEach { s -> runCatching { s.dup?.close() } }
        }
    }

    private fun pidOf(process: java.lang.Process): Int = runCatching {
        val field = process.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        field.getInt(process)
    }.getOrDefault(-1)

    private fun signalTree(rootPid: Int, sig: Int) {
        val parents = HashMap<Int, Int>()
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@forEach
            val fields = stat.substringAfterLast(')').trim().split(' ')
            fields.getOrNull(1)?.toIntOrNull()?.let { parents[pid] = it }
        }
        val tree = HashSet<Int>()
        var grew = true
        while (grew) {
            grew = false
            for ((pid, parent) in parents) {
                if (pid !in tree && (parent == rootPid || parent in tree)) {
                    tree.add(pid)
                    grew = true
                }
            }
        }
        tree.forEach { runCatching { Process.sendSignal(it, sig) } }
    }

    private fun frame(out: DataOutputStream, kind: Char, payload: ByteArray) {
        out.writeByte(kind.code)
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }
}
