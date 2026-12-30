/*
 * DroidLinux - Isolated Hardware Accelerator Bridge Services (GPU now, NPU-ready).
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

enum class AcceleratorKind {
    GPU,
    NPU,
}

/**
 * Isolated service process (:accel_gpu) hosting vendor-Bionic GPU accelerator servers
 * (e.g., MaliBridge vkbridge_server and virglrenderer/Venus) so vendor driver crashes
 * remain isolated from the UI and guest Linux session.
 */
open class AcceleratorBridgeService : Service() {
    open val kind: AcceleratorKind = AcceleratorKind.GPU

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (getCallingUid() != Process.myUid()) return false
            return when (code) {
                TRANSACTION_PING_KIND -> {
                    reply?.writeString(kind.name)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    companion object {
        const val TRANSACTION_PING_KIND = IBinder.FIRST_CALL_TRANSACTION + 1
    }
}

/**
 * Reserved isolated service process (:accel_npu) for future MediaTek NeuroPilot,
 * Samsung Exynos NPU (ENN), and Android NNAPI/LiteRT offload bridges.
 */
class NpuAcceleratorService : AcceleratorBridgeService() {
    override val kind: AcceleratorKind = AcceleratorKind.NPU
}
