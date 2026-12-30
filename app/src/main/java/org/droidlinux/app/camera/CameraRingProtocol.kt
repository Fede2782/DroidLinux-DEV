/*
 * DroidLinux - Binary wire protocol codec & triple-buffer ring geometry matching cam_proto.h.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder

data class CameraMessageHeader(
    val magic: Int,
    val version: Int,
    val type: Int,
    val payloadLen: Int,
)

data class CameraStartRequest(
    val width: Int,
    val height: Int,
    val fps: Int,
    val pixelFormat: CameraPixelFormat,
)

data class CameraRingLayout(
    val width: Int,
    val height: Int,
    val pixelFormat: CameraPixelFormat,
    val slotCount: Int,
    val frameBytes: Int,
    val slotSize: Int,
    val totalBytes: Int,
) {
    fun slotOffset(slotIndex: Int): Int {
        require(slotIndex in 0 until slotCount) { "Invalid slot index $slotIndex" }
        return CameraRingProtocol.RING_DATA_OFFSET + slotIndex * slotSize
    }
}

object CameraRingProtocol {
    const val MAGIC = 0x444C4341 // "DLCA"
    const val VERSION = 1
    const val RING_SLOTS = 3
    const val RING_DATA_OFFSET = 4096
    const val HEADER_BYTES = 16

    const val CMD_HELLO = 1
    const val CMD_START_STREAM = 2
    const val CMD_STOP_STREAM = 3
    const val CMD_PING = 4

    const val RESP_HELLO = 101
    const val RESP_STREAM_STARTED = 102
    const val RESP_FRAME_READY = 103
    const val RESP_STOPPED = 104
    const val RESP_PONG = 105
    const val RESP_ERROR = 199

    fun yuv420FrameBytes(width: Int, height: Int): Int =
        width * height + (width * height) / 2

    fun align4k(bytes: Int): Int = (bytes + 4095) and 4095.inv()

    fun computeRingLayout(
        width: Int,
        height: Int,
        pixelFormat: CameraPixelFormat = CameraPixelFormat.NV12,
        slots: Int = RING_SLOTS,
    ): CameraRingLayout {
        val w = width and 1.inv()
        val h = height and 1.inv()
        val frameBytes = yuv420FrameBytes(w, h)
        val slotSize = align4k(frameBytes)
        return CameraRingLayout(
            width = w,
            height = h,
            pixelFormat = pixelFormat,
            slotCount = slots,
            frameBytes = frameBytes,
            slotSize = slotSize,
            totalBytes = RING_DATA_OFFSET + slotSize * slots,
        )
    }

    fun encodeHeader(type: Int, payloadLen: Int): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC)
            .putInt(VERSION)
            .putInt(type)
            .putInt(payloadLen)
            .array()

    fun decodeHeader(bytes: ByteArray): CameraMessageHeader? {
        if (bytes.size < HEADER_BYTES) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.int
        val version = buf.int
        val type = buf.int
        val payloadLen = buf.int
        if (magic != MAGIC || version != VERSION || payloadLen < 0) return null
        return CameraMessageHeader(magic, version, type, payloadLen)
    }

    fun encodeStartRequest(req: CameraStartRequest): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES + 16)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC)
            .putInt(VERSION)
            .putInt(CMD_START_STREAM)
            .putInt(16)
            .putInt(req.width)
            .putInt(req.height)
            .putInt(req.fps)
            .putInt(req.pixelFormat.fourcc)
            .array()

    fun decodeStartRequestPayload(payload: ByteArray): CameraStartRequest? {
        if (payload.size < 16) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val w = buf.int
        val h = buf.int
        val fps = buf.int
        val fourcc = buf.int
        return CameraStartRequest(w, h, fps, CameraPixelFormat.fromFourcc(fourcc))
    }
}
