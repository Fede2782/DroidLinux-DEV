/*
 * DroidLinux - Orphan guest process watchdog controller (libddwatchdog.so).
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Maintains the shared-memory worker/guest PID table consumed by libddwatchdog.so.
 * If the main Android process dies unexpectedly, stdin EOF wakes libddwatchdog.so
 * to sweep surviving guest workers and their child trees.
 */
object HostWatchdog {
    private const val TAG = "HostWatchdog"
    private const val MAGIC = 0x44445744
    private const val VERSION = 1
    private const val MAX_WORKERS = 128
    private const val MAX_EXTRA = 64
    private const val TOTAL_SLOTS = MAX_WORKERS + MAX_EXTRA
    private const val HEADER_BYTES = 32
    private const val SLOT_BYTES = 16
    private const val TABLE_BYTES = HEADER_BYTES + TOTAL_SLOTS * SLOT_BYTES

    private val lock = Any()
    private var mapped: MappedByteBuffer? = null
    private var watchdogProcess: java.lang.Process? = null

    fun start(context: Context) {
        synchronized(lock) {
            if (watchdogProcess?.isAlive == true) return
            val binary = File(context.applicationInfo.nativeLibraryDir, "libddwatchdog.so")
            if (!binary.isFile) return
            val tableFile = File(context.cacheDir, "droidlinux-watchdog.tbl")
            try {
                RandomAccessFile(tableFile, "rw").use { raf ->
                    raf.setLength(TABLE_BYTES.toLong())
                    val buf = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, TABLE_BYTES.toLong())
                    buf.order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until TABLE_BYTES) buf.put(i, 0)
                    buf.putInt(0, MAGIC)
                    buf.putInt(4, VERSION)
                    buf.putInt(8, Process.myPid())
                    buf.putInt(12, Process.myUid())
                    buf.putLong(16, selfStartTicks(Process.myPid()))
                    buf.putInt(24, TOTAL_SLOTS)
                    buf.putInt(28, 0)
                    mapped = buf
                }
                watchdogProcess = ProcessBuilder(binary.path, "--table", tableFile.path)
                    .redirectErrorStream(true)
                    .start()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start host watchdog", e)
            }
        }
    }

    fun trackWorker(slotIndex: Int, pid: Int, startTicks: Long = selfStartTicks(pid)) {
        if (slotIndex !in 0 until MAX_WORKERS) return
        writeSlot(slotIndex, pid, startTicks)
    }

    fun clearWorker(slotIndex: Int) {
        if (slotIndex !in 0 until MAX_WORKERS) return
        writeSlot(slotIndex, 0, 0L)
    }

    fun trackExtra(pid: Int, startTicks: Long = selfStartTicks(pid)): Int {
        synchronized(lock) {
            val buf = mapped ?: return -1
            for (slot in MAX_WORKERS until TOTAL_SLOTS) {
                val off = HEADER_BYTES + slot * SLOT_BYTES
                if (buf.getInt(off + 8) == 0) {
                    buf.putLong(off, startTicks)
                    buf.putInt(off + 8, pid)
                    buf.putInt(off + 12, buf.getInt(off + 12) + 1)
                    return slot
                }
            }
        }
        return -1
    }

    fun releaseExtra(pid: Int) {
        synchronized(lock) {
            val buf = mapped ?: return
            for (slot in MAX_WORKERS until TOTAL_SLOTS) {
                val off = HEADER_BYTES + slot * SLOT_BYTES
                if (buf.getInt(off + 8) == pid) {
                    buf.putInt(off + 8, 0)
                    buf.putLong(off, 0L)
                }
            }
        }
    }

    fun stopCleanly() {
        synchronized(lock) {
            val proc = watchdogProcess ?: return
            watchdogProcess = null
            runCatching {
                proc.outputStream.write('Q'.code)
                proc.outputStream.flush()
                proc.outputStream.close()
            }
        }
    }

    private fun writeSlot(slot: Int, pid: Int, startTicks: Long) {
        synchronized(lock) {
            val buf = mapped ?: return
            val off = HEADER_BYTES + slot * SLOT_BYTES
            buf.putLong(off, startTicks)
            buf.putInt(off + 8, pid)
            buf.putInt(off + 12, buf.getInt(off + 12) + 1)
        }
    }

    fun selfStartTicks(pid: Int): Long {
        val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return 0L
        val after = stat.substringAfterLast(')', "").trim()
        if (after.isEmpty()) return 0L
        val fields = after.split(' ')
        // Field 3 (state) is index 0; field 22 (starttime) is index 19.
        return fields.getOrNull(19)?.toLongOrNull() ?: 0L
    }
}
