/*
 * DroidLinux - Stylus / Pen input router (hover, pressure, barrel buttons).
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import android.view.MotionEvent
import org.droidlinux.app.wayland.WaylandCompositor
import org.droidlinux.app.wayland.WaylandInputSink

class StylusRouter(private val sink: WaylandInputSink) {
    fun isStylusEvent(event: MotionEvent): Boolean {
        if (event.pointerCount <= 0) return false
        val tool = event.getToolType(0)
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
    }

    fun onStylusEvent(event: MotionEvent): Boolean {
        if (!isStylusEvent(event)) return false
        val x = event.x.toDouble()
        val y = event.y.toDouble()
        val pressure = event.pressure.coerceIn(0f, 1f)
        val button = if ((event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) {
            WaylandCompositor.BTN_RIGHT
        } else {
            WaylandCompositor.BTN_LEFT
        }
        return dispatch(event.actionMasked, x, y, pressure, button)
    }

    fun dispatch(actionMasked: Int, x: Double, y: Double, pressure: Float, button: Int): Boolean {
        val penAction = when (actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_EXIT ->
                WaylandCompositor.PEN_HOVER
            MotionEvent.ACTION_DOWN -> WaylandCompositor.PEN_DOWN
            MotionEvent.ACTION_MOVE -> WaylandCompositor.PEN_MOVE
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> WaylandCompositor.PEN_UP
            else -> return false
        }
        sink.sendPen(penAction, x, y, pressure, button)
        return true
    }
}
