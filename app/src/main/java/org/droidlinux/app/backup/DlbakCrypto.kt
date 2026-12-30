/*
 * DroidLinux - Streaming Argon2id key derivation, chunked AES-256-GCM authenticated
 * encryption/decryption streams, and unencrypted SHA-256 trailer verification streams.
 *
 * Security invariants (SPEC.md §11.2):
 *  - Argon2id (RFC 9106): 65536 KiB memory, 3 iterations, parallelism 2, 16-byte random salt.
 *  - AES-256-GCM per chunk:
 *      Frame:  [uint32 LE plainLen][ciphertext (plainLen bytes)][16B GCM tag]
 *      Nonce:  noncePrefix (8B) || uint32 LE chunkIndex
 *      AAD:    SHA-256(Header JSON) (32B) || uint32 LE chunkIndex || uint8 isFinalChunk (0 or 1)
 *  - Key material and passphrases are zeroized immediately on stream close or error.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.backup

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class BackupAuthenticationException(message: String, cause: Throwable? = null) : IOException(message, cause)

object DlbakCrypto {
    private val secureRandom = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { secureRandom.nextBytes(it) }

    /**
     * Derives a 32-byte AES-256 key from [passphrase] using Argon2id and immediately clears
     * the intermediate UTF-8 password bytes.
     */
    fun deriveKeyArgon2id(passphrase: CharArray, kdf: DlbakKdfSpec): ByteArray {
        require(kdf.alg == "argon2id") { "Unsupported KDF algorithm: ${kdf.alg}" }
        require(kdf.salt.size == DlbakKdfSpec.SALT_BYTES) { "Invalid Argon2id salt length" }

        val pwBytes = charArrayToUtf8Bytes(passphrase)
        val outKey = ByteArray(32)
        try {
            val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(kdf.memKiB)
                .withIterations(kdf.iter)
                .withParallelism(kdf.parallelism)
                .withSalt(kdf.salt)
                .build()
            val gen = Argon2BytesGenerator()
            gen.init(params)
            gen.generateBytes(pwBytes, outKey)
            return outKey
        } finally {
            Arrays.fill(pwBytes, 0)
        }
    }

    internal fun buildChunkNonce(noncePrefix: ByteArray, chunkIndex: Int): ByteArray {
        require(noncePrefix.size == DlbakCipherSpec.NONCE_PREFIX_BYTES)
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(noncePrefix)
            .putInt(chunkIndex)
            .array()
    }

    internal fun buildChunkAad(headerJsonSha256: ByteArray, chunkIndex: Int, isFinal: Boolean): ByteArray {
        require(headerJsonSha256.size == 32)
        return ByteBuffer.allocate(37).order(ByteOrder.LITTLE_ENDIAN)
            .put(headerJsonSha256)
            .putInt(chunkIndex)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()
    }

    private fun charArrayToUtf8Bytes(chars: CharArray): ByteArray {
        val cb = java.nio.CharBuffer.wrap(chars)
        val bb = Charsets.UTF_8.encode(cb)
        val bytes = ByteArray(bb.remaining())
        bb.get(bytes)
        if (bb.hasArray()) Arrays.fill(bb.array(), 0)
        return bytes
    }
}

/**
 * Streaming chunked AES-256-GCM OutputStream implementing SPEC.md §11.2.
 * Always emits a final authenticated chunk with `isFinalChunk = 1` on [close], so any
 * truncation of the ciphertext stream fails authentication on read.
 */
