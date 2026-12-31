// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GuestNameServiceTest {
    @Test
    fun encodesNscdV2GetAiResponseWithIpv4AndIpv6() {
        val host = "archive.ubuntu.com\u0000".toByteArray(Charsets.UTF_8)
        val req = ByteBuffer.allocate(12 + host.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2)
            .putInt(14) // GETAI
            .putInt(host.size)
            .put(host)
            .array()

        val ipv4 = byteArrayOf(91, 189.toByte(), 91, 82)
        val ipv6 = ByteArray(16).apply { this[0] = 0x26; this[15] = 0x01 }
        val reply = GuestNameProtocol.respond(DataInputStream(ByteArrayInputStream(req))) { name, size ->
            assertEquals("archive.ubuntu.com", name)
            assertEquals(0, size)
            listOf(ipv4, ipv6)
        }
        assertNotNull(reply)
        val buf = ByteBuffer.wrap(reply!!).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, buf.int) // version
        assertEquals(1, buf.int) // found
        assertEquals(2, buf.int) // count
        assertEquals(20, buf.int) // 4 + 16 address bytes
        assertEquals(0, buf.int) // canon len
        assertEquals(0, buf.int) // h_errno = 0

        val outV4 = ByteArray(4).also { buf.get(it) }
        val outV6 = ByteArray(16).also { buf.get(it) }
        assertArrayEquals(ipv4, outV4)
        assertArrayEquals(ipv6, outV6)
        assertEquals(2.toByte(), buf.get())  // AF_INET
        assertEquals(10.toByte(), buf.get()) // AF_INET6
    }

    @Test
    fun encodesNscdHostNotFoundAndTryAgainErrors() {
        val host = "nonexistent.invalid\u0000".toByteArray(Charsets.UTF_8)
        val req = ByteBuffer.allocate(12 + host.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(2).putInt(14).putInt(host.size).put(host).array()

        val miss = GuestNameProtocol.respond(DataInputStream(ByteArrayInputStream(req))) { _, _ -> emptyList() }!!
        val missBuf = ByteBuffer.wrap(miss).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, missBuf.int)
        assertEquals(0, missBuf.int) // found = 0
        missBuf.position(20)
        assertEquals(1, missBuf.int) // HOST_NOT_FOUND

        val retry = GuestNameProtocol.respond(DataInputStream(ByteArrayInputStream(req))) { _, _ -> null }!!
        val retryBuf = ByteBuffer.wrap(retry).order(ByteOrder.LITTLE_ENDIAN)
        retryBuf.position(20)
        assertEquals(2, retryBuf.int) // TRY_AGAIN
    }

    @Test
    fun parsesDnsQueryAndBuildsAddressAnswerPacket() {
        // Minimal DNS A query for "example.com"
        val query = byteArrayOf(
            0x12, 0x34, // ID
            0x01, 0x00, // RD=1 standard query
            0x00, 0x01, // QDCOUNT=1
            0x00, 0x00, // ANCOUNT=0
            0x00, 0x00, // NSCOUNT=0
            0x00, 0x00, // ARCOUNT=0
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0,
            0x00, 0x01, // QTYPE = A
            0x00, 0x01, // QCLASS = IN
        )
        assertTrue(DnsPackets.isQuery(query))
        val q = DnsPackets.question(query)
        assertNotNull(q)
        assertEquals("example.com", q!!.name)
        assertEquals(4, q.addressSize)

        val ans = DnsPackets.addresses(query, q, listOf(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        assertEquals(0x12.toByte(), ans[0])
        assertEquals(0x34.toByte(), ans[1])
        assertEquals(1, ans[7].toInt()) // ANCOUNT=1
    }
}
