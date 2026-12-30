/*
 * DroidLinux - AArch64 ELF seccomp & glibc 2.42+ termios patcher.
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * app/src/main/java/com/droiddeck/launcher/runtime/ElfSeccompPatch.kt,
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Android's app seccomp filter kills processes with SIGSYS for rseq, set_robust_list, and clone3.
 * glibc's dynamic linker invokes the first two before any LD_PRELOAD hook initializes, so we patch
 * the call sites directly inside ld-linux-aarch64.so.1 and libc.so.6:
 * - `svc #0` after `mov x8, #set_robust_list` becomes `nop`
 * - `svc #0` after `mov x8, #rseq` or `#clone3` becomes `mov x0, #-ENOSYS`
 * - glibc 2.42+ `TCGETS2`/`TCSETS2/W2/F2` ioctl constants (blocked by Android SELinux on pts) are
 *   rewritten to `TCGETS`/`TCSETS*` so `isatty()` and interactive shells work cleanly.
 */
object ElfSeccompPatch {
    internal const val SVC = 0xd4000001.toInt()
    internal const val NOP = 0xd503201f.toInt()
    internal const val MOV_X0_ENOSYS = 0x928004a0.toInt()
    internal const val MOV_X8_SET_ROBUST_LIST = 0xd2800c68.toInt()
    internal const val MOV_X8_CLONE3 = 0xd2803668.toInt()
    internal const val MOV_X8_RSEQ = 0xd28024a8.toInt()
    private const val WINDOW = 16

    /** Patches [data] in place and returns the number of call sites changed. */
    fun patch(data: ByteArray): Int {
        if (data.size < 64 ||
            data[0] != 0x7f.toByte() ||
            data[1] != 'E'.code.toByte() ||
            data[2] != 'L'.code.toByte() ||
            data[3] != 'F'.code.toByte() ||
            data[4].toInt() != 2 ||
            data[5].toInt() != 1
        ) return 0

        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        // EM_AARCH64 == 183
        if (buffer.getShort(18).toInt() != 183) return 0

        val phoff = buffer.getLong(32).toInt()
        val phentsize = buffer.getShort(54).toInt() and 0xffff
        val phnum = buffer.getShort(56).toInt() and 0xffff
        var patched = 0

        for (i in 0 until phnum) {
            val at = phoff + i * phentsize
            if (at + 56 > data.size) break
            // PT_LOAD (1) with PF_X (1)
            if (buffer.getInt(at) != 1 || (buffer.getInt(at + 4) and 1) == 0) continue
            val start = (buffer.getLong(at + 8).toInt() + 3) and 3.inv()
            val end = minOf(data.size, buffer.getLong(at + 8).toInt() + buffer.getLong(at + 32).toInt()) and 3.inv()
            var pos = start
            while (pos + 4 <= end) {
                if (patchTermiosRequest(buffer, pos, end)) {
                    patched++
                    pos += 4
                    continue
                }
                val replacement = when (buffer.getInt(pos)) {
                    MOV_X8_SET_ROBUST_LIST -> NOP
                    MOV_X8_CLONE3, MOV_X8_RSEQ -> MOV_X0_ENOSYS
                    else -> null
                }
                if (replacement != null) {
                    var next = pos + 4
                    val limit = minOf(end, pos + 4 + WINDOW * 4)
                    while (next < limit) {
                        val insn = buffer.getInt(next)
                        if (insn == SVC) {
                            buffer.putInt(next, replacement)
                            patched++
                            break
                        }
                        if (insn == MOV_X0_ENOSYS || (insn and 0x1f) == 8) break
                        next += 4
                    }
                }
                pos += 4
            }
        }
        return patched
    }

    private fun patchTermiosRequest(buffer: ByteBuffer, pos: Int, end: Int): Boolean {
        val movz = buffer.getInt(pos)
        if ((movz and 0x7fe00000) != 0x52800000) return false
        val low = (movz ushr 5) and 0xffff
        if (low !in 0x542a..0x542d) return false
        val register = movz and 0x1f
        var next = pos + 4
        while (next < minOf(end, pos + 4 + 4 * 4)) {
            val movk = buffer.getInt(next)
            if ((movk and 0x7fe00000) == 0x72a00000 && (movk and 0x1f) == register) {
                val request = when ((movk ushr 5) and 0xffff) {
                    0x802c -> if (low == 0x542a) 0x5401 else return false
                    0x402c -> if (low != 0x542a) 0x5402 + (low - 0x542b) else return false
                    else -> return false
                }
                buffer.putInt(pos, (movz and 0x1f.inv() and (0xffff shl 5).inv()) or (request shl 5) or register)
                buffer.putInt(next, NOP)
                return true
            }
            if (intArrayOf(0, 5, 10, 16).any { (movk ushr it) and 0x1f == register }) return false
            next += 4
        }
        return false
    }

    /** Patches the file behind [path] (following symlinks) atomically if unpatched sites remain. */
    fun patchFile(path: File): Int {
        val target = path.canonicalFile
        if (!target.isFile) return 0
        val data = target.readBytes()
        val count = patch(data)
        if (count == 0) return 0
        val temp = File(target.parentFile, ".${target.name}.seccomp")
        temp.writeBytes(data)
        temp.setExecutable(true, false)
        temp.setReadable(true, false)
        if (!temp.renameTo(target)) {
            temp.delete()
            throw IOException("Could not replace ${target.path}")
        }
        return count
    }
}
