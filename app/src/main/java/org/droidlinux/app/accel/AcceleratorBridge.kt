/*
 * DroidLinux - NPU-ready Hardware Accelerator Bridge SPI & Registry.
 * Decouples all host-to-guest hardware acceleration (GPU now, NPU future) behind
 * a unified backend contract using isolated Android service processes, UID-verified
 * abstract Unix sockets, and AHardwareBuffer/dma-buf SCM_RIGHTS FD passing.
 *
 * Architectural pattern inspired by DroidDeck's isolated :npu bridge.
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.accel

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

enum class AcceleratorKind {
    GPU,
    NPU,
}

enum class AcceleratorHealth {
    IDLE,
    STARTING,
    READY,
    DEGRADED,
    FAILED,
}

data class AcceleratorTransportSpec(
    val abstractSocketName: String,
    val serviceProcessSuffix: String,
    val supportsAhbFdPassing: Boolean = true,
    val peerUidEnforced: Boolean = true,
)

data class AcceleratorCapabilities(
    val kind: AcceleratorKind,
    val id: String,
    val displayName: String,
    val vendor: String,
    val driverVersion: String,
    val supported: Boolean,
    val reasonIfUnavailable: String? = null,
)

interface SessionPart {
    fun start(context: Context)
    fun stop()
    fun isRunning(): Boolean
}

interface AcceleratorBackend : SessionPart {
    val kind: AcceleratorKind
    val id: String
    val transportSpec: AcceleratorTransportSpec?
        get() = null

    fun probe(context: Context): AcceleratorCapabilities
    fun guestEnvironment(context: Context): Map<String, String>
    fun guestBinds(context: Context): List<String>
    fun healthState(): StateFlow<AcceleratorHealth>
}

/**
 * Manages registered hardware accelerator backends independently per [AcceleratorKind].
 * GPU backends and future NPU backends share the same lifecycle and IPC abstraction
 * without leaking GPU or display assumptions into session orchestration.
 */
class AcceleratorRegistry {
    private val backends = ConcurrentHashMap<AcceleratorKind, MutableMap<String, AcceleratorBackend>>()
    private val active = ConcurrentHashMap<AcceleratorKind, AcceleratorBackend>()

    fun register(backend: AcceleratorBackend) {
        val map = backends.computeIfAbsent(backend.kind) { ConcurrentHashMap() }
        map[backend.id] = backend
    }

    fun unregister(kind: AcceleratorKind, id: String) {
        backends[kind]?.remove(id)
        if (active[kind]?.id == id) {
            active.remove(kind)?.stop()
        }
    }

    fun backendsFor(kind: AcceleratorKind): List<AcceleratorBackend> =
        backends[kind]?.values?.toList().orEmpty()

    fun find(kind: AcceleratorKind, id: String): AcceleratorBackend? =
        backends[kind]?.get(id)

    fun activeFor(kind: AcceleratorKind): AcceleratorBackend? = active[kind]

    fun activate(kind: AcceleratorKind, id: String, context: Context): AcceleratorBackend? {
        val target = find(kind, id) ?: return null
        val prev = active.put(kind, target)
        if (prev != null && prev !== target) {
            prev.stop()
        }
        target.start(context)
        return target
    }

    fun deactivate(kind: AcceleratorKind) {
        active.remove(kind)?.stop()
    }

    fun stopAll() {
        active.keys.toList().forEach { kind -> deactivate(kind) }
    }

    fun mergedGuestEnvironment(context: Context): Map<String, String> {
        val merged = linkedMapOf<String, String>()
        active.values.forEach { backend ->
            merged.putAll(backend.guestEnvironment(context))
        }
        return merged
    }

    fun mergedGuestBinds(context: Context): List<String> =
        active.values.flatMap { it.guestBinds(context) }.distinct()
}

/**
 * Reserved NPU backend slot registered under [AcceleratorKind.NPU].
 * Reports detected on-device NPU candidate (MediaTek NeuroPilot on mt6877,
 * Samsung Exynos NPU/ENN on s5e8835, or Android NNAPI/LiteRT) while staying cleanly
 * disabled until NPU offload is implemented in a future release (see TODO.md).
 */
class PlannedNpuBackend(
    private val socIdProvider: () -> String = { android.os.Build.SOC_MODEL.orEmpty() },
) : AcceleratorBackend {
    override val kind: AcceleratorKind = AcceleratorKind.NPU
    override val id: String = "npu_planned"
    override val transportSpec: AcceleratorTransportSpec = AcceleratorTransportSpec(
        abstractSocketName = "org.droidlinux.app.accel.npu",
        serviceProcessSuffix = ":accel_npu",
        supportsAhbFdPassing = true,
        peerUidEnforced = true,
    )

    private val health = MutableStateFlow(AcceleratorHealth.IDLE)

    override fun probe(context: Context): AcceleratorCapabilities {
        val soc = socIdProvider().trim().lowercase()
        val (vendor, candidate) = detectNpuCandidate(soc)
        return AcceleratorCapabilities(
            kind = AcceleratorKind.NPU,
            id = id,
            displayName = candidate,
            vendor = vendor,
            driverVersion = "planned",
            supported = false,
            reasonIfUnavailable = "Architecture ready ($candidate offload planned for a future release)",
        )
    }

    override fun start(context: Context) {
        health.value = AcceleratorHealth.IDLE
    }

    override fun stop() {
        health.value = AcceleratorHealth.IDLE
    }

    override fun isRunning(): Boolean = false

    override fun guestEnvironment(context: Context): Map<String, String> = emptyMap()

    override fun guestBinds(context: Context): List<String> = emptyList()

    override fun healthState(): StateFlow<AcceleratorHealth> = health.asStateFlow()

    companion object {
        fun detectNpuCandidate(socLower: String): Pair<String, String> = when {
            socLower.startsWith("mt6877") || socLower.startsWith("mt68") || socLower.startsWith("mt69") ->
                "MediaTek" to "MediaTek NeuroPilot APU"
            socLower.startsWith("s5e8835") || socLower.startsWith("s5e") || socLower.contains("exynos") ->
                "Samsung" to "Samsung Exynos NPU (ENN)"
            else ->
                "Android" to "Android NNAPI / LiteRT"
        }
    }
}
