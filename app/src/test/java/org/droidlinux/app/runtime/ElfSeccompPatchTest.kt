/*
 * DroidLinux - Unit tests for ElfSeccompPatch (AArch64 seccomp & termios patching).
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class ElfSeccompPatchTest {

    private fun buildAArch64Elf(instructions: IntArray, machine: Short = 183): ByteArray {
        val codeOffset = 128
        val codeSize = instructions.size * 4
        val data = ByteArray(codeOffset + codeSize)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        // ELF64 little-endian header
        data[0] = 0x7f
        data[1] = 'E'.code.toByte()
        data[2] = 'L'.code.toByte()
        data[3] = 'F'.code.toByte()
        data[4] = 2 // ELFCLASS64
        data[5] = 1 // ELFDATA2LSB
        buf.putShort(18, machine) // e_machine = EM_AARCH64 (183)
        buf.putLong(32, 64L)      // e_phoff
        buf.putShort(54, 56)      // e_phentsize
        buf.putShort(56, 1)       // e_phnum

        // Program header 0: PT_LOAD (1), PF_R|PF_X (5)
        buf.putInt(64, 1)
        buf.putInt(68, 5)
        buf.putLong(72, codeOffset.toLong())
        buf.putLong(80, codeOffset.toLong())
        buf.putLong(88, codeOffset.toLong())
        buf.putLong(96, codeSize.toLong())
        buf.putLong(104, codeSize.toLong())

        instructions.forEachIndexed { idx, insn ->
            buf.putInt(codeOffset + idx * 4, insn)
        }
        return data
    }

    @Test
    fun patchesSeccompSyscallsAndGlibcTermios2Idempotently() {
        // movz w1, #0x542a (TCGETS2 low) + movk w1, #0x802c, lsl #16
        val movzTcgets2 = 0x52800000 or (0x542a shl 5) or 1
        val movkTcgets2 = 0x72a00000 or (0x802c shl 5) or 1
        // movz w2, #0x542b (TCSETS2 low) + movk w2, #0x402c, lsl #16
        val movzTcsets2 = 0x52800000 or (0x542b shl 5) or 2
        val movkTcsets2 = 0x72a00000 or (0x402c shl 5) or 2

        val code = intArrayOf(
            ElfSeccompPatch.MOV_X8_SET_ROBUST_LIST,
            ElfSeccompPatch.SVC,
            ElfSeccompPatch.MOV_X8_RSEQ,
            ElfSeccompPatch.SVC,
            ElfSeccompPatch.MOV_X8_CLONE3,
            ElfSeccompPatch.SVC,
            movzTcgets2,
            movkTcgets2,
            movzTcsets2,
            movkTcsets2,
        )

        val elf = buildAArch64Elf(code)
        val patchedCount = ElfSeccompPatch.patch(elf)
        assertEquals(5, patchedCount)

        val buf = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(ElfSeccompPatch.NOP, buf.getInt(128 + 1 * 4))
        assertEquals(ElfSeccompPatch.MOV_X0_ENOSYS, buf.getInt(128 + 3 * 4))
        assertEquals(ElfSeccompPatch.MOV_X0_ENOSYS, buf.getInt(128 + 5 * 4))
        assertEquals(0x52800000 or (0x5401 shl 5) or 1, buf.getInt(128 + 6 * 4))
        assertEquals(ElfSeccompPatch.NOP, buf.getInt(128 + 7 * 4))
        assertEquals(0x52800000 or (0x5402 shl 5) or 2, buf.getInt(128 + 8 * 4))
        assertEquals(ElfSeccompPatch.NOP, buf.getInt(128 + 9 * 4))

        // Second pass must be idempotent (0 changes)
        assertEquals(0, ElfSeccompPatch.patch(elf))
    }

    @Test
    fun ignoresNonAArch64Elf() {
        val x86Elf = buildAArch64Elf(
            intArrayOf(ElfSeccompPatch.MOV_X8_RSEQ, ElfSeccompPatch.SVC),
            machine = 62 // EM_X86_64
        )
        assertEquals(0, ElfSeccompPatch.patch(x86Elf))
    }

    @Test
    fun patchFileAtomicallyUpdatesTarget() {
        val dir = Files.createTempDirectory("elf-seccomp-test").toFile()
        try {
            val lib = File(dir, "libc.so.6")
            lib.writeBytes(buildAArch64Elf(intArrayOf(ElfSeccompPatch.MOV_X8_RSEQ, ElfSeccompPatch.SVC)))
            assertEquals(1, ElfSeccompPatch.patchFile(lib))
            assertEquals(0, ElfSeccompPatch.patchFile(lib))
        } finally {
            dir.deleteRecursively()
        }
    }
}
