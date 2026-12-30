/*
 * DroidLinux - CameraX/Camera2 lifecycle-aware foreground camera bridge service.
 * Exposes internal Android cameras (Front / Back / Auto) to Linux guest PipeWire
 * (droidlinux-camd) and V4L2 shim (libv4l2_droidlinux.so) over files/camera/cam.sock
 * and a triple-buffered memfd ring.
 *
 * Activates FOREGROUND_SERVICE_TYPE_CAMERA and binds CameraX ONLY while a Linux client
 * actively holds the stream open and the privacy kill-switch is off.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.camera

import android.Manifest
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import org.droidlinux.app.DroidLinuxApp
import org.droidlinux.app.R
import org.droidlinux.app.prefs.SetupPrefs
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CameraBridgeService : LifecycleService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "droidlinux-cam-analysis").apply { isDaemon = true }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeLens: CameraLens = CameraLens.AUTO
    private var activeProfile: CameraProfile = CameraProfile.HD_720P
    private var privacyMuted: Boolean = false
    private var clientStreaming: Boolean = false
    private var requestedWidth: Int = 1280
    private var requestedHeight: Int = 720
    private var serverStarted: Boolean = false

    private val privacyBlackTicker = object : Runnable {
        override fun run() {
            if (clientStreaming && privacyMuted) {
                CameraBridgeNative.nativeWriteBlackFrame(SystemClock.elapsedRealtimeNanos())
                mainHandler.postDelayed(this, 100L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val prefs = SetupPrefs(this)
        activeLens = CameraLens.fromKey(prefs.getCameraLens())
        activeProfile = CameraProfile.fromKey(prefs.getCameraProfile())
        privacyMuted = !prefs.isCameraEnabled()

        CameraBridgeNative.ensureLoaded()
        CameraBridgeNative.setStreamListener(object : CameraBridgeNative.StreamListener {
            override fun onStreamRequested(width: Int, height: Int, fps: Int, pixelFormatFourcc: Int) {
                mainHandler.post {
                    requestedWidth = width
                    requestedHeight = height
                    clientStreaming = true
                    if (privacyMuted) {
                        unbindCameraHardware()
                        startPrivacyBlackFeed()
                    } else {
                        bindCameraHardware()
                    }
                }
            }

            override fun onStreamStopped() {
                mainHandler.post {
                    clientStreaming = false
                    stopPrivacyBlackFeed()
                    unbindCameraHardware()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        })

        val sock = socketFile(this)
        sock.parentFile?.mkdirs()
        val rc = CameraBridgeNative.nativeStartServer(
            sock.absolutePath,
            "DroidLinux Camera",
            activeLens.protoId,
        )
        serverStarted = (rc == 0)
        CameraBridgeNative.nativeUpdateMetadata("DroidLinux Camera", activeLens.protoId, privacyMuted)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                clientStreaming = false
                stopPrivacyBlackFeed()
                unbindCameraHardware()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SET_PRIVACY_MUTED -> {
                val muted = intent.getBooleanExtra(EXTRA_PRIVACY_MUTED, false)
                applyPrivacyMute(muted)
            }
            ACTION_SET_LENS -> {
                val lens = CameraLens.fromKey(intent.getStringExtra(EXTRA_LENS))
                applyLens(lens)
            }
            ACTION_SET_PROFILE -> {
                val profile = CameraProfile.fromKey(intent.getStringExtra(EXTRA_PROFILE))
                activeProfile = profile
                if (clientStreaming && !privacyMuted) {
                    bindCameraHardware()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        clientStreaming = false
        stopPrivacyBlackFeed()
        unbindCameraHardware()
        CameraBridgeNative.setStreamListener(null)
        if (serverStarted) {
            CameraBridgeNative.nativeStopServer()
            serverStarted = false
        }
        analysisExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun applyPrivacyMute(muted: Boolean) {
        privacyMuted = muted
        CameraBridgeNative.nativeUpdateMetadata("DroidLinux Camera", activeLens.protoId, privacyMuted)
        if (!clientStreaming) return
        if (privacyMuted) {
            unbindCameraHardware()
            stopForeground(STOP_FOREGROUND_REMOVE)
            startPrivacyBlackFeed()
        } else {
            stopPrivacyBlackFeed()
            bindCameraHardware()
        }
    }

    private fun applyLens(lens: CameraLens) {
        activeLens = lens
        CameraBridgeNative.nativeUpdateMetadata("DroidLinux Camera", activeLens.protoId, privacyMuted)
        if (clientStreaming && !privacyMuted) {
            bindCameraHardware()
        }
    }

    private fun startPrivacyBlackFeed() {
        mainHandler.removeCallbacks(privacyBlackTicker)
        mainHandler.post(privacyBlackTicker)
    }

    private fun stopPrivacyBlackFeed() {
        mainHandler.removeCallbacks(privacyBlackTicker)
    }

    private fun bindCameraHardware() {
        val hasCameraPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCameraPerm) {
            Log.w(TAG, "CAMERA permission not granted; falling back to privacy black frames")
            startPrivacyBlackFeed()
            return
        }

        startForeground(
            NOTIFICATION_ID,
            buildCameraNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
        )

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener
            cameraProvider = provider
            if (!clientStreaming || privacyMuted) {
                provider.unbindAll()
                return@addListener
            }

            val selector = resolveCameraSelector(provider, activeLens)
            val isFront = selector == CameraSelector.DEFAULT_FRONT_CAMERA
            val targetSize = Size(
                requestedWidth.coerceAtMost(activeProfile.width),
                requestedHeight.coerceAtMost(activeProfile.height),
            )
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        targetSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                    ),
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()

            analysis.setAnalyzer(analysisExecutor) { image ->
                forwardFrame(image, mirrorX = isFront)
            }

            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, analysis)
            }.onFailure { err ->
                Log.w(TAG, "Failed to bind CameraX", err)
                startPrivacyBlackFeed()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun forwardFrame(image: ImageProxy, mirrorX: Boolean) {
        try {
            if (!clientStreaming || privacyMuted) return
            val planes = image.planes
            if (planes.size < 3) return
            CameraBridgeNative.nativeWriteYuvFrame(
                planes[0].buffer, planes[0].rowStride, planes[0].pixelStride,
                planes[1].buffer, planes[1].rowStride, planes[1].pixelStride,
                planes[2].buffer, planes[2].rowStride, planes[2].pixelStride,
                image.width,
                image.height,
                image.imageInfo.rotationDegrees,
                mirrorX,
                image.imageInfo.timestamp,
            )
        } finally {
            image.close()
        }
    }

    private fun unbindCameraHardware() {
        runCatching { cameraProvider?.unbindAll() }
    }

    private fun resolveCameraSelector(provider: ProcessCameraProvider, lens: CameraLens): CameraSelector =
        when (lens) {
            CameraLens.FRONT ->
                if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
            CameraLens.BACK ->
                if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
            CameraLens.AUTO ->
                if (provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
        }

    private fun buildCameraNotification(): Notification =
        Notification.Builder(this, DroidLinuxApp.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_shortcut_settings)
            .setContentTitle("DroidLinux Camera Active")
            .setContentText("Streaming internal camera (${activeLens.displayName}) to Linux")
            .setOngoing(true)
            .build()

    companion object {
        private const val TAG = "CameraBridgeService"
        private const val NOTIFICATION_ID = 1002
        const val SOCKET_NAME = "cam.sock"

        const val ACTION_START = "org.droidlinux.app.camera.START"
        const val ACTION_STOP = "org.droidlinux.app.camera.STOP"
        const val ACTION_SET_PRIVACY_MUTED = "org.droidlinux.app.camera.SET_PRIVACY_MUTED"
        const val ACTION_SET_LENS = "org.droidlinux.app.camera.SET_LENS"
        const val ACTION_SET_PROFILE = "org.droidlinux.app.camera.SET_PROFILE"

        const val EXTRA_PRIVACY_MUTED = "privacy_muted"
        const val EXTRA_LENS = "lens"
        const val EXTRA_PROFILE = "profile"

        fun socketFile(context: Context): File =
            File(File(context.filesDir, "camera"), SOCKET_NAME)

        fun guestBind(context: Context): String =
            "${socketFile(context).parentFile!!.absolutePath}:/run/droidlinux/camera"
    }
}
