/*
 * DroidLinux - Touch & Trackpad desktop input router.
 * Supports Direct Touch (native Wayland multi-touch) and Trackpad Mode (1-finger relative
 * cursor, 1-finger tap = left click, 2-finger tap = right click, 2-finger drag = scroll).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.input

import android.view.MotionEvent
import org.droidlinux.app.wayland.WaylandCompositor
import org.droidlinux.app.wayland.WaylandInputSink
import kotlin.math.hypot

enum class TouchMode(val key: String, val displayName: String) {
    DIRECT_TOUCH("direct_touch", "Direct Touch"),
    TRACKPAD("trackpad", "Trackpad Mode");

    companion object {
        fun fromKey(key: String?): TouchMode = entries.firstOrNull { it.key == key } ?: TRACKPAD
    }
}

data class TouchPoint(val id: Int, val x: Float, val y: Float)

/**
 * Pure gesture state machine usable both from Android [MotionEvent] and JVM unit tests.
 */
class TouchInputRouter(
    private val sink: WaylandInputSink,
    var mode: TouchMode = TouchMode.TRACKPAD,
    private var outputWidth: Int = 1280,
    private var outputHeight: Int = 720,
    private val tapSlopPx: Float = 18f,
    private val tapTimeoutMs: Long = 260L,
    private val trackpadSensitivity: Float = 1.25f,
) {
    var cursorX: Float = outputWidth / 2f
        private set
    var cursorY: Float = outputHeight / 2f
        private set

    private var gestureStartMs: Long = 0L
    private var maxPointersInGesture: Int = 0
    private var movedBeyondSlop: Boolean = false
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var lastTwoFingerX: Float = 0f
    private var lastTwoFingerY: Float = 0f
    private var twoFingerActive: Boolean = false

    fun updateOutputSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            outputWidth = width
            outputHeight = height
            cursorX = cursorX.coerceIn(0f, (width - 1).toFloat())
            cursorY = cursorY.coerceIn(0f, (height - 1).toFloat())
        }
    }

    fun onMotionEvent(event: MotionEvent): Boolean {
        val points = (0 until event.pointerCount).map { idx ->
            TouchPoint(event.getPointerId(idx), event.getX(idx), event.getY(idx))
        }
        val actionIndex = event.actionIndex
        val activePoint = points.getOrNull(actionIndex) ?: points.firstOrNull() ?: return false
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                onPointerDown(activePoint, points, event.eventTime)
            MotionEvent.ACTION_MOVE ->
                onPointerMove(points)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                onPointerUp(activePoint, points, event.eventTime)
            MotionEvent.ACTION_CANCEL ->
                onCancel()
            else -> false
        }
    }

    fun onPointerDown(active: TouchPoint, all: List<TouchPoint>, timeMs: Long): Boolean {
        if (mode == TouchMode.DIRECT_TOUCH) {
            sink.sendTouch(WaylandCompositor.TOUCH_DOWN, active.id, active.x.toDouble(), active.y.toDouble())
            return true
        }
        if (all.size == 1) {
            gestureStartMs = timeMs
            maxPointersInGesture = 1
            movedBeyondSlop = false
            twoFingerActive = false
            startX = active.x
            startY = active.y
            lastX = active.x
            lastY = active.y
        } else if (all.size >= 2) {
            maxPointersInGesture = maxOf(maxPointersInGesture, all.size)
            twoFingerActive = true
            lastTwoFingerX = (all[0].x + all[1].x) * 0.5f
            lastTwoFingerY = (all[0].y + all[1].y) * 0.5f
        }
        return true
    }

    fun onPointerMove(all: List<TouchPoint>): Boolean {
        if (all.isEmpty()) return false
        if (mode == TouchMode.DIRECT_TOUCH) {
            all.forEach { p ->
                sink.sendTouch(WaylandCompositor.TOUCH_MOTION, p.id, p.x.toDouble(), p.y.toDouble())
            }
            return true
        }
        if (all.size >= 2) {
            val midX = (all[0].x + all[1].x) * 0.5f
            val midY = (all[0].y + all[1].y) * 0.5f
            if (!twoFingerActive) {
                twoFingerActive = true
                lastTwoFingerX = midX
                lastTwoFingerY = midY
                return true
            }
            val dx = midX - lastTwoFingerX
            val dy = midY - lastTwoFingerY
            if (hypot(dx, dy) > tapSlopPx * 0.25f) {
                movedBeyondSlop = true
            }
            lastTwoFingerX = midX
            lastTwoFingerY = midY
            if (dx != 0f || dy != 0f) {
                // Natural two-finger scroll into Wayland pointer axis
                sink.sendScroll(-dx.toDouble(), -dy.toDouble())
            }
            return true
        }

        val p = all[0]
        if (twoFingerActive) {
            twoFingerActive = false
            lastX = p.x
            lastY = p.y
            return true
        }
        val dx = (p.x - lastX) * trackpadSensitivity
        val dy = (p.y - lastY) * trackpadSensitivity
        lastX = p.x
        lastY = p.y
        if (hypot(p.x - startX, p.y - startY) > tapSlopPx) {
            movedBeyondSlop = true
        }
        if (dx != 0f || dy != 0f) {
            cursorX = (cursorX + dx).coerceIn(0f, (outputWidth - 1).coerceAtLeast(0).toFloat())
            cursorY = (cursorY + dy).coerceIn(0f, (outputHeight - 1).coerceAtLeast(0).toFloat())
            sink.sendPointer(WaylandCompositor.PTR_MOTION, cursorX.toInt(), cursorY.toInt(), 0)
        }
        return true
    }

    fun onPointerUp(active: TouchPoint, remainingIncludingUp: List<TouchPoint>, timeMs: Long): Boolean {
        if (mode == TouchMode.DIRECT_TOUCH) {
            sink.sendTouch(WaylandCompositor.TOUCH_UP, active.id, active.x.toDouble(), active.y.toDouble())
            return true
        }
        val remainingCount = (remainingIncludingUp.size - 1).coerceAtLeast(0)
        if (remainingCount == 0) {
            val duration = timeMs - gestureStartMs
            if (!movedBeyondSlop && duration in 0..tapTimeoutMs) {
                val button = if (maxPointersInGesture >= 2) {
                    WaylandCompositor.BTN_RIGHT
                } else {
                    WaylandCompositor.BTN_LEFT
                }
                sink.sendPointer(WaylandCompositor.PTR_BUTTON_DOWN, cursorX.toInt(), cursorY.toInt(), button)
                sink.sendPointer(WaylandCompositor.PTR_BUTTON_UP, cursorX.toInt(), cursorY.toInt(), button)
            }
            twoFingerActive = false
            maxPointersInGesture = 0
        }
        return true
    }

    fun onCancel(): Boolean {
        if (mode == TouchMode.DIRECT_TOUCH) {
            sink.sendTouch(WaylandCompositor.TOUCH_CANCEL, 0, 0.0, 0.0)
        }
        twoFingerActive = false
        maxPointersInGesture = 0
        return true
    }
}
