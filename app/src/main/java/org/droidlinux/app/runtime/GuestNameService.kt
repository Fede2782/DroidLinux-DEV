// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileLock
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Android-backed glibc `nscd` v2 Unix socket server at `<rootDir>/run/nscd/socket`.
 *
 * In Native Userland there is no chroot, so glibc's internal resolver cannot read
 * Android's non-existent `/etc/resolv.conf`. `libddnatv-hook.so` (`hook/net.c` +
 * `guest_dns.h`) queries this socket for `getaddrinfo()` / `gethostbyname*()`,
 * delegating resolution to guest `/etc/hosts` first and then Android's native
 * `InetAddress.getAllByName()` (automatically honoring Wi-Fi, cellular, VPNs,
 * and Android Private DNS / DoT).
 */
object GuestNameService {
    private const val TAG = "GuestNameService"
    internal const val DIR = "run/nscd"
    private const val TIMEOUT_MS = 2_000

    private val servers = mutableMapOf<String, Listener>()
    private val hostsLock = Any()
    private var cachedHostsPath: String? = null
    private var cachedHostsMtime: Long = -1L
    private var cachedHostsLength: Long = -1L
    private var cachedHostsMap: Map<String, List<ByteArray>> = emptyMap()

    private val workers = ThreadPoolExecutor(
        4,
        4,
        30,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(32),
        { task -> Thread(task, "dl-name-lookup").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    private data class SocketIdentity(val device: Long, val inode: Long)

    private class Listener(
        val identity: SocketIdentity,
        val bound: LocalSocket,
        val server: LocalServerSocket,
        val owner: RandomAccessFile,
        val lock: FileLock,
    ) {
        @Volatile var closed = false
            private set

        fun close() {
            if (closed) return
            closed = true
            runCatching { Os.shutdown(bound.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { server.close() }
            runCatching { bound.close() }
            runCatching { lock.release() }
            runCatching { owner.close() }
        }
    }

    internal fun ensureDirectory(root: File, relativePath: String): File =
        relativePath.split('/').fold(root) { parent, segment ->
            File(parent, segment).also { dir ->
                if (!dir.mkdir() && !dir.isDirectory) {
                    throw IOException("Cannot create guest directory $relativePath")
                }
            }
        }

    /**
     * Ensures the Unix-domain name-service socket `<rootDir>/run/nscd/socket` is bound
     * and accepting UID-verified requests from Native Userland (and PRoot) guests.
     */
    @Synchronized
    fun ensureStarted(root: File) {
        if (!root.isDirectory) return
        val dir = File(root, DIR)
        val socketFile = File(dir, "socket")
        val path = socketFile.absolutePath

        val existing = servers[path]
        if (existing != null) {
            if (!existing.closed && socketIdentity(socketFile) == existing.identity) return
            servers.remove(path)
            existing.close()
        }

        var owner: RandomAccessFile? = null
        var bound: LocalSocket? = null
        var lock: FileLock? = null
        try {
            if (path.toByteArray(Charsets.UTF_8).size > 107) {
                throw IOException("Guest name-service socket path exceeds 107 bytes: $path")
            }
            ensureDirectory(root, DIR)
            owner = RandomAccessFile(File(dir, ".droiddeck-name-service"), "rw")
            lock = owner.channel.tryLock() ?: return

            if (socketFile.exists() && !socketFile.delete()) {
                throw IOException("Could not remove stale socket ${socketFile.path}")
            }
            val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
            bound = socket
            socket.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            runCatching { Os.chmod(path, 0b110_110_110) }

            val id = socketIdentity(socketFile) ?: throw IOException("Bound socket disappeared: $path")
            val listener = Listener(id, socket, LocalServerSocket(socket.fileDescriptor), owner, lock)
            servers[path] = listener

            Thread({ acceptLoop(root, path, listener) }, "dl-name-service").apply {
                isDaemon = true
                start()
            }
            owner = null
            bound = null
            lock = null
        } catch (e: Exception) {
            Log.w(TAG, "Guest name service unavailable: ${e.message}")
        } finally {
            runCatching { bound?.close() }
            runCatching { lock?.release() }
            runCatching { owner?.close() }
        }
    }

    private fun socketIdentity(file: File): SocketIdentity? = runCatching {
        val stat = Os.lstat(file.absolutePath)
        if (OsConstants.S_ISSOCK(stat.st_mode)) SocketIdentity(stat.st_dev, stat.st_ino) else null
    }.getOrNull()

    private fun acceptLoop(root: File, path: String, listener: Listener) {
        var backoffMs = 50L
        try {
            while (!listener.closed) {
                val client = try {
                    listener.server.accept()
                } catch (_: IOException) {
                    if (listener.closed || listener.bound.fileDescriptor?.valid() != true) break
                    runCatching { Thread.sleep(backoffMs) }
                    backoffMs = (backoffMs * 2).coerceAtMost(1_000L)
                    continue
                }
                backoffMs = 50L
                try {
                    workers.execute { client.use { serveClient(root, it) } }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        } finally {
            synchronized(this) {
                if (servers[path] === listener) servers.remove(path)
                listener.close()
            }
        }
    }

    private fun serveClient(root: File, client: LocalSocket) {
        try {
            if (client.peerCredentials.uid != Process.myUid()) return
            client.soTimeout = TIMEOUT_MS
            val reply = GuestNameProtocol.respond(DataInputStream(client.inputStream)) { name, addrSize ->
                localHostsLookup(File(root, "etc/hosts"), name, addrSize) ?: try {
                    InetAddress.getAllByName(name).map { it.address }
                } catch (err: UnknownHostException) {
                    if (isDefinitiveMiss(err)) emptyList() else null
                }
            } ?: return
            client.outputStream.write(reply)
            client.outputStream.flush()
        } catch (_: IOException) {
        }
    }

    internal fun isDefinitiveMiss(error: UnknownHostException): Boolean {
        val cause = error.cause
        if (cause != null) {
            val code = cause.message?.substringAfter(" failed: ", "")?.substringBefore(' ')
            return code == "EAI_NONAME" || code == "EAI_NODATA"
        }
        val detail = error.message?.substringAfterLast("\": ")
        return detail == "No address associated with hostname" || detail == "Name or service not known"
    }

    internal fun localHostsLookup(hostsFile: File, name: String, addressSize: Int): List<ByteArray>? {
        val entries = loadHosts(hostsFile) ?: return null
        val matched = entries[name.trimEnd('.').lowercase(Locale.ROOT)] ?: return null
        return GuestNameProtocol.filterAddresses(matched.asSequence(), addressSize)
    }

    private fun loadHosts(file: File): Map<String, List<ByteArray>>? {
        if (!file.isFile) return null
        val mtime = file.lastModified()
        val length = file.length()
        synchronized(hostsLock) {
            if (cachedHostsPath == file.path && cachedHostsMtime == mtime && cachedHostsLength == length) {
                return cachedHostsMap
            }
        }
        val parsed = runCatching { parseHostsFile(file) }.getOrNull() ?: return null
        synchronized(hostsLock) {
            cachedHostsPath = file.path
            cachedHostsMtime = mtime
            cachedHostsLength = length
            cachedHostsMap = parsed
        }
        return parsed
    }

    private fun parseHostsFile(file: File): Map<String, List<ByteArray>> {
        val entries = HashMap<String, MutableList<ByteArray>>()
        file.useLines(Charsets.UTF_8) { lines ->
            for (raw in lines) {
                val cleaned = raw.substringBefore('#').trim()
                if (cleaned.isEmpty()) continue
                val parts = cleaned.split(Regex("\\s+"))
                if (parts.size < 2) continue
                val ipBytes = parseLiteralIp(parts[0]) ?: continue
                for (idx in 1 until parts.size) {
                    val hostKey = parts[idx].lowercase(Locale.ROOT)
                    entries.getOrPut(hostKey) { ArrayList(2) }.add(ipBytes)
                }
            }
        }
        return entries
    }

    private fun parseLiteralIp(literal: String): ByteArray? = runCatching {
        (Os.inet_pton(OsConstants.AF_INET, literal) ?: Os.inet_pton(OsConstants.AF_INET6, literal))?.address
    }.getOrNull()
}

/**
 * Pure encoder/decoder for glibc's `nscd` v2 binary protocol (`GETHOSTBYNAME`,
 * `GETHOSTBYNAMEv6`, and `GETAI`) spoken by `hook/net.c` + `guest_dns.h`.
 */
internal object GuestNameProtocol {
    private const val VERSION = 2
    private const val HOST4 = 4
    private const val HOST6 = 5
    private const val ADDRINFO = 14
    private const val AF_INET = 2
    private const val AF_INET6 = 10
    private const val HOST_NOT_FOUND = 1
    private const val TRY_AGAIN = 2
    private const val MAX_ADDRESSES = 32

    fun filterAddresses(addresses: Sequence<ByteArray>, requiredSize: Int): List<ByteArray> {
        val selected = ArrayList<ByteArray>(MAX_ADDRESSES)
        var families = 0
        for (addr in addresses) {
            val famBit = when (addr.size) {
                4 -> 1
                16 -> 2
                else -> continue
            }
            if (requiredSize != 0 && addr.size != requiredSize) continue
            if (selected.size == MAX_ADDRESSES) {
                if ((families and famBit) != 0) continue
                selected[MAX_ADDRESSES - 1] = addr
                break
            }
            selected += addr
            families = families or famBit
            if (selected.size == MAX_ADDRESSES && (requiredSize != 0 || families == 3)) break
        }
        return selected
    }

    /**
     * Reads one `nscd` v2 request from [input], invokes [lookup], and returns the
     * wire-encoded reply bytes (or `null` for unsupported/malformed requests).
     */
    fun respond(input: DataInputStream, lookup: (String, Int) -> List<ByteArray>?): ByteArray? {
        val header = ByteBuffer.wrap(ByteArray(12).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        val version = header.int
        val type = header.int
        val keySize = header.int
        if (version != VERSION || type !in listOf(HOST4, HOST6, ADDRINFO) || keySize !in 2..1024) {
            return null
        }

        val key = ByteArray(keySize).also(input::readFully)
        val validKey = key.last() == 0.toByte() && (0 until key.lastIndex).none { idx ->
            val b = key[idx].toInt() and 0xff
            b <= 32 || b == 127
        }
        val expectedSize = when (type) {
            HOST4 -> 4
            HOST6 -> 16
            else -> 0
        }

        val resolved = if (validKey) {
            lookup(key.decodeToString(0, keySize - 1), expectedSize)
        } else {
            emptyList()
        }
        val addresses = filterAddresses(resolved.orEmpty().asSequence(), expectedSize)
        val found = if (addresses.isEmpty()) 0 else 1
        val totalAddrBytes = addresses.sumOf { it.size }
        val hErrno = when {
            resolved == null -> TRY_AGAIN
            found == 0 -> HOST_NOT_FOUND
            else -> 0
        }

        if (type == ADDRINFO) {
            return ByteBuffer.allocate(24 + totalAddrBytes + addresses.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .apply {
                    putInt(VERSION)
                    putInt(found)
                    putInt(addresses.size)
                    putInt(totalAddrBytes)
                    putInt(0)
                    putInt(hErrno)
                    addresses.forEach { put(it) }
                    addresses.forEach { put((if (it.size == 4) AF_INET else AF_INET6).toByte()) }
                }
                .array()
        }

        return ByteBuffer.allocate(32 + found * key.size + totalAddrBytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(VERSION)
                putInt(found)
                putInt(found * key.size)
                putInt(0)
                putInt(if (type == HOST4) AF_INET else AF_INET6)
                putInt(expectedSize)
                putInt(addresses.size)
                putInt(hErrno)
                if (found == 1) put(key)
                addresses.forEach { put(it) }
            }
            .array()
    }
}
