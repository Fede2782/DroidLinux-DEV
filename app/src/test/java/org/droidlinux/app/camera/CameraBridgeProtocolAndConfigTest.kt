/*
 * DroidLinux - Unit tests for CameraBridge binary protocol, triple-buffered memfd ring
 * geometry, sensor orientation math, and JNI contract.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

class CameraBridgeProtocolAndConfigTest {
    @Test
    fun ringLayoutCalculatesPageAlignedTripleBufferedYuv420Slots() {
        val hd = CameraRingProtocol.computeRingLayout(1280, 720, CameraPixelFormat.NV12)
        assertEquals(1280 * 720 * 3 / 2, hd.frameBytes)
        assertEquals(0, hd.slotSize % 4096)
        assertTrue(hd.slotSize >= hd.frameBytes)
        assertEquals(3, hd.slotCount)
        assertEquals(4096 + hd.slotSize * 3, hd.totalBytes)
        assertEquals(4096, hd.slotOffset(0))
        assertEquals(4096 + hd.slotSize, hd.slotOffset(1))
        assertEquals(4096 + hd.slotSize * 2, hd.slotOffset(2))

        val fhd = CameraRingProtocol.computeRingLayout(1920, 1080, CameraPixelFormat.I420)
        assertEquals(1920 * 1080 * 3 / 2, fhd.frameBytes)
        assertEquals(0, fhd.slotSize % 4096)
    }

    @Test
    fun wireProtocolEncodesAndDecodesHeadersAndStartStreamPayload() {
        val req = CameraStartRequest(1280, 720, 30, CameraPixelFormat.NV12)
        val packet = CameraRingProtocol.encodeStartRequest(req)
        assertEquals(32, packet.size)

        val hdr = CameraRingProtocol.decodeHeader(packet)
        assertNotNull(hdr)
        assertEquals(CameraRingProtocol.MAGIC, hdr!!.magic)
        assertEquals(CameraRingProtocol.VERSION, hdr.version)
        assertEquals(CameraRingProtocol.CMD_START_STREAM, hdr.type)
        assertEquals(16, hdr.payloadLen)

        val decoded = CameraRingProtocol.decodeStartRequestPayload(packet.copyOfRange(16, 32))
        assertEquals(req, decoded)

        // Corrupt magic rejected
        val bad = packet.copyOf()
        bad[0] = 0
        assertNull(CameraRingProtocol.decodeHeader(bad))
    }

    @Test
    fun cameraRotationComputesUprightDegreesForFrontAndBackSensors() {
        // Back sensor (90 deg) in portrait (0) -> 90; in landscape (90) -> 0
        assertEquals(90, CameraRotation.computeUprightRotation(90, 0, isFrontFacing = false))
        assertEquals(0, CameraRotation.computeUprightRotation(90, 90, isFrontFacing = false))
        assertEquals(180, CameraRotation.computeUprightRotation(90, 270, isFrontFacing = false))

        // Front sensor (270 deg) in portrait (0) -> 270; in landscape (90) -> 0
        assertEquals(270, CameraRotation.computeUprightRotation(270, 0, isFrontFacing = true))
        assertEquals(0, CameraRotation.computeUprightRotation(270, 90, isFrontFacing = true))
        assertEquals(180, CameraRotation.computeUprightRotation(270, 270, isFrontFacing = true))
    }

    @Test
    fun cameraBridgeNativeJniContractAndCallbacksMatch() {
        val cls = CameraBridgeNative::class.java
        val expectedNatives = listOf(
            "nativeStartServer",
            "nativeStopServer",
            "nativeUpdateMetadata",
            "nativeIsClientStreaming",
            "nativeWriteYuvFrame",
            "nativeWriteBlackFrame",
        )
        val declared = cls.declaredMethods.associateBy { it.name }
        for (name in expectedNatives) {
            val m = declared[name]
            assertNotNull("Missing JNI method $name", m)
            assertTrue("$name must be static", Modifier.isStatic(m!!.modifiers))
            assertTrue("$name must be native", Modifier.isNative(m.modifiers))
        }

        var started: List<Int>? = null
        var stopped = false
        CameraBridgeNative.setStreamListener(object : CameraBridgeNative.StreamListener {
            override fun onStreamRequested(width: Int, height: Int, fps: Int, pixelFormatFourcc: Int) {
                started = listOf(width, height, fps, pixelFormatFourcc)
            }

            override fun onStreamStopped() {
                stopped = true
            }
        })

        val onStart = cls.getDeclaredMethod(
            "onStreamRequested",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        onStart.isAccessible = true
        onStart.invoke(null, 1280, 720, 30, CameraPixelFormat.NV12.fourcc)
        assertEquals(listOf(1280, 720, 30, CameraPixelFormat.NV12.fourcc), started)

        val onStop = cls.getDeclaredMethod("onStreamStopped")
        onStop.isAccessible = true
        onStop.invoke(null)
        assertTrue(stopped)
        CameraBridgeNative.setStreamListener(null)
    }
}
