/*
 * DroidLinux - Direct-to-Desktop launcher activity.
 * Boots directly into KDE Plasma 6 Wayland once setup is complete, or redirects
 * to SetupActivity on first boot. Hosts the Wayland compositor SurfaceView,
 * desktop input routers (touch/trackpad/mouse/stylus/keyboard/IME/clipboard),
 * and the minimal Material 3 Expressive floating desktop helper overlay.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.droidlinux.app.audio.DirectAudioRelayComponent
import org.droidlinux.app.audio.PulseAudioComponent
import org.droidlinux.app.camera.CameraBridgeService
import org.droidlinux.app.input.SessionClipboard
import org.droidlinux.app.input.SessionTextInput
import org.droidlinux.app.input.StylusRouter
import org.droidlinux.app.input.TouchInputRouter
import org.droidlinux.app.input.TouchMode
import org.droidlinux.app.prefs.SetupPrefs
import org.droidlinux.app.service.LinuxSessionService
import org.droidlinux.app.ui.overlay.DesktopHelperOverlay
import org.droidlinux.app.ui.theme.DroidLinuxTheme
import org.droidlinux.app.wayland.CompositorHost
import org.droidlinux.app.wayland.NativeWaylandInputSink
import org.droidlinux.app.wayland.WaylandCompositor
import java.io.File

class MainSessionActivity : ComponentActivity() {
    private lateinit var prefs: SetupPrefs
    private lateinit var touchRouter: TouchInputRouter
    private lateinit var stylusRouter: StylusRouter
    private lateinit var textInput: SessionTextInput
    private lateinit var clipboard: SessionClipboard
    private lateinit var pulseAudio: PulseAudioComponent
    private lateinit var directAudioRelay: DirectAudioRelayComponent
    private var imeBridgeView: DesktopImeView? = null
    private var desktopSurfaceView: SurfaceView? = null

    private var touchModeState by mutableStateOf(TouchMode.TRACKPAD)
    private var keyboardVisibleState by mutableStateOf(false)
    private var micEnabledState by mutableStateOf(true)
    private var cameraEnabledState by mutableStateOf(true)
    private var stickyModifiersState by mutableStateOf<Set<Int>>(emptySet())
    private var lastMouseButtons = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = SetupPrefs(this)
        if (!prefs.isSetupComplete()) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }

        touchModeState = TouchMode.fromKey(prefs.getTouchMode())
        micEnabledState = prefs.isMicEnabled()
        cameraEnabledState = prefs.isCameraEnabled()
        touchRouter = TouchInputRouter(NativeWaylandInputSink, mode = touchModeState)
        stylusRouter = StylusRouter(NativeWaylandInputSink)
        textInput = SessionTextInput(NativeWaylandInputSink)
        clipboard = SessionClipboard(this, NativeWaylandInputSink)

        val audioDir = File(filesDir, "pulseaudio").apply { mkdirs() }
        val micFifo = File(audioDir, "mic.fifo")
        pulseAudio = PulseAudioComponent(micFifo)
        directAudioRelay = DirectAudioRelayComponent(File(audioDir, "directaudio.sock"), micFifo)

        enableEdgeToEdge()
        enterImmersiveDesktop()
        startForegroundService(
            Intent(this, LinuxSessionService::class.java).setAction(LinuxSessionService.ACTION_START)
        )
        pulseAudio.start(this)
        directAudioRelay.start(this)
        directAudioRelay.setMicEnabled(micEnabledState)
        startService(Intent(this, CameraBridgeService::class.java).setAction(CameraBridgeService.ACTION_START))

        WaylandCompositor.setTextInputListener { active, _, _ ->
            runOnUiThread {
                if (active) {
                    showSoftKeyboard()
                } else if (keyboardVisibleState) {
                    hideSoftKeyboard()
                }
            }
        }

        setContent {
            DroidLinuxTheme {
                Box(modifier = Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx -> buildDesktopHostContainer(ctx) },
                    )

                    if (prefs.isFloatingOverlayVisible()) {
                        DesktopHelperOverlay(
                            touchMode = touchModeState,
                            keyboardVisible = keyboardVisibleState,
                            micEnabled = micEnabledState,
                            cameraEnabled = cameraEnabledState,
                            stickyModifiers = stickyModifiersState,
                            onToggleKeyboard = {
                                if (keyboardVisibleState) hideSoftKeyboard() else showSoftKeyboard()
                            },
                            onToggleTouchMode = {
                                val next = if (touchModeState == TouchMode.TRACKPAD) {
                                    TouchMode.DIRECT_TOUCH
                                } else {
                                    TouchMode.TRACKPAD
                                }
                                touchModeState = next
                                touchRouter.mode = next
                                prefs.setTouchMode(next.key)
                            },
                            onToggleMic = {
                                val next = !micEnabledState
                                micEnabledState = next
                                prefs.setMicEnabled(next)
                                directAudioRelay.setMicEnabled(next)
                                pulseAudio.setMicSuspended(!next)
                            },
                            onToggleCamera = {
                                val next = !cameraEnabledState
                                cameraEnabledState = next
                                prefs.setCameraEnabled(next)
                                startService(
                                    Intent(this@MainSessionActivity, CameraBridgeService::class.java)
                                        .setAction(CameraBridgeService.ACTION_SET_PRIVACY_MUTED)
                                        .putExtra(CameraBridgeService.EXTRA_PRIVACY_MUTED, !next)
                                )
                            },
                            onOpenSettings = {
                                startActivity(Intent(this@MainSessionActivity, SettingsActivity::class.java))
                            },
                            onRestartSession = { restartDesktopSession() },
                            onShutdownSession = { shutdownDesktopSession() },
                            onExtraKeyPress = { spec ->
                                if (spec.isModifier) {
                                    textInput.toggleStickyModifier(spec.evdevCode)
                                } else {
                                    textInput.tapKey(spec.evdevCode)
                                }
                                stickyModifiersState = textInput.activeStickyModifiers()
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::clipboard.isInitialized) {
            clipboard.start()
        }
        if (::pulseAudio.isInitialized) {
            pulseAudio.setSinkSuspended(false)
            pulseAudio.setMicSuspended(!micEnabledState)
        }
        if (::directAudioRelay.isInitialized) {
            directAudioRelay.setOutputEnabled(true)
            directAudioRelay.setMicEnabled(micEnabledState)
        }
        CompositorHost.resumeVsync()
    }

    override fun onPause() {
        super.onPause()
        CompositorHost.pauseVsync()
        if (::directAudioRelay.isInitialized) {
            directAudioRelay.setMicEnabled(false)
            directAudioRelay.setOutputEnabled(false)
        }
        if (::pulseAudio.isInitialized) {
            pulseAudio.setMicSuspended(true)
            pulseAudio.setSinkSuspended(true)
        }
        if (::clipboard.isInitialized) {
            clipboard.stop()
        }
    }

    override fun onDestroy() {
        WaylandCompositor.setTextInputListener(null)
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::textInput.isInitialized) {
            val code = event.keyCode
            if (code != KeyEvent.KEYCODE_VOLUME_UP &&
                code != KeyEvent.KEYCODE_VOLUME_DOWN &&
                code != KeyEvent.KEYCODE_POWER
            ) {
                val handled = when (event.action) {
                    KeyEvent.ACTION_DOWN -> textInput.handleHardwareKey(code, true)
                    KeyEvent.ACTION_UP -> textInput.handleHardwareKey(code, false)
                    else -> false
                }
                if (handled) {
                    stickyModifiersState = textInput.activeStickyModifiers()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun buildDesktopHostContainer(context: Context): FrameLayout {
        val container = FrameLayout(context)

        val imeView = DesktopImeView(context, textInput) {
            stickyModifiersState = textInput.activeStickyModifiers()
        }
        imeBridgeView = imeView
        container.addView(imeView, FrameLayout.LayoutParams(1, 1))

        val surfaceView = SurfaceView(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val w = width.coerceAtLeast(1)
                    val h = height.coerceAtLeast(1)
                    touchRouter.updateOutputSize(w, h)
                    CompositorHost.startOrAttach(
                        context = this@MainSessionActivity,
                        surface = holder.surface,
                        xdgRuntimeDir = xdgRuntimeDir(),
                        width = w,
                        height = h,
                        scale = 1,
                    )
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    if (width > 0 && height > 0) {
                        touchRouter.updateOutputSize(width, height)
                        CompositorHost.resizeOutput(width, height, 1)
                    }
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    CompositorHost.detachSurface()
                }
            })

            setOnTouchListener { _, event -> handlePointerMotion(event) }
            setOnGenericMotionListener { _, event -> handleGenericMotion(event) }
        }
        desktopSurfaceView = surfaceView
        container.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        return container
    }

    private fun handlePointerMotion(event: MotionEvent): Boolean {
        if (stylusRouter.isStylusEvent(event)) {
            return stylusRouter.onStylusEvent(event)
        }
        if (isMouseEvent(event)) {
            return handleMouseEvent(event)
        }
        return touchRouter.onMotionEvent(event)
    }

    private fun handleGenericMotion(event: MotionEvent): Boolean {
        if (stylusRouter.isStylusEvent(event)) {
            return stylusRouter.onStylusEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (h != 0f || v != 0f) {
                NativeWaylandInputSink.sendScroll(
                    dx = (-h * 15.0),
                    dy = (-v * 15.0),
                    discreteX = if (h != 0f) (if (h > 0f) -1 else 1) else 0,
                    discreteY = if (v != 0f) (if (v > 0f) -1 else 1) else 0,
                )
                return true
            }
        }
        if (isMouseEvent(event)) {
            return handleMouseEvent(event)
        }
        return false
    }

    private fun isMouseEvent(event: MotionEvent): Boolean {
        val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        return tool == MotionEvent.TOOL_TYPE_MOUSE ||
            (event.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
    }

    private fun handleMouseEvent(event: MotionEvent): Boolean {
        val x = event.x.toInt()
        val y = event.y.toInt()
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                NativeWaylandInputSink.sendPointer(WaylandCompositor.PTR_MOTION, x, y, 0)
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_DOWN -> {
                val buttons = event.buttonState
                val changed = buttons and lastMouseButtons.inv()
                lastMouseButtons = buttons
                val btn = mapMouseButton(if (changed != 0) changed else buttons)
                NativeWaylandInputSink.sendPointer(WaylandCompositor.PTR_BUTTON_DOWN, x, y, btn)
            }
            MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_UP -> {
                val buttons = event.buttonState
                val released = lastMouseButtons and buttons.inv()
                lastMouseButtons = buttons
                val btn = mapMouseButton(if (released != 0) released else MotionEvent.BUTTON_PRIMARY)
                NativeWaylandInputSink.sendPointer(WaylandCompositor.PTR_BUTTON_UP, x, y, btn)
            }
            else -> return false
        }
        return true
    }

    private fun mapMouseButton(buttonMask: Int): Int = when {
        (buttonMask and MotionEvent.BUTTON_SECONDARY) != 0 -> WaylandCompositor.BTN_RIGHT
        (buttonMask and MotionEvent.BUTTON_TERTIARY) != 0 -> WaylandCompositor.BTN_MIDDLE
        else -> WaylandCompositor.BTN_LEFT
    }

    private fun showSoftKeyboard() {
        keyboardVisibleState = true
        val view = imeBridgeView ?: return
        view.requestFocus()
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftKeyboard() {
        keyboardVisibleState = false
        val view = imeBridgeView ?: return
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun restartDesktopSession() {
        CompositorHost.stop()
        val sv = desktopSurfaceView
        if (sv != null && sv.holder.surface.isValid) {
            val w = sv.width.coerceAtLeast(1)
            val h = sv.height.coerceAtLeast(1)
            CompositorHost.startOrAttach(
                context = this,
                surface = sv.holder.surface,
                xdgRuntimeDir = xdgRuntimeDir(),
                width = w,
                height = h,
                scale = 1,
            )
        }
    }

    private fun shutdownDesktopSession() {
        CompositorHost.stop()
        if (::directAudioRelay.isInitialized) directAudioRelay.stop()
        if (::pulseAudio.isInitialized) pulseAudio.stop()
        startService(
            Intent(this, CameraBridgeService::class.java).setAction(CameraBridgeService.ACTION_STOP)
        )
        startService(
            Intent(this, LinuxSessionService::class.java).setAction(LinuxSessionService.ACTION_STOP)
        )
        finish()
    }

    private fun xdgRuntimeDir(): File {
        val dir = File(filesDir, "xdg-runtime")
        dir.mkdirs()
        return dir
    }

    private fun enterImmersiveDesktop() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}

/**
 * Invisible focusable IME sink view forwarding Android software keyboard text commits
 * and deletions into Wayland text-input-unstable-v3 / evdev via [SessionTextInput].
 */
private class DesktopImeView(
    context: Context,
    private val textInput: SessionTextInput,
    private val onModifiersUpdated: () -> Unit,
) : View(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) {
                    textInput.commitText(text.toString())
                    onModifiersUpdated()
                }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) {
                    repeat(beforeLength) { textInput.sendBackspace() }
                    onModifiersUpdated()
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                val pressed = event.action == KeyEvent.ACTION_DOWN
                if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                    if (textInput.handleHardwareKey(event.keyCode, pressed)) {
                        onModifiersUpdated()
                        return true
                    }
                }
                return super.sendKeyEvent(event)
            }
        }
    }
}
