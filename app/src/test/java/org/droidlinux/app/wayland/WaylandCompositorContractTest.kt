/*
 * DroidLinux - Reflection contract test verifying WaylandCompositor JNI methods and
 * static callbacks stay aligned with waylandcomp_jni.c.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.wayland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

class WaylandCompositorContractTest {
    @Test
    fun nativeJniMethodsAndCallbacksExistWithExpectedModifiers() {
        val cls = WaylandCompositor::class.java
        val expectedNatives = listOf(
            "nativeStartWithSurface",
            "nativeSetSurface",
            "nativeStop",
            "nativeIsRunning",
            "nativeResizeOutput",
            "nativeVsync",
            "nativeFrameTimeline",
            "nativeSendKey",
            "nativeSendPointer",
            "nativeSendScroll",
            "nativeSendTouch",
            "nativeSendPen",
            "nativeSetClipboard",
            "nativeCommitText",
            "nativeDeleteSurroundingText",
            "nativeGetDisplayDriver",
            "nativeGetCompositorFault",
            "nativeProtocolSummary",
        )

        val declared = cls.declaredMethods.associateBy { it.name }
        for (name in expectedNatives) {
            val m = declared[name]
            assertNotNull("Missing JNI method $name", m)
            assertTrue("$name must be static", Modifier.isStatic(m!!.modifiers))
            assertTrue("$name must be native", Modifier.isNative(m.modifiers))
        }

        // Verify JNI -> Java static callbacks and listener routing
        var clipReceived: String? = null
        var imeReceived: Triple<Boolean, Int, Int>? = null
        WaylandCompositor.setClipboardListener { clipReceived = String(it, Charsets.UTF_8) }
        WaylandCompositor.setTextInputListener { active, hint, purpose ->
            imeReceived = Triple(active, hint, purpose)
        }

        val onClip = cls.getDeclaredMethod("onClipboardText", ByteArray::class.java)
        onClip.isAccessible = true
        onClip.invoke(null, "plasma6".toByteArray(Charsets.UTF_8))
        assertEquals("plasma6", clipReceived)

        val onIme = cls.getDeclaredMethod("onTextInput", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        onIme.isAccessible = true
        onIme.invoke(null, true, 0, 1)
        assertEquals(Triple(true, 0, 1), imeReceived)

        WaylandCompositor.setClipboardListener(null)
        WaylandCompositor.setTextInputListener(null)
    }

    @Test
    fun compositorHostAndInputSinkDoNotCrashBeforeNativeLibraryLoads() {
        org.junit.Assert.assertFalse(WaylandCompositor.isLoaded())
        // Regression guard for UnsatisfiedLinkError: nativeFrameTimeline when onResume() runs before surfaceCreated()
        CompositorHost.resumeVsync()
        CompositorHost.resizeOutput(1280, 720, 1)
        CompositorHost.detachSurface()
        CompositorHost.stop()

        NativeWaylandInputSink.sendKey(30, true, 0)
        NativeWaylandInputSink.sendPointer(WaylandCompositor.PTR_MOTION, 10, 20, 0)
        NativeWaylandInputSink.sendScroll(0.0, 10.0)
        NativeWaylandInputSink.sendTouch(WaylandCompositor.TOUCH_DOWN, 0, 5.0, 5.0)
        NativeWaylandInputSink.sendPen(WaylandCompositor.PEN_HOVER, 5.0, 5.0, 0.5f, 0)
        NativeWaylandInputSink.setClipboard("hello".toByteArray())
        NativeWaylandInputSink.commitText("hi")
        NativeWaylandInputSink.deleteSurroundingText(1, 0)
    }
}
