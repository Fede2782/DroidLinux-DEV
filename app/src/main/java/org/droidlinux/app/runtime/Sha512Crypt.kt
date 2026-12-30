/*
 * DroidLinux - RFC / Ulrich Drepper SHA-512 crypt ($6$) password hashing & verification.
 * 100% compatible with Linux /etc/shadow and glibc crypt_r(3).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays

object Sha512Crypt {
    private const val PREFIX = "\$6\$"
    private const val ROUNDS_PREFIX = "rounds="
    private const val DEFAULT_ROUNDS = 5000
    private const val MIN_ROUNDS = 1000
    private const val MAX_ROUNDS = 999_999_999
    private const val B64 = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val RANDOM = SecureRandom()

    fun generateSalt(length: Int = 16): String {
        val clamped = length.coerceIn(8, 16)
        val out = CharArray(clamped)
        for (i in 0 until clamped) {
            out[i] = B64[RANDOM.nextInt(B64.length)]
        }
        return String(out)
    }

    /**
     * Produces a standard Linux `/etc/shadow` SHA-512 crypt string (`$6$<salt>$<hash>`).
     * Zeroizes internal password byte buffers before returning.
     */
    fun hash(password: CharArray, salt: String = generateSalt(), rounds: Int = DEFAULT_ROUNDS): String {
        val keyBytes = String(password).toByteArray(Charsets.UTF_8)
        val spec = if (rounds != DEFAULT_ROUNDS) {
            "${PREFIX}${ROUNDS_PREFIX}${rounds.coerceIn(MIN_ROUNDS, MAX_ROUNDS)}\$${salt}"
        } else {
            "${PREFIX}${salt}"
        }
        return try {
            crypt(keyBytes, spec)
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    /**
     * Verifies [password] against a stored `/etc/shadow` `$6$` hash using constant-time comparison.
     */
    fun verify(password: CharArray, shadowHash: String): Boolean {
        if (!shadowHash.startsWith(PREFIX)) return false
        if (shadowHash.startsWith("!") || shadowHash.startsWith("*")) return false
        val keyBytes = String(password).toByteArray(Charsets.UTF_8)
        return try {
            val computed = crypt(keyBytes, shadowHash)
            constantTimeEquals(computed, shadowHash)
        } catch (_: Exception) {
            false
        } finally {
            Arrays.fill(keyBytes, 0.toByte())
        }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        if (ab.size != bb.size || ab.isEmpty()) return false
        var diff = 0
        for (i in ab.indices) {
            diff = diff or (ab[i].toInt() xor bb[i].toInt())
        }
        return diff == 0
    }

    internal fun crypt(keyBytes: ByteArray, saltSpec: String): String {
        require(saltSpec.startsWith(PREFIX)) { "Salt specification must start with \$6\$" }
        var rest = saltSpec.substring(PREFIX.length)
        var roundsCustom = false
        var rounds = DEFAULT_ROUNDS
        if (rest.startsWith(ROUNDS_PREFIX)) {
            val dollar = rest.indexOf('$')
            require(dollar > ROUNDS_PREFIX.length) { "Invalid rounds syntax in salt" }
            rounds = rest.substring(ROUNDS_PREFIX.length, dollar).toInt().coerceIn(MIN_ROUNDS, MAX_ROUNDS)
            roundsCustom = true
            rest = rest.substring(dollar + 1)
        }
        val saltEnd = rest.indexOf('$').let { if (it < 0) rest.length else it }
        val saltString = rest.substring(0, minOf(saltEnd, 16))
        val saltBytes = saltString.toByteArray(Charsets.UTF_8)
        val keyLen = keyBytes.size
        val saltLen = saltBytes.size

        val ctx = MessageDigest.getInstance("SHA-512")
        ctx.update(keyBytes)
        ctx.update(saltBytes)

        val altCtx = MessageDigest.getInstance("SHA-512")
        altCtx.update(keyBytes)
        altCtx.update(saltBytes)
        altCtx.update(keyBytes)
        var altResult = altCtx.digest()

        var cnt = keyLen
        while (cnt > 64) {
            ctx.update(altResult, 0, 64)
            cnt -= 64
        }
        ctx.update(altResult, 0, cnt)

        cnt = keyLen
        while (cnt > 0) {
            if ((cnt and 1) != 0) {
                ctx.update(altResult, 0, 64)
            } else {
                ctx.update(keyBytes)
            }
            cnt = cnt ushr 1
        }
        altResult = ctx.digest()

        // Produce byte sequence P
        val pCtx = MessageDigest.getInstance("SHA-512")
        repeat(keyLen) { pCtx.update(keyBytes) }
        val tempP = pCtx.digest()
        val pBytes = ByteArray(keyLen)
        var offset = 0
        cnt = keyLen
        while (cnt > 64) {
            System.arraycopy(tempP, 0, pBytes, offset, 64)
            offset += 64
            cnt -= 64
        }
        System.arraycopy(tempP, 0, pBytes, offset, cnt)

        // Produce byte sequence S
        val sCtx = MessageDigest.getInstance("SHA-512")
        val sLoops = 16 + (altResult[0].toInt() and 0xff)
        repeat(sLoops) { sCtx.update(saltBytes) }
        val tempS = sCtx.digest()
        val sBytes = ByteArray(saltLen)
        offset = 0
        cnt = saltLen
        while (cnt > 64) {
            System.arraycopy(tempS, 0, sBytes, offset, 64)
            offset += 64
            cnt -= 64
        }
        System.arraycopy(tempS, 0, sBytes, offset, cnt)

        // Rounds loop
        val loopCtx = MessageDigest.getInstance("SHA-512")
        for (i in 0 until rounds) {
            loopCtx.reset()
            if ((i and 1) != 0) {
                loopCtx.update(pBytes)
            } else {
                loopCtx.update(altResult, 0, 64)
            }
            if (i % 3 != 0) {
                loopCtx.update(sBytes)
            }
            if (i % 7 != 0) {
                loopCtx.update(pBytes)
            }
            if ((i and 1) != 0) {
                loopCtx.update(altResult, 0, 64)
            } else {
                loopCtx.update(pBytes)
            }
            altResult = loopCtx.digest()
        }

        val sb = StringBuilder(128)
        sb.append(PREFIX)
        if (roundsCustom) {
            sb.append(ROUNDS_PREFIX).append(rounds).append('$')
        }
        sb.append(saltString).append('$')

        b64From24Bit(altResult[0], altResult[21], altResult[42], 4, sb)
        b64From24Bit(altResult[22], altResult[43], altResult[1], 4, sb)
        b64From24Bit(altResult[44], altResult[2], altResult[23], 4, sb)
        b64From24Bit(altResult[3], altResult[24], altResult[45], 4, sb)
        b64From24Bit(altResult[25], altResult[46], altResult[4], 4, sb)
        b64From24Bit(altResult[47], altResult[5], altResult[26], 4, sb)
        b64From24Bit(altResult[6], altResult[27], altResult[48], 4, sb)
        b64From24Bit(altResult[28], altResult[49], altResult[7], 4, sb)
        b64From24Bit(altResult[50], altResult[8], altResult[29], 4, sb)
        b64From24Bit(altResult[9], altResult[30], altResult[51], 4, sb)
        b64From24Bit(altResult[31], altResult[52], altResult[10], 4, sb)
        b64From24Bit(altResult[53], altResult[11], altResult[32], 4, sb)
        b64From24Bit(altResult[12], altResult[33], altResult[54], 4, sb)
        b64From24Bit(altResult[34], altResult[55], altResult[13], 4, sb)
        b64From24Bit(altResult[56], altResult[14], altResult[35], 4, sb)
        b64From24Bit(altResult[15], altResult[36], altResult[57], 4, sb)
        b64From24Bit(altResult[37], altResult[58], altResult[16], 4, sb)
        b64From24Bit(altResult[59], altResult[17], altResult[38], 4, sb)
        b64From24Bit(altResult[18], altResult[39], altResult[60], 4, sb)
        b64From24Bit(altResult[40], altResult[61], altResult[19], 4, sb)
        b64From24Bit(altResult[62], altResult[20], altResult[41], 4, sb)
        b64From24Bit(0, 0, altResult[63], 2, sb)

        Arrays.fill(pBytes, 0.toByte())
        Arrays.fill(sBytes, 0.toByte())
        Arrays.fill(tempP, 0.toByte())
        Arrays.fill(tempS, 0.toByte())
        return sb.toString()
    }

    private fun b64From24Bit(b2: Byte, b1: Byte, b0: Byte, n: Int, sb: StringBuilder) {
        var w = ((b2.toInt() and 0xff) shl 16) or
            ((b1.toInt() and 0xff) shl 8) or
            (b0.toInt() and 0xff)
        repeat(n) {
            sb.append(B64[w and 0x3f])
            w = w ushr 6
        }
    }
}
