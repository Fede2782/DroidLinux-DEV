/*
 * DroidLinux - Unit tests for Direct Touch, Trackpad Mode, and Stylus input routing.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import android.view.MotionEvent
import org.droidlinux.app.wayland.WaylandCompositor
import org.droidlinux.app.wayland.WaylandInputSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingWaylandInputSink : WaylandInputSink {
    val events = mutableListOf<String>()

    override fun sendKey(evdevCode: Int, pressed: Boolean, modifiers: Int) {
        events += "key:$evdevCode:$pressed:$modifiers"
    }

    override fun sendPointer(action: Int, x: Int, y: Int, button: Int) {
        events += "ptr:$action:$x:$y:$button"
    }

    override fun sendScroll(dx: Double, dy: Double, discreteX: Int, discreteY: Int) {
        events += "scroll:${dx.toInt()}:${dy.toInt()}:$discreteX:$discreteY"
    }

    override fun sendTouch(action: Int, pointerId: Int, x: Double, y: Double) {
        events += "touch:$action:$pointerId:${x.toInt()}:${y.toInt()}"
    }

    override fun sendPen(action: Int, x: Double, y: Double, pressure: Float, buttons: Int) {
        events += "pen:$action:${x.toInt()}:${y.toInt()}:$pressure:$buttons"
    }

    override fun setClipboard(utf8: ByteArray) {
        events += "clip:${String(utf8, Charsets.UTF_8)}"
    }

    override fun commitText(text: String) {
        events += "text:$text"
    }

    override fun deleteSurroundingText(beforeBytes: Int, afterBytes: Int) {
        events += "del:$beforeBytes:$afterBytes"
    }
}

class TouchInputRouterTest {
    @Test
    fun directTouchDispatchesNativeMultiTouch() {
        val sink = RecordingWaylandInputSink()
        val router = TouchInputRouter(sink, mode = TouchMode.DIRECT_TOUCH)

        val p0 = TouchPoint(0, 100f, 200f)
        val p1 = TouchPoint(1, 300f, 400f)
        router.onPointerDown(p0, listOf(p0), 100L)
        router.onPointerDown(p1, listOf(p0, p1), 110L)
        router.onPointerMove(listOf(TouchPoint(0, 120f, 210f), p1))
        router.onPointerUp(p1, listOf(p0, p1), 150L)

        assertEquals(
            listOf(
                "touch:${WaylandCompositor.TOUCH_DOWN}:0:100:200",
                "touch:${WaylandCompositor.TOUCH_DOWN}:1:300:400",
                "touch:${WaylandCompositor.TOUCH_MOTION}:0:120:210",
                "touch:${WaylandCompositor.TOUCH_MOTION}:1:300:400",
                "touch:${WaylandCompositor.TOUCH_UP}:1:300:400",
            ),
            sink.events,
        )
    }

    @Test
    fun trackpadSingleFingerTapEmitsLeftClickAndTwoFingerTapEmitsRightClick() {
        val sink = RecordingWaylandInputSink()
        val router = TouchInputRouter(sink, mode = TouchMode.TRACKPAD, outputWidth = 1000, outputHeight = 600)

        // Single finger tap -> left click at center (500, 300)
        val p0 = TouchPoint(0, 200f, 200f)
        router.onPointerDown(p0, listOf(p0), 1000L)
        router.onPointerUp(p0, listOf(p0), 1080L)

        assertEquals(
            listOf(
                "ptr:${WaylandCompositor.PTR_BUTTON_DOWN}:500:300:${WaylandCompositor.BTN_LEFT}",
                "ptr:${WaylandCompositor.PTR_BUTTON_UP}:500:300:${WaylandCompositor.BTN_LEFT}",
            ),
            sink.events,
        )

        sink.events.clear()
        // Two finger tap -> right click
        val a = TouchPoint(0, 200f, 200f)
        val b = TouchPoint(1, 250f, 200f)
        router.onPointerDown(a, listOf(a), 2000L)
        router.onPointerDown(b, listOf(a, b), 2020L)
        router.onPointerUp(b, listOf(a, b), 2090L)
        router.onPointerUp(a, listOf(a), 2110L)

        assertEquals(
            listOf(
                "ptr:${WaylandCompositor.PTR_BUTTON_DOWN}:500:300:${WaylandCompositor.BTN_RIGHT}",
                "ptr:${WaylandCompositor.PTR_BUTTON_UP}:500:300:${WaylandCompositor.BTN_RIGHT}",
            ),
            sink.events,
        )
    }

    @Test
    fun trackpadMoveAndTwoFingerScrollWorkAndClampToBounds() {
        val sink = RecordingWaylandInputSink()
        val router = TouchInputRouter(
            sink,
            mode = TouchMode.TRACKPAD,
            outputWidth = 800,
            outputHeight = 600,
            trackpadSensitivity = 1.0f,
        )

        val start = TouchPoint(0, 100f, 100f)
        router.onPointerDown(start, listOf(start), 0L)
        router.onPointerMove(listOf(TouchPoint(0, 140f, 120f)))
        router.onPointerUp(TouchPoint(0, 140f, 120f), listOf(TouchPoint(0, 140f, 120f)), 400L)

        assertEquals(440f, router.cursorX, 0.01f)
        assertEquals(320f, router.cursorY, 0.01f)
        assertEquals(listOf("ptr:${WaylandCompositor.PTR_MOTION}:440:320:0"), sink.events)

        sink.events.clear()
        val f0 = TouchPoint(0, 100f, 100f)
        val f1 = TouchPoint(1, 200f, 100f)
        router.onPointerDown(f0, listOf(f0), 500L)
        router.onPointerDown(f1, listOf(f0, f1), 510L)
        router.onPointerMove(listOf(TouchPoint(0, 100f, 130f), TouchPoint(1, 200f, 130f)))
        assertTrue(sink.events.any { it == "scroll:0:-30:0:0" })
    }

    @Test
    fun stylusRouterDispatchesHoverDownAndBarrelButton() {
        val sink = RecordingWaylandInputSink()
        val stylus = StylusRouter(sink)

        stylus.dispatch(MotionEvent.ACTION_HOVER_MOVE, 120.0, 240.0, 0.0f, WaylandCompositor.BTN_LEFT)
        stylus.dispatch(MotionEvent.ACTION_DOWN, 120.0, 240.0, 0.75f, WaylandCompositor.BTN_RIGHT)
        stylus.dispatch(MotionEvent.ACTION_UP, 120.0, 240.0, 0.0f, WaylandCompositor.BTN_RIGHT)

        assertEquals(
            listOf(
                "pen:${WaylandCompositor.PEN_HOVER}:120:240:0.0:${WaylandCompositor.BTN_LEFT}",
                "pen:${WaylandCompositor.PEN_DOWN}:120:240:0.75:${WaylandCompositor.BTN_RIGHT}",
                "pen:${WaylandCompositor.PEN_UP}:120:240:0.0:${WaylandCompositor.BTN_RIGHT}",
            ),
            sink.events,
        )
    }
}
