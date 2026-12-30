/*
 * DroidLinux - Wayland Compositor lifecycle & Choreographer vsync host.
 * Adapted from DroidDeck CompositorHost.kt (GPL-3.0), streamlined for desktop Android 15-17.
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.wayland

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer
import android.view.Surface
import java.io.File

/**
 * Abstraction over Wayland compositor input/output operations so input routers,
 * clipboard sync, and IME controllers can be unit-tested on JVM without loading JNI.
 */
interface WaylandInputSink {
    fun sendKey(evdevCode: Int, pressed: Boolean, modifiers: Int = 0)
    fun sendPointer(action: Int, x: Int, y: Int, button: Int = 0)
    fun sendScroll(dx: Double, dy: Double, discreteX: Int = 0, discreteY: Int = 0)
    fun sendTouch(action: Int, pointerId: Int, x: Double, y: Double)
    fun sendPen(action: Int, x: Double, y: Double, pressure: Float, buttons: Int)
    fun setClipboard(utf8: ByteArray)
    fun commitText(text: String)
    fun deleteSurroundingText(beforeBytes: Int, afterBytes: Int)
}

object NativeWaylandInputSink : WaylandInputSink {
    private fun ready(): Boolean = WaylandCompositor.isLoaded() && WaylandCompositor.nativeIsRunning()

    override fun sendKey(evdevCode: Int, pressed: Boolean, modifiers: Int) {
        if (ready()) {
            WaylandCompositor.nativeSendKey(evdevCode, pressed, modifiers)
        }
    }

    override fun sendPointer(action: Int, x: Int, y: Int, button: Int) {
        if (ready()) {
            WaylandCompositor.nativeSendPointer(action, x, y, button)
        }
    }

    override fun sendScroll(dx: Double, dy: Double, discreteX: Int, discreteY: Int) {
        if (ready()) {
            WaylandCompositor.nativeSendScroll(dx, dy, discreteX, discreteY)
        }
    }

    override fun sendTouch(action: Int, pointerId: Int, x: Double, y: Double) {
        if (ready()) {
            WaylandCompositor.nativeSendTouch(action, pointerId, x, y)
        }
    }

    override fun sendPen(action: Int, x: Double, y: Double, pressure: Float, buttons: Int) {
        if (ready()) {
            WaylandCompositor.nativeSendPen(action, x, y, pressure, buttons)
        }
    }

    override fun setClipboard(utf8: ByteArray) {
        if (ready()) {
            WaylandCompositor.nativeSetClipboard(utf8)
        }
    }

    override fun commitText(text: String) {
        if (ready()) {
            WaylandCompositor.nativeCommitText(text)
        }
    }

    override fun deleteSurroundingText(beforeBytes: Int, afterBytes: Int) {
        if (ready()) {
            WaylandCompositor.nativeDeleteSurroundingText(beforeBytes, afterBytes)
        }
    }
}

object CompositorHost {
    @Volatile
    private var started = false

    @Volatile
    private var vsyncRunning = false

    @Volatile
    private var vsyncGeneration = 0

    @Volatile
    private var lastWidth = 1280

    @Volatile
    private var lastHeight = 720

    @Volatile
    private var lastScale = 1

    private val vsyncThread: HandlerThread by lazy {
        HandlerThread("droidlinux-vsync", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    }

    private val vsyncHandler: Handler by lazy { Handler(vsyncThread.looper) }

    @Synchronized
    fun startOrAttach(
        context: Context,
        surface: Surface,
        xdgRuntimeDir: File,
        width: Int,
        height: Int,
        scale: Int = 1,
        driverSoPath: String? = null,
    ): Boolean {
        WaylandCompositor.ensureLoaded()
        lastWidth = width.coerceAtLeast(1)
        lastHeight = height.coerceAtLeast(1)
        lastScale = scale.coerceAtLeast(1)

        if (started && WaylandCompositor.nativeIsRunning()) {
            WaylandCompositor.nativeSetSurface(surface, lastWidth, lastHeight)
            resumeVsync()
            return false
        }

        xdgRuntimeDir.mkdirs()
        val keymap = runCatching {
            context.assets.open("wayland/keymap.xkb").bufferedReader().use { it.readText() }
        }.getOrNull()

        val rc = WaylandCompositor.nativeStartWithSurface(
            surface,
            xdgRuntimeDir.absolutePath,
            driverSoPath,
            keymap,
            lastWidth,
            lastHeight,
            lastScale,
        )
        started = (rc == 0)
        if (started) {
            resumeVsync()
        }
        return started
    }

    /** Handles Android 17 adaptive multi-window, rotation, foldable, and external display resizes. */
    @Synchronized
    fun resizeOutput(width: Int, height: Int, scale: Int = lastScale) {
        if (width <= 0 || height <= 0) return
        lastWidth = width
        lastHeight = height
        lastScale = scale.coerceAtLeast(1)
        if (started && WaylandCompositor.isLoaded() && WaylandCompositor.nativeIsRunning()) {
            WaylandCompositor.nativeResizeOutput(lastWidth, lastHeight, lastScale)
        }
    }

    @Synchronized
    fun detachSurface() {
        pauseVsync()
        if (started && WaylandCompositor.isLoaded() && WaylandCompositor.nativeIsRunning()) {
            WaylandCompositor.nativeSetSurface(null, 0, 0)
        }
    }

    @Synchronized
    fun stop() {
        pauseVsync()
        if (started && WaylandCompositor.isLoaded()) {
            WaylandCompositor.nativeStop()
            started = false
        }
    }

    fun resumeVsync() {
        if (vsyncRunning) return
        if (!started || !WaylandCompositor.isLoaded() || !WaylandCompositor.nativeIsRunning()) return
        vsyncRunning = true
        val gen = ++vsyncGeneration
        vsyncHandler.post { postVsync(gen) }
    }

    fun pauseVsync() {
        vsyncRunning = false
        vsyncGeneration++
    }

    private fun postVsync(generation: Int) {
        val choreographer = Choreographer.getInstance()
        // minSdk = 35 guarantees Choreographer.postVsyncCallback (API 33+)
        choreographer.postVsyncCallback { data ->
            if (generation != vsyncGeneration || !vsyncRunning) return@postVsyncCallback
            if (!started || !WaylandCompositor.isLoaded() || !WaylandCompositor.nativeIsRunning()) {
                vsyncRunning = false
                return@postVsyncCallback
            }
            val timelines = data.frameTimelines
            val preferred = data.preferredFrameTimeline
            val period = if (timelines.size > 1) {
                timelines[1].expectedPresentationTimeNanos - timelines[0].expectedPresentationTimeNanos
            } else {
                16_666_666L
            }
            WaylandCompositor.nativeFrameTimeline(
                preferred.expectedPresentationTimeNanos,
                preferred.deadlineNanos,
                period,
            )
            WaylandCompositor.nativeVsync(data.frameTimeNanos)
            if (vsyncRunning && generation == vsyncGeneration) {
                postVsync(generation)
            }
        }
    }
}