class DlbakEncryptingOutputStream(
    private val downstream: OutputStream,
    keyBytes: ByteArray,
    private val cipherSpec: DlbakCipherSpec,
    private val headerJsonSha256: ByteArray,
) : OutputStream() {
    private val keyCopy = keyBytes.copyOf()
    private val keySpec = SecretKeySpec(keyCopy, "AES")
    private val chunkBuf = ByteArray(cipherSpec.chunkBytes)
    private var chunkPos = 0
    private var chunkIndex = 0
    private var closed = false

    override fun write(b: Int) {
        val single = byteArrayOf(b.toByte())
        write(single, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        check(!closed) { "Stream closed" }
        var offset = off
        var remaining = len
        while (remaining > 0) {
            if (chunkPos == chunkBuf.size) {
                emitChunk(isFinal = false)
            }
            val copyLen = minOf(remaining, chunkBuf.size - chunkPos)
            System.arraycopy(b, offset, chunkBuf, chunkPos, copyLen)
            chunkPos += copyLen
            offset += copyLen
            remaining -= copyLen
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            emitChunk(isFinal = true)
            downstream.flush()
        } finally {
            Arrays.fill(keyCopy, 0)
            Arrays.fill(chunkBuf, 0)
            downstream.close()
        }
    }

    private fun emitChunk(isFinal: Boolean) {
        val plainLen = chunkPos
        chunkPos = 0
        val nonce = DlbakCrypto.buildChunkNonce(cipherSpec.noncePrefix, chunkIndex)
        val aad = DlbakCrypto.buildChunkAad(headerJsonSha256, chunkIndex, isFinal)
        chunkIndex++

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val sealed = cipher.doFinal(chunkBuf, 0, plainLen)

        val lenHdr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(plainLen).array()
        downstream.write(lenHdr)
        downstream.write(sealed)
    }
}

/**
 * Streaming chunked AES-256-GCM InputStream implementing SPEC.md §11.2.
 * Peeks 1 byte ahead after each chunk frame to determine whether it is the final chunk,
 * enforcing authenticated EOF (truncation, reordering, tampering, or wrong passphrase all
 * throw [BackupAuthenticationException]).
 */
class DlbakDecryptingInputStream(
    private val upstream: InputStream,
    keyBytes: ByteArray,
    private val cipherSpec: DlbakCipherSpec,
    private val headerJsonSha256: ByteArray,
) : InputStream() {
    private val keyCopy = keyBytes.copyOf()
    private val keySpec = SecretKeySpec(keyCopy, "AES")
    private var plainBuf = ByteArray(0)
    private var plainPos = 0
    private var chunkIndex = 0
    private var eofReached = false
    private var peekedByte: Int = -2 // -2 = empty, -1 = EOF, >=0 = byte value
    private var closed = false

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (plainPos >= plainBuf.size) {
            if (eofReached) return -1
            if (!readNextChunk()) return -1
        }
        val avail = minOf(len, plainBuf.size - plainPos)
        System.arraycopy(plainBuf, plainPos, b, off, avail)
        plainPos += avail
        return avail
    }

    private fun readNextChunk(): Boolean {
        val hdr = ByteArray(4)
        val first = if (peekedByte != -2) {
            val v = peekedByte
            peekedByte = -2
            v
        } else {
            upstream.read()
        }
        if (first < 0) {
            // Stream ended without ever seeing a final authenticated chunk!
            throw BackupAuthenticationException("Truncated encrypted backup stream (missing final chunk)")
        }
        hdr[0] = first.toByte()
        readExact(hdr, 1, 3)

        val plainLen = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN).int
        if (plainLen < 0 || plainLen > cipherSpec.chunkBytes) {
            throw BackupAuthenticationException("Corrupt encrypted chunk length: $plainLen")
        }

        val sealed = ByteArray(plainLen + DlbakCipherSpec.GCM_TAG_BYTES)
        readExact(sealed, 0, sealed.size)

        // Peek 1 byte to know whether this chunk is the final chunk in the stream
        peekedByte = upstream.read()
        val isFinal = (peekedByte < 0)

        val nonce = DlbakCrypto.buildChunkNonce(cipherSpec.noncePrefix, chunkIndex)
        val aad = DlbakCrypto.buildChunkAad(headerJsonSha256, chunkIndex, isFinal)
        chunkIndex++

        val decrypted = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(sealed)
        } catch (e: GeneralSecurityException) {
            throw BackupAuthenticationException(
                "Backup authentication failed (wrong passphrase, tampered data, or truncated archive)",
                e,
            )
        }

        plainBuf = decrypted
        plainPos = 0
        if (isFinal) {
            eofReached = true
        }
        return plainBuf.isNotEmpty() || !isFinal
    }

    private fun readExact(dst: ByteArray, off: Int, len: Int) {
        var pos = off
        var rem = len
        while (rem > 0) {
            val n = upstream.read(dst, pos, rem)
            if (n < 0) {
                throw BackupAuthenticationException("Truncated encrypted backup chunk")
            }
            pos += n
            rem -= n
        }
    }

    fun verifyAtEnd() {
        val drain = ByteArray(4096)
        while (!eofReached) {
            if (read(drain) < 0) break
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        Arrays.fill(keyCopy, 0)
        Arrays.fill(plainBuf, 0)
        upstream.close()
    }
}

