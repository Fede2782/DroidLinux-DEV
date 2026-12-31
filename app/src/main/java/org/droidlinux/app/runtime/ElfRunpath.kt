// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads absolute `DT_RUNPATH` and `DT_RPATH` search directories from a 64-bit
 * little-endian ELF shared object so [NativeGuest.syncLibraryDirs] can mirror
 * them into `/etc/ld.so.conf.d/`.
 */
object ElfRunpath {
    private const val ELF_MAGIC_LE = 0x464c457f
    private const val PT_LOAD = 1
    private const val PT_DYNAMIC = 2
    private const val DT_STRTAB = 5L
    private const val DT_RPATH = 15L
    private const val DT_RUNPATH = 29L

    private data class LoadSegment(val vaddr: Long, val offset: Long, val size: Long)

    fun read(file: File): List<String> {
        if (!file.isFile || file.length() < 64L) return emptyList()

        RandomAccessFile(file, "r").use { raf ->
            val channel = raf.channel
            val header = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
            if (channel.read(header, 0L) < 64) return emptyList()

            if (header.getInt(0) != ELF_MAGIC_LE || header.get(4).toInt() != 2 || header.get(5).toInt() != 1) {
                return emptyList()
            }

            val phoff = header.getLong(32)
            val phentsize = header.getShort(54).toInt() and 0xffff
            val phnum = header.getShort(56).toInt() and 0xffff
            if (phnum == 0 || phnum > 128 || phentsize < 56) return emptyList()

            val phTable = ByteBuffer.allocate(phentsize * phnum).order(ByteOrder.LITTLE_ENDIAN)
            if (channel.read(phTable, phoff) < phTable.capacity()) return emptyList()

            val loadSegments = ArrayList<LoadSegment>()
            var dynOffset = -1L
            var dynSize = 0L

            for (i in 0 until phnum) {
                val base = i * phentsize
                val pType = phTable.getInt(base)
                val pOffset = phTable.getLong(base + 8)
                val pVaddr = phTable.getLong(base + 16)
                val pFilesz = phTable.getLong(base + 32)
                if (pType == PT_LOAD) {
                    loadSegments.add(LoadSegment(pVaddr, pOffset, pFilesz))
                } else if (pType == PT_DYNAMIC) {
                    dynOffset = pOffset
                    dynSize = pFilesz
                }
            }

            if (dynOffset < 0L || dynSize <= 0L || dynSize > (1L shl 20)) return emptyList()

            val dynamic = ByteBuffer.allocate(dynSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
            if (channel.read(dynamic, dynOffset) < 16) return emptyList()

            var strtabVaddr = -1L
            val nameOffsets = ArrayList<Long>()
            var cursor = 0
            while (cursor + 16 <= dynamic.capacity()) {
                val tag = dynamic.getLong(cursor)
                val value = dynamic.getLong(cursor + 8)
                if (tag == 0L) break
                when (tag) {
                    DT_STRTAB -> strtabVaddr = value
                    DT_RPATH, DT_RUNPATH -> nameOffsets.add(value)
                }
                cursor += 16
            }

            if (strtabVaddr < 0L || nameOffsets.isEmpty()) return emptyList()
            val strtabFileOffset = loadSegments
                .firstOrNull { strtabVaddr >= it.vaddr && strtabVaddr < it.vaddr + it.size }
                ?.let { strtabVaddr - it.vaddr + it.offset }
                ?: return emptyList()

            val results = ArrayList<String>()
            for (strOffset in nameOffsets) {
                val buf = ByteBuffer.allocate(4096)
                val readBytes = channel.read(buf, strtabFileOffset + strOffset)
                if (readBytes <= 0) continue

                val bytes = buf.array()
                var end = 0
                while (end < readBytes && bytes[end].toInt() != 0) end++
                val raw = String(bytes, 0, end, Charsets.UTF_8)
                raw.split(':')
                    .filter { it.startsWith("/") }
                    .forEach { results.add(it.trimEnd('/')) }
            }
            return results
        }
    }
}
