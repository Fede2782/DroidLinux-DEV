// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ElfSeccompPatchTest {
    private val svc0 = 0xd4000001.toInt()
    private val nop = 0xd503201f.toInt()
    private val movX0Enosys = 0x928004a0.toInt()
    private val movX8SetRobustList = 0xd2800c68.toInt()
    private val movX8Rseq = 0xd28024a8.toInt()
    private val movX8Clone3 = 0xd2803668.toInt()

    private fun buildSyntheticAArch64Elf(instructions: IntArray): ByteArray {
        val headerSize = 64
        val phdrSize = 56
        val codeOffset = 128
        val total = codeOffset + instructions.size * 4
        val data = ByteArray(total)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        // ELF64 little-endian AArch64 header
        data[0] = 0x7f
        data[1] = 'E'.code.toByte()
        data[2] = 'L'.code.toByte()
        data[3] = 'F'.code.toByte()
        data[4] = 2 // ELFCLASS64
        data[5] = 1 // ELFDATA2LSB
        buf.putShort(18, 183) // EM_AARCH64
        buf.putLong(32, headerSize.toLong()) // e_phoff
        buf.putShort(54, phdrSize.toShort()) // e_phentsize
        buf.putShort(56, 1) // e_phnum

        // Single executable PT_LOAD covering codeOffset..total
        buf.putInt(headerSize, 1) // PT_LOAD
        buf.putInt(headerSize + 4, 5) // PF_R | PF_X
        buf.putLong(headerSize + 8, codeOffset.toLong()) // p_offset
        buf.putLong(headerSize + 32, (instructions.size * 4).toLong()) // p_filesz

        instructions.forEachIndexed { idx, insn ->
            buf.putInt(codeOffset + idx * 4, insn)
        }
        return data
    }

    @Test
    fun patchesSeccompBlockedSyscallsAndIsIdempotent() {
        val elf = buildSyntheticAArch64Elf(
            intArrayOf(
                movX8SetRobustList, svc0,
                movX8Rseq, svc0,
                movX8Clone3, svc0,
            ),
        )

        val firstPass = ElfSeccompPatch.patch(elf)
        assertEquals(3, firstPass)

        val buf = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(nop, buf.getInt(128 + 4))
        assertEquals(movX0Enosys, buf.getInt(128 + 12))
        assertEquals(movX0Enosys, buf.getInt(128 + 20))

        // Running a second time must be a no-op.
        val secondPass = ElfSeccompPatch.patch(elf)
        assertEquals(0, secondPass)
    }

    @Test
    fun patchesGlibcTermios2IoctlToLegacyTermios() {
        // movz w1, #0x542a; movk w1, #0x802c, lsl #16 (TCGETS2 -> TCGETS 0x5401)
        val movzTcgets2 = 0x52800000 or (0x542a shl 5) or 1
        val movkTcgets2 = 0x72a00000 or (0x802c shl 5) or 1
        val elf = buildSyntheticAArch64Elf(intArrayOf(movzTcgets2, movkTcgets2))

        val count = ElfSeccompPatch.patch(elf)
        assertEquals(1, count)

        val buf = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN)
        val expectedMovz = 0x52800000 or (0x5401 shl 5) or 1
        assertEquals(expectedMovz, buf.getInt(128))
        assertEquals(nop, buf.getInt(132))
    }

    @Test
    fun ignoresNonElfDataSafely() {
        assertEquals(0, ElfSeccompPatch.patch("not an elf binary".toByteArray()))
    }
}
