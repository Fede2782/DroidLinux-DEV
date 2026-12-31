// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import android.net.DnsResolver
import android.os.CancellationSignal
import android.util.Log
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Local loopback UDP+TCP DNS forwarder for Linux guest programs that craft raw
 * port-53 DNS packets (e.g., `apt`, `curl`, Go/Rust resolvers, `dig`).
 *
 * Publishes its bound ephemeral loopback port to `<rootDir>/run/nscd/dns-port`,
 * which `libddnatv-hook.so` (`hook/net.c`) reads whenever redirecting loopback
 * port-53 queries, forwarding them to Android's native [DnsResolver.rawQuery].
 */
internal class GuestDnsServer private constructor(
    private val datagrams: List<DatagramSocket>,
    private val streams: List<ServerSocket>,
    private val answer: (ByteArray) -> ByteArray?,
) : Closeable {
    val port: Int = datagrams.first().localPort
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    private val queryPool = ThreadPoolExecutor(
        WORKERS,
        WORKERS,
        30,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(QUEUED),
        { task -> Thread(task, "dl-dns-query").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    private val tcpPool = ThreadPoolExecutor(
        0,
        CONNECTIONS,
        30,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { task -> Thread(task, "dl-dns-tcp").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    private val listeners = datagrams.map { sock -> spawnListener("dl-dns-udp") { serveUdp(sock) } } +
        streams.map { sock -> spawnListener("dl-dns-tcp") { serveTcpAccept(sock) } }

    private fun spawnListener(name: String, block: () -> Unit): Thread = Thread({
        try {
            block()
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
        }
    }, name).apply {
        isDaemon = true
        start()
    }

    private fun serveUdp(socket: DatagramSocket) {
        val buf = ByteArray(DnsPackets.MAX_UDP)
        while (!socket.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: IOException) {
                if (socket.isClosed) return
                runCatching { Thread.sleep(RETRY_MS) }
                continue
            }
            val query = packet.data.copyOf(packet.length)
            val sender = packet.socketAddress
            fun sendReply(reply: ByteArray?) {
                if (reply == null) return
                val fitted = DnsPackets.fitDatagram(query, reply)
                runCatching { socket.send(DatagramPacket(fitted, fitted.size, sender)) }
            }
            try {
                queryPool.execute { sendReply(respond(query)) }
            } catch (_: RejectedExecutionException) {
                if (DnsPackets.isQuery(query)) {
                    sendReply(DnsPackets.error(query, DnsPackets.SERVER_FAILURE))
                }
            }
        }
    }

    private fun serveTcpAccept(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                if (server.isClosed) return
                runCatching { Thread.sleep(RETRY_MS) }
                continue
            }
            clients += client
            try {
                tcpPool.execute { serveTcpClient(client) }
            } catch (_: RejectedExecutionException) {
                releaseClient(client)
            }
        }
    }

    private fun serveTcpClient(client: Socket) {
        try {
            client.soTimeout = STREAM_IDLE_MS
            val input = DataInputStream(client.getInputStream())
            while (true) {
                val len = input.readUnsignedShort()
                val query = ByteArray(len).also(input::readFully)
                val reply = respond(query) ?: return
                val framed = byteArrayOf((reply.size shr 8).toByte(), reply.size.toByte()) + reply
                client.getOutputStream().write(framed)
                client.getOutputStream().flush()
            }
        } catch (_: IOException) {
        } finally {
            releaseClient(client)
        }
    }

    private fun releaseClient(client: Socket) {
        clients -= client
        runCatching { client.close() }
    }

    private fun respond(query: ByteArray): ByteArray? {
        if (!DnsPackets.isQuery(query)) return null
        DnsPackets.reject(query)?.let { return it }
        val reply = runCatching { answer(query) }.getOrNull()
        return if (reply == null || reply.size !in DnsPackets.HEADER..DnsPackets.MAX_MESSAGE) {
            DnsPackets.error(query, DnsPackets.SERVER_FAILURE)
        } else {
            reply.copyOf().also { query.copyInto(it, 0, 0, 2) }
        }
    }

    override fun close() {
        datagrams.forEach { runCatching { it.close() } }
        streams.forEach { runCatching { it.close() } }
        queryPool.shutdownNow()
        tcpPool.shutdownNow()
        clients.forEach(::releaseClient)
        listeners.forEach { it.interrupt() }
    }

    companion object {
        internal const val PORT_FILE = "${GuestNameService.DIR}/dns-port"
        private const val TAG = "GuestDnsServer"
        private const val WORKERS = 8
        private const val QUEUED = 64
        private const val CONNECTIONS = 16
        private const val RETRY_MS = 50L
        private const val STREAM_IDLE_MS = 5_000
        private const val ANSWER_TIMEOUT_MS = 4_000L

        private val LOOPBACK_V4 = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val LOOPBACK_V6 = InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 })

        private class SharedInstance {
            var refCount = 0
            var server: GuestDnsServer? = null
        }

        private val shared = mutableMapOf<String, SharedInstance>()

        /** Ensures a loopback DNS server is active for [root] and publishes its port. */
        fun ensureStarted(root: File) {
            if (!root.isDirectory) return
            synchronized(shared) {
                val entry = shared.getOrPut(root.absolutePath) { SharedInstance() }
                if (entry.server != null) {
                    runCatching { publishPort(root, entry.server!!.port) }
                    return
                }
                try {
                    GuestNameService.ensureDirectory(root, GuestNameService.DIR)
                    val srv = openLoopback { query -> answerViaAndroid(root, query) }
                    entry.server = srv
                    publishPort(root, srv.port)
                } catch (e: IOException) {
                    Log.w(TAG, "Loopback guest DNS forwarder unavailable: ${e.message}")
                }
            }
        }

        /** Increments active user count and starts the forwarder if needed. */
        fun acquire(root: File) {
            synchronized(shared) {
                val entry = shared.getOrPut(root.absolutePath) { SharedInstance() }
                entry.refCount++
            }
            ensureStarted(root)
        }

        /** Decrements active user count and stops the forwarder once unused. */
        fun release(root: File) {
            synchronized(shared) {
                val entry = shared[root.absolutePath] ?: return
                if (--entry.refCount > 0) return
                shared.remove(root.absolutePath)
                entry.server?.let { srv ->
                    runCatching { File(root, PORT_FILE).delete() }
                    srv.close()
                }
                entry.server = null
            }
        }

        private fun openLoopback(answer: (ByteArray) -> ByteArray?): GuestDnsServer {
            val opened = ArrayList<Closeable>()
            try {
                val udp4 = DatagramSocket(InetSocketAddress(LOOPBACK_V4, 0)).also(opened::add)
                val tcp4 = ServerSocket(udp4.localPort, 16, LOOPBACK_V4).also(opened::add)
                val datagrams = mutableListOf(udp4)
                val streams = mutableListOf(tcp4)
                runCatching {
                    val udp6 = DatagramSocket(InetSocketAddress(LOOPBACK_V6, udp4.localPort))
                    val tcp6 = ServerSocket(udp4.localPort, 16, LOOPBACK_V6)
                    datagrams += udp6
                    streams += tcp6
                }
                return GuestDnsServer(datagrams, streams, answer)
            } catch (e: IOException) {
                opened.forEach { runCatching { it.close() } }
                throw e
            }
        }

        private fun publishPort(root: File, port: Int) {
            val target = File(root, PORT_FILE)
            val staged = File(target.parentFile, ".dns-port.tmp")
            FileChannel.open(
                staged.toPath(),
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            ).use { ch ->
                val bytes = ByteBuffer.wrap("$port\n".toByteArray(Charsets.US_ASCII))
                while (bytes.hasRemaining()) ch.write(bytes)
                ch.force(true)
            }
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        private fun answerViaAndroid(root: File, query: ByteArray): ByteArray? {
            val question = DnsPackets.question(query) ?: return null
            if (question.addressSize != 0) {
                GuestNameService.localHostsLookup(File(root, "etc/hosts"), question.name, question.addressSize)
                    ?.let { addrs -> return DnsPackets.addresses(query, question, addrs) }
            }
            val done = CountDownLatch(1)
            val reply = AtomicReference<ByteArray?>()
            val cancel = CancellationSignal()
            // DnsResolver.getInstance() is the sole API on Android 15-16 (API 35-36);
            // DnsResolver(Context, Looper) was only introduced in API 37.
            @Suppress("DEPRECATION")
            DnsResolver.getInstance().rawQuery(
                null,
                query,
                DnsResolver.FLAG_EMPTY,
                { it.run() },
                cancel,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        reply.set(answer)
                        done.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        done.countDown()
                    }
                },
            )
            try {
                if (!done.await(ANSWER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) cancel.cancel()
            } catch (_: InterruptedException) {
                cancel.cancel()
            }
            return reply.get()
        }
    }
}

