/*
 * DroidLinux - Isolated Hardware Accelerator Bridge Services (:accel_gpu, :accel_npu).
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Architectural pattern inspired by DroidDeck's isolated :npu service process.
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.accel

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import java.io.File

/**
 * Isolated service process (:accel_gpu) hosting vendor-Bionic GPU accelerator servers
 * (MaliBridge libvkbridge_server.so and virglrenderer/Venus libvirgl_test_server.so) so
 * vendor Mali driver crashes remain isolated from the UI and guest Linux session.
 */
open class AcceleratorBridgeService : Service() {
    open val kind: AcceleratorKind = AcceleratorKind.GPU

    @Volatile
    private var serverProcess: java.lang.Process? = null

    @Volatile
    private var activeBackendId: String = ""

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (getCallingUid() != Process.myUid()) return false
            return when (code) {
                TRANSACTION_PING_KIND -> {
                    reply?.writeString(kind.name)
                    true
                }
                TRANSACTION_STATUS -> {
                    reply?.writeString(activeBackendId)
                    reply?.writeInt(if (serverProcess?.isAlive == true) 1 else 0)
                    true
                }
                TRANSACTION_START_SERVER -> {
                    val backendId = data.readString().orEmpty()
                    val argv = data.createStringArray().orEmpty().toList()
                    val env = data.createStringArray().orEmpty().toList()
                    val workDir = data.readString().orEmpty()
                    val ok = startServerProcess(backendId, argv, env, workDir)
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }
                TRANSACTION_STOP_SERVER -> {
                    stopServerProcess()
                    reply?.writeInt(1)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        stopServerProcess()
        super.onDestroy()
    }

    @Synchronized
    private fun startServerProcess(
        backendId: String,
        argv: List<String>,
        envPairs: List<String>,
        workDir: String,
    ): Boolean {
        stopServerProcess()
        if (argv.isEmpty()) return false
        return try {
            val pb = ProcessBuilder(argv)
                .directory(File(workDir).takeIf { it.isDirectory } ?: filesDir)
                .redirectErrorStream(true)
            val env = pb.environment()
            envPairs.forEach { entry ->
                val idx = entry.indexOf('=')
                if (idx > 0) env[entry.substring(0, idx)] = entry.substring(idx + 1)
            }
            serverProcess = pb.start()
            activeBackendId = backendId
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start isolated $kind server ($backendId)", e)
            activeBackendId = ""
            false
        }
    }

    @Synchronized
    private fun stopServerProcess() {
        val proc = serverProcess
        serverProcess = null
        activeBackendId = ""
        if (proc != null && proc.isAlive) {
            runCatching { proc.destroy() }
            if (proc.isAlive) runCatching { proc.destroyForcibly() }
        }
    }

    companion object {
        private const val TAG = "AcceleratorBridgeSvc"
        const val TRANSACTION_PING_KIND = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_STATUS = IBinder.FIRST_CALL_TRANSACTION + 2
        const val TRANSACTION_START_SERVER = IBinder.FIRST_CALL_TRANSACTION + 3
        const val TRANSACTION_STOP_SERVER = IBinder.FIRST_CALL_TRANSACTION + 4
    }
}

/**
 * Reserved isolated service process (:accel_npu) for future MediaTek NeuroPilot,
 * Samsung Exynos NPU (ENN), and Android NNAPI/LiteRT offload bridges.
 */
class NpuAcceleratorService : AcceleratorBridgeService() {
    override val kind: AcceleratorKind = AcceleratorKind.NPU
}
