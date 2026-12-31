// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Patches AArch64 ELF executables/libraries (`ld-linux-aarch64.so.1` and `libc.so.6`)
 * in place so they survive Android's application seccomp filter and SELinux PTY policy:
 *
 * 1. `set_robust_list` (`mov x8, #99` followed by `svc #0`): replaced with `nop` because
 *    glibc invokes it before any `LD_PRELOAD` library loads and ignores its return value.
 * 2. `rseq` (`mov x8, #293`) and `clone3` (`mov x8, #435`): `svc #0` replaced with
 *    `mov x0, #-ENOSYS` so glibc cleanly falls back to standard `clone` / non-rseq paths.
 * 3. glibc 2.42+ `TCGETS2` / `TCSETS2` / `TCSETSW2` / `TCSETSF2` ioctl constants: rewritten
 *    to legacy `TCGETS` / `TCSETS` / `TCSETSW` / `TCSETSF` because Android SELinux denies
 *    termios2 ioctls on app-owned PTY slaves (which otherwise breaks `isatty()` in bash).
 */
object ElfSeccompPatch {
    private const val ELF_CLASS_64 = 2
    private const val ELF_DATA_LE = 1
    private const val EM_AARCH64 = 183
    private const val PT_LOAD = 1
    private const val PF_X = 1

    private const val SVC_0 = 0xd4000001.toInt()
    private const val NOP = 0xd503201f.toInt()
    private const val MOV_X0_NEG_ENOSYS = 0x928004a0.toInt()
    private const val MOV_X8_SET_ROBUST_LIST = 0xd2800c68.toInt()
    private const val MOV_X8_RSEQ = 0xd28024a8.toInt()
    private const val MOV_X8_CLONE3 = 0xd2803668.toInt()
    private const val LOOKAHEAD_INSTRUCTIONS = 16

    /**
     * Scans executable `PT_LOAD` segments of [data] in place and returns the total
     * number of instruction sites patched. Idempotent when run multiple times.
     */
    fun patch(data: ByteArray): Int {
        if (!isAArch64LittleEndianElf(data)) return 0

        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = buffer.getLong(32).toInt()
        val phentsize = buffer.getShort(54).toInt() and 0xffff
        val phnum = buffer.getShort(56).toInt() and 0xffff
        if (phoff <= 0 || phentsize < 56 || phnum == 0) return 0

        var patchedCount = 0
        for (i in 0 until phnum) {
            val phOffset = phoff + i * phentsize
            if (phOffset + 56 > data.size) break

            val pType = buffer.getInt(phOffset)
            val pFlags = buffer.getInt(phOffset + 4)
            if (pType != PT_LOAD || (pFlags and PF_X) == 0) continue

            val segOffset = buffer.getLong(phOffset + 8).toInt()
            val segFileSize = buffer.getLong(phOffset + 32).toInt()
            val start = (segOffset + 3) and 3.inv()
            val end = minOf(data.size, segOffset + segFileSize) and 3.inv()

            var pos = start
            while (pos + 4 <= end) {
                if (patchTermios2Request(buffer, pos, end)) {
                    patchedCount++
                    pos += 4
                    continue
                }

                val replacement = when (buffer.getInt(pos)) {
                    MOV_X8_SET_ROBUST_LIST -> NOP
                    MOV_X8_RSEQ, MOV_X8_CLONE3 -> MOV_X0_NEG_ENOSYS
                    else -> null
                }

                if (replacement != null && patchFollowingSvc(buffer, pos, end, replacement)) {
                    patchedCount++
                }
                pos += 4
            }
        }
        return patchedCount
    }

    /**
     * Atomically patches the canonical file at [path] if any unpatched sites exist.
     */
    fun patchFile(path: File): Int {
        val target = path.canonicalFile
        if (!target.isFile) return 0

        val bytes = target.readBytes()
        val count = patch(bytes)
        if (count == 0) return 0

        val temp = File(target.parentFile, ".${target.name}.seccomp.tmp")
        temp.writeBytes(bytes)
        temp.setReadable(true, false)
        temp.setExecutable(true, false)
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("Failed to atomically replace patched ELF: ${target.path}")
        }
        return count
    }

    private fun isAArch64LittleEndianElf(data: ByteArray): Boolean {
        if (data.size < 64) return false
        if (data[0] != 0x7f.toByte() || data[1] != 'E'.code.toByte() ||
            data[2] != 'L'.code.toByte() || data[3] != 'F'.code.toByte()
        ) {
            return false
        }
        if (data[4].toInt() != ELF_CLASS_64 || data[5].toInt() != ELF_DATA_LE) return false
        val machine = ByteBuffer.wrap(data, 18, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xffff
        return machine == EM_AARCH64
    }

    private fun patchFollowingSvc(buffer: ByteBuffer, movPos: Int, segmentEnd: Int, replacement: Int): Boolean {
        var cursor = movPos + 4
        val limit = minOf(segmentEnd, movPos + 4 + LOOKAHEAD_INSTRUCTIONS * 4)
        while (cursor < limit) {
            val insn = buffer.getInt(cursor)
            if (insn == SVC_0) {
                buffer.putInt(cursor, replacement)
                return true
            }
            // Stop if already patched or if x8 is overwritten by another instruction.
            if (insn == MOV_X0_NEG_ENOSYS || (insn and 0x1f) == 8) {
                return false
            }
            cursor += 4
        }
        return false
    }

    private fun patchTermios2Request(buffer: ByteBuffer, pos: Int, end: Int): Boolean {
        val movz = buffer.getInt(pos)
        if ((movz and 0x7fe00000) != 0x52800000) return false
        val low16 = (movz ushr 5) and 0xffff
        if (low16 !in 0x542a..0x542d) return false

        val dstReg = movz and 0x1f
        var cursor = pos + 4
        val limit = minOf(end, pos + 4 + 4 * 4)
        while (cursor < limit) {
            val movk = buffer.getInt(cursor)
            if ((movk and 0x7fe00000) == 0x72a00000 && (movk and 0x1f) == dstReg) {
                val high16 = (movk ushr 5) and 0xffff
                val legacyIoctl = when (high16) {
                    0x802c -> if (low16 == 0x542a) 0x5401 else return false
                    0x402c -> if (low16 != 0x542a) 0x5402 + (low16 - 0x542b) else return false
                    else -> return false
                }
                val rewrittenMovz = (movz and 0x1f.inv() and (0xffff shl 5).inv()) or (legacyIoctl shl 5) or dstReg
                buffer.putInt(pos, rewrittenMovz)
                buffer.putInt(cursor, NOP)
                return true
            }
            // Bail out if any intervening instruction reads or clobbers dstReg.
            if (intArrayOf(0, 5, 10, 16).any { ((movk ushr it) and 0x1f) == dstReg }) {
                return false
            }
            cursor += 4
        }
        return false
    }
}