/** Minimal RFC 1035 DNS packet inspector and reply builder for [GuestDnsServer]. */
internal object DnsPackets {
    const val HEADER = 12
    const val MAX_UDP = 4096
    const val MAX_MESSAGE = 65535
    const val FORMAT_ERROR = 1
    const val SERVER_FAILURE = 2
    const val NOT_IMPLEMENTED = 4
    private const val PLAIN_UDP = 512
    private const val TYPE_A = 1
    private const val TYPE_AAAA = 28
    private const val TYPE_OPT = 41
    private const val CLASS_IN = 1
    private const val TTL_SECONDS = 60

    class Question(val name: String, val type: Int, val dnsClass: Int, val end: Int) {
        val addressSize: Int = when {
            dnsClass != CLASS_IN -> 0
            type == TYPE_A -> 4
            type == TYPE_AAAA -> 16
            else -> 0
        }
    }

    private fun u16(packet: ByteArray, at: Int): Int =
        ((packet[at].toInt() and 0xff) shl 8) or (packet[at + 1].toInt() and 0xff)

    fun isQuery(packet: ByteArray): Boolean =
        packet.size >= HEADER && (packet[2].toInt() and 0x80) == 0

    fun question(packet: ByteArray): Question? {
        if (packet.size < HEADER || u16(packet, 4) != 1) return null
        val name = StringBuilder()
        var at = HEADER
        while (true) {
            if (at >= packet.size) return null
            val len = packet[at++].toInt() and 0xff
            if (len == 0) break
            if (len > 63 || at + len > packet.size || name.length + len > 254) return null
            if (name.isNotEmpty()) name.append('.')
            name.append(String(packet, at, len, Charsets.ISO_8859_1))
            at += len
        }
        if (at + 4 > packet.size) return null
        return Question(name.toString(), u16(packet, at), u16(packet, at + 2), at + 4)
    }