/**
 * Unencrypted payload OutputStream that hashes header + payload with SHA-256 and appends
 * the 32-byte SHA-256 trailer on [close] (SPEC.md §11.2).
 */
class Sha256TrailerOutputStream(
    private val downstream: OutputStream,
    headerJsonBytes: ByteArray,
) : OutputStream() {
    private val digest = MessageDigest.getInstance("SHA-256").apply {
        update(headerJsonBytes)
    }
    private var closed = false

    override fun write(b: Int) {
        digest.update(b.toByte())
        downstream.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        digest.update(b, off, len)
        downstream.write(b, off, len)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            downstream.write(digest.digest())
            downstream.flush()
        } finally {
            downstream.close()
        }
    }
}

/**
 * Streaming InputStream that withholds the last 32 bytes until EOF and verifies them against
 * the running SHA-256 of (headerJsonBytes || payload) on EOF.
 */
class Sha256TrailerInputStream(
    private val upstream: InputStream,
    headerJsonBytes: ByteArray,
) : InputStream() {
    private val digest = MessageDigest.getInstance("SHA-256").apply {
        update(headerJsonBytes)
    }
    private val holdback = ByteArray(TRAILER_BYTES)
    private var holdbackLen = 0
    private var verified = false
    private var eof = false

    private fun fillHoldback(): Boolean {
        while (holdbackLen < TRAILER_BYTES) {
            val n = upstream.read(holdback, holdbackLen, TRAILER_BYTES - holdbackLen)
            if (n < 0) return false
            holdbackLen += n
        }
        return true
    }

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (eof) return -1
        if (len == 0) return 0
        if (holdbackLen < TRAILER_BYTES && !fillHoldback()) {
            throw BackupAuthenticationException("Truncated unencrypted backup (missing 32-byte SHA-256 trailer)")
        }

        val tmp = ByteArray(len)
        val n = upstream.read(tmp, 0, len)
        if (n < 0) {
            verifyTrailer()
            eof = true
            return -1
        }

        if (n >= TRAILER_BYTES) {
            // Emit entire old holdback, plus first (n - 32) bytes of tmp; keep last 32 of tmp as new holdback
            System.arraycopy(holdback, 0, b, off, TRAILER_BYTES)
            val extra = n - TRAILER_BYTES
            if (extra > 0) {
                System.arraycopy(tmp, 0, b, off + TRAILER_BYTES, extra)
            }
            System.arraycopy(tmp, extra, holdback, 0, TRAILER_BYTES)
            digest.update(b, off, n)
            return n
        } else {
            // Emit first n bytes of holdback; shift remaining (32 - n) and append tmp[0..n)
            System.arraycopy(holdback, 0, b, off, n)
            System.arraycopy(holdback, n, holdback, 0, TRAILER_BYTES - n)
            System.arraycopy(tmp, 0, holdback, TRAILER_BYTES - n, n)
            digest.update(b, off, n)
            return n
        }
    }

    fun verifyAtEnd() {
        if (verified) return
        val drain = ByteArray(4096)
        while (read(drain) >= 0) {
            // drain remaining bytes to trigger trailer check
        }
        if (!verified) verifyTrailer()
    }

    private fun verifyTrailer() {
        if (verified) return
        verified = true
        val expected = digest.digest()
        if (!MessageDigest.isEqual(expected, holdback)) {
            throw BackupAuthenticationException("Backup SHA-256 integrity check failed (corrupted or truncated file)")
        }
    }

    override fun close() {
        upstream.close()
    }

    companion object {
        const val TRAILER_BYTES = 32
    }
}
