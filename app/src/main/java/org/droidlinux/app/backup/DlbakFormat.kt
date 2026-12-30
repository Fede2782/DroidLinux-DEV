/*
 * DroidLinux - .dlbak binary container format header & metadata serializer/parser.
 * Matches SPEC.md §11.2 byte-for-byte ("DLBK" magic, uint16 LE version, uint32 LE headerLen,
 * UTF-8 JSON header).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.backup

import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

enum class BackupMode(val wireName: String) {
    FULL("FULL"),
    USERDATA_PKGS("USERDATA_PKGS");

    companion object {
        fun fromWireName(name: String): BackupMode =
            entries.firstOrNull { it.wireName == name }
                ?: throw IOException("Unsupported backup mode: $name")
    }
}

data class DlbakKdfSpec(
    val alg: String = "argon2id",
    val memKiB: Int = DEFAULT_ARGON2_MEM_KIB,
    val iter: Int = DEFAULT_ARGON2_ITER,
    val parallelism: Int = DEFAULT_ARGON2_PARALLELISM,
    val salt: ByteArray,
) {
    companion object {
        const val DEFAULT_ARGON2_MEM_KIB = 65536
        const val DEFAULT_ARGON2_ITER = 3
        const val DEFAULT_ARGON2_PARALLELISM = 2
        const val SALT_BYTES = 16
    }
}

data class DlbakCipherSpec(
    val alg: String = "aes-256-gcm",
    val chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    val noncePrefix: ByteArray,
) {
    companion object {
        const val DEFAULT_CHUNK_BYTES = 65536
        const val NONCE_PREFIX_BYTES = 8
        const val GCM_TAG_BYTES = 16
    }
}

data class DlbakHeader(
    val mode: BackupMode,
    val createdAt: String,
    val appVersionCode: Long,
    val distro: String = "ubuntu-26.04-arm64",
    val username: String,
    val encrypted: Boolean,
    val kdf: DlbakKdfSpec? = null,
    val cipher: DlbakCipherSpec? = null,
    val payloadCompression: String = "zstd",
) {
    fun toJsonBytes(): ByteArray {
        val obj = JSONObject()
        obj.put("mode", mode.wireName)
        obj.put("createdAt", createdAt)
        obj.put("appVersionCode", appVersionCode)
        obj.put("distro", distro)
        obj.put("username", username)
        obj.put("encrypted", encrypted)
        if (encrypted) {
            val k = requireNotNull(kdf) { "Encrypted backup requires KDF spec" }
            val c = requireNotNull(cipher) { "Encrypted backup requires cipher spec" }
            obj.put(
                "kdf",
                JSONObject().apply {
                    put("alg", k.alg)
                    put("memKiB", k.memKiB)
                    put("iter", k.iter)
                    put("parallelism", k.parallelism)
                    put("saltB64", Base64.getEncoder().encodeToString(k.salt))
                },
            )
            obj.put(
                "cipher",
                JSONObject().apply {
                    put("alg", c.alg)
                    put("chunkBytes", c.chunkBytes)
                    put("noncePrefixB64", Base64.getEncoder().encodeToString(c.noncePrefix))
                },
            )
        }
        obj.put("payloadCompression", payloadCompression)
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }

    companion object {
        fun fromJsonBytes(bytes: ByteArray): DlbakHeader {
            val obj = JSONObject(String(bytes, StandardCharsets.UTF_8))
            val encrypted = obj.getBoolean("encrypted")
            val kdf = if (encrypted) {
                val k = obj.getJSONObject("kdf")
                DlbakKdfSpec(
                    alg = k.getString("alg"),
                    memKiB = k.getInt("memKiB"),
                    iter = k.getInt("iter"),
                    parallelism = k.getInt("parallelism"),
                    salt = Base64.getDecoder().decode(k.getString("saltB64")),
                )
            } else null
            val cipher = if (encrypted) {
                val c = obj.getJSONObject("cipher")
                DlbakCipherSpec(
                    alg = c.getString("alg"),
                    chunkBytes = c.getInt("chunkBytes"),
                    noncePrefix = Base64.getDecoder().decode(c.getString("noncePrefixB64")),
                )
            } else null
            return DlbakHeader(
                mode = BackupMode.fromWireName(obj.getString("mode")),
                createdAt = obj.optString("createdAt", ""),
                appVersionCode = obj.optLong("appVersionCode", 0L),
                distro = obj.optString("distro", "ubuntu-26.04-arm64"),
                username = obj.optString("username", ""),
                encrypted = encrypted,
                kdf = kdf,
                cipher = cipher,
                payloadCompression = obj.optString("payloadCompression", "zstd"),
            )
        }
    }
}

data class ParsedDlbakHeader(
    val formatVersion: Int,
    val header: DlbakHeader,
    val headerJsonBytes: ByteArray,
    val headerJsonSha256: ByteArray,
)

object DlbakFormat {
    val MAGIC = byteArrayOf('D'.code.toByte(), 'L'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    const val FORMAT_VERSION: Int = 1
    const val MAX_HEADER_BYTES: Int = 1024 * 1024 // 1 MiB safety cap

    /**
     * Writes the binary preamble ("DLBK" + uint16 LE version + uint32 LE headerLen + headerJson)
     * and returns the exact serialized JSON bytes + SHA-256 hash (used as AAD in encrypted mode).
     */
    fun writeHeader(out: OutputStream, header: DlbakHeader): ParsedDlbakHeader {
        val jsonBytes = header.toJsonBytes()
        require(jsonBytes.size <= MAX_HEADER_BYTES) { "Header exceeds max size" }
        val preamble = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC)
            .putShort(FORMAT_VERSION.toShort())
            .putInt(jsonBytes.size)
            .array()
        out.write(preamble)
        out.write(jsonBytes)
        return ParsedDlbakHeader(
            formatVersion = FORMAT_VERSION,
            header = header,
            headerJsonBytes = jsonBytes,
            headerJsonSha256 = sha256(jsonBytes),
        )
    }

    /**
     * Reads and validates the binary preamble and UTF-8 JSON header from [input], leaving [input]
     * positioned at byte 0 of the payload stream.
     */
    fun readHeader(input: InputStream): ParsedDlbakHeader {
        val dis = DataInputStream(input)
        val preamble = ByteArray(10)
        try {
            dis.readFully(preamble)
        } catch (e: EOFException) {
            throw IOException("Not a valid .dlbak file (truncated header preamble)", e)
        }

        for (i in 0 until 4) {
            if (preamble[i] != MAGIC[i]) {
                throw IOException("Not a valid .dlbak file (bad magic)")
            }
        }
        val buf = ByteBuffer.wrap(preamble, 4, 6).order(ByteOrder.LITTLE_ENDIAN)
        val version = buf.short.toInt() and 0xFFFF
        if (version != FORMAT_VERSION) {
            throw IOException("Unsupported .dlbak format version: $version")
        }
        val headerLen = buf.int
        if (headerLen <= 0 || headerLen > MAX_HEADER_BYTES) {
            throw IOException("Invalid .dlbak header length: $headerLen")
        }
        val jsonBytes = ByteArray(headerLen)
        try {
            dis.readFully(jsonBytes)
        } catch (e: EOFException) {
            throw IOException("Truncated .dlbak header JSON", e)
        }
        val header = runCatching { DlbakHeader.fromJsonBytes(jsonBytes) }.getOrElse {
            throw IOException("Corrupt .dlbak header JSON: ${it.message}", it)
        }
        return ParsedDlbakHeader(
            formatVersion = version,
            header = header,
            headerJsonBytes = jsonBytes,
            headerJsonSha256 = sha256(jsonBytes),
        )
    }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