    fun reject(query: ByteArray): ByteArray? = when {
        (query[2].toInt() and 0x78) != 0 -> error(query, NOT_IMPLEMENTED)
        question(query) == null -> error(query, FORMAT_ERROR)
        else -> null
    }

    private fun header(query: ByteArray, end: Int, flags: Int, answers: Int): ByteArray =
        query.copyOf(end).apply {
            this[2] = ((query[2].toInt() and 0x79) or 0x80 or (flags shr 8)).toByte()
            this[3] = (0x80 or (flags and 0xff)).toByte()
            this[4] = 0
            this[5] = if (end > HEADER) 1 else 0
            this[6] = (answers shr 8).toByte()
            this[7] = answers.toByte()
            for (i in 8 until HEADER) this[i] = 0
        }

    fun error(query: ByteArray, code: Int): ByteArray =
        header(query, question(query)?.end ?: HEADER, code, 0)

    fun addresses(query: ByteArray, question: Question, addresses: List<ByteArray>): ByteArray {
        val records = addresses.map { addr ->
            byteArrayOf(
                0xc0.toByte(),
                HEADER.toByte(),
                0,
                question.type.toByte(),
                0,
                CLASS_IN.toByte(),
                0,
                0,
                0,
                TTL_SECONDS.toByte(),
                0,
                addr.size.toByte(),
            ) + addr
        }
        return records.fold(header(query, question.end, 0, records.size)) { acc, rec -> acc + rec }
    }

    fun fitDatagram(query: ByteArray, reply: ByteArray): ByteArray {
        val at = question(query)?.end ?: return reply
        val advertised = u16(query, 6) == 0 && u16(query, 8) == 0 && u16(query, 10) > 0 &&
            at + 5 <= query.size && query[at].toInt() == 0 && u16(query, at + 1) == TYPE_OPT
        val limit = if (advertised) u16(query, at + 3).coerceIn(PLAIN_UDP, MAX_UDP) else PLAIN_UDP
        if (reply.size <= limit) return reply
        return header(query, at, 0x200 or (reply[3].toInt() and 0x0f), 0)
    }
}
