/*
 * DroidLinux - Concrete GPU AcceleratorBackend implementations for ARM Mali-G68
 * (PanVK-kbase, MaliBridge, Hybrid KWin-MaliBridge/Apps-PanVK, Mesa Venus + Mali Compat,
 * and Software llvmpipe fallback).
 *
 * Inspired by DroidDeck (https://gitlab.com/droiddeck/DroidDeck) and
 * MaliBridge by ASEbrahim (https://github.com/ASEbrahim/MaliBridge).
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.droidlinux.app.accel.AcceleratorBackend
import org.droidlinux.app.accel.AcceleratorCapabilities
import org.droidlinux.app.accel.AcceleratorHealth
import org.droidlinux.app.accel.AcceleratorKind
import org.droidlinux.app.accel.AcceleratorTransportSpec
import java.io.File

internal const val PANVK_ICD_GUEST_PATH = "/usr/share/vulkan/icd.d/panfrost_icd.aarch64.json"
internal const val MALIBRIDGE_ICD_GUEST_PATH = "/usr/local/share/vkbridge/droidbridge_icd.json"
internal const val LLVMPIPE_ICD_GUEST_PATH = "/usr/share/vulkan/icd.d/lvp_icd.aarch64.json"
internal const val MALI_RENDER_NODE_STANDIN = "/dev/dri/renderD128"

/**
 * 1. PanVK-kbase: direct open-source Mali Vulkan driver over /dev/mali0 + Mesa Zink.
 */
class PanVkKbaseBackend(
    private val gpuInfo: GpuInfo,
) : AcceleratorBackend {
    override val kind: AcceleratorKind = AcceleratorKind.GPU
    override val id: String = GpuBackendMode.PANVK_KBASE.key

    private val health = MutableStateFlow(AcceleratorHealth.IDLE)
    @Volatile private var running = false

    override fun probe(context: Context): AcceleratorCapabilities {
        val supported = gpuInfo.family.isMali && gpuInfo.hasMaliKbaseDevice && gpuInfo.panVkKbaseCovered
        val reason = when {
            !gpuInfo.family.isMali -> "Requires an ARM Mali GPU"
            !gpuInfo.hasMaliKbaseDevice -> "/dev/mali0 kbase device not present"
            !gpuInfo.panVkKbaseCovered -> "Mali GPU ${gpuInfo.name} is outside PanVK-kbase coverage"
            else -> null
        }
        return AcceleratorCapabilities(
            kind = AcceleratorKind.GPU,
            id = id,
            displayName = GpuBackendMode.PANVK_KBASE.displayName,
            vendor = "Mesa PanVK",
            driverVersion = gpuInfo.maliDdk?.toString() ?: "kbase",
            supported = supported,
            reasonIfUnavailable = reason,
        )
    }

    override fun start(context: Context) {
        running = true
        health.value = AcceleratorHealth.READY
    }

    override fun stop() {
        running = false
        health.value = AcceleratorHealth.IDLE
    }

    override fun isRunning(): Boolean = running

    override fun guestEnvironment(context: Context): Map<String, String> =
        buildGuestEnvironment(gpuInfo)

    override fun guestBinds(context: Context): List<String> = buildGuestBinds()

    override fun healthState(): StateFlow<AcceleratorHealth> = health.asStateFlow()

    companion object {
        fun buildGuestEnvironment(gpuInfo: GpuInfo): Map<String, String> = buildMap {
            put("VK_DRIVER_FILES", PANVK_ICD_GUEST_PATH)
            put("VK_ICD_FILENAMES", PANVK_ICD_GUEST_PATH)
            put("MESA_LOADER_DRIVER_OVERRIDE", "zink")
            put("KWIN_RENDER_NODES", MALI_RENDER_NODE_STANDIN)
            put("DL_GPU_BACKEND", GpuBackendMode.PANVK_KBASE.key)
            if (gpuInfo.quirks.disableFirefoxHwAccel) {
                put("MOZ_ACCELERATED", "0")
            }
        }

        fun buildGuestBinds(): List<String> = listOf(
            "/dev/mali0:/dev/mali0",
            "/dev/mali0:$MALI_RENDER_NODE_STANDIN",
        )
    }
}

/**
 * 2. MaliBridge: forwards guest Vulkan calls over a Unix socket to libvkbridge_server.so
 * running on the phone's vendor Mali driver in :accel_gpu.
 */
class MaliBridgeBackend(
    private val gpuInfo: GpuInfo,
) : AcceleratorBackend {
    override val kind: AcceleratorKind = AcceleratorKind.GPU
    override val id: String = GpuBackendMode.MALIBRIDGE.key
    override val transportSpec: AcceleratorTransportSpec = AcceleratorTransportSpec(
        abstractSocketName = "org.droidlinux.app.accel.vkbridge",
        serviceProcessSuffix = ":accel_gpu",
        supportsAhbFdPassing = true,
        peerUidEnforced = true,
    )

    private val health = MutableStateFlow(AcceleratorHealth.IDLE)
    @Volatile private var running = false
    @Volatile private var serverProcess: java.lang.Process? = null

    override fun probe(context: Context): AcceleratorCapabilities {
        val serverBin = File(context.applicationInfo.nativeLibraryDir, SERVER_BINARY)
        val hasServer = serverBin.isFile
        val supported = gpuInfo.family.isMali && hasServer
        val reason = when {
            !gpuInfo.family.isMali -> "MaliBridge targets ARM Mali GPUs"
            !hasServer -> "$SERVER_BINARY missing from nativeLibraryDir"
            else -> null
        }
        return AcceleratorCapabilities(
            kind = AcceleratorKind.GPU,
            id = id,
            displayName = GpuBackendMode.MALIBRIDGE.displayName,
            vendor = "MaliBridge by ASEbrahim / ARM",
            driverVersion = gpuInfo.maliDdk?.toString() ?: gpuInfo.driverInfo.ifBlank { "vendor" },
            supported = supported,
            reasonIfUnavailable = reason,
        )
    }

    override fun start(context: Context) {
        stop()
        health.value = AcceleratorHealth.STARTING
        val serverBin = File(context.applicationInfo.nativeLibraryDir, SERVER_BINARY)
        if (!serverBin.isFile) {
            health.value = AcceleratorHealth.FAILED
            return
        }
        val socket = socketFile(context)
        socket.parentFile?.mkdirs()
        socket.delete()
        val cacheDir = File(context.cacheDir, "vkbridge").apply { mkdirs() }
        val logFile = File(context.filesDir, "logs/vkbridge.log").apply { parentFile?.mkdirs() }
        try {
            val pb = ProcessBuilder(
                serverBin.absolutePath,
                "--socket", socket.absolutePath,
                "--log", logFile.absolutePath,
                "--cache-dir", cacheDir.absolutePath,
            ).directory(context.filesDir).redirectErrorStream(true)
            pb.environment()["HOME"] = context.filesDir.absolutePath
            if (gpuInfo.quirks.needsR38p1BridgeErratum) {
                pb.environment()["VKB_MALI_R38P1_ERRATUM"] = "1"
            }
            serverProcess = pb.start()
            running = true
            health.value = AcceleratorHealth.READY
        } catch (_: Exception) {
            running = false
            health.value = AcceleratorHealth.FAILED
        }
    }

    override fun stop() {
        running = false
        val proc = serverProcess
        serverProcess = null
        if (proc != null && proc.isAlive) {
            runCatching { proc.destroy() }
            if (proc.isAlive) runCatching { proc.destroyForcibly() }
        }
        health.value = AcceleratorHealth.IDLE
    }

    override fun isRunning(): Boolean = running && (serverProcess?.isAlive != false)

    override fun guestEnvironment(context: Context): Map<String, String> =
        buildGuestEnvironment(gpuInfo, socketFile(context).absolutePath)

    override fun guestBinds(context: Context): List<String> =
        buildGuestBinds(socketFile(context).parentFile?.absolutePath.orEmpty())

    override fun healthState(): StateFlow<AcceleratorHealth> = health.asStateFlow()

    companion object {
        const val SERVER_BINARY = "libvkbridge_server.so"
        const val JNI_BINARY = "libvkbridge_jni.so"

        fun socketFile(context: Context): File = File(File(context.filesDir, "vkbridge"), "vkbridge.sock")

        fun buildGuestEnvironment(gpuInfo: GpuInfo, socketPath: String): Map<String, String> = buildMap {
            put("VK_DRIVER_FILES", MALIBRIDGE_ICD_GUEST_PATH)
            put("VK_ICD_FILENAMES", MALIBRIDGE_ICD_GUEST_PATH)
            put("VKBRIDGE_SOCKET", socketPath)
            put("MESA_LOADER_DRIVER_OVERRIDE", "zink")
            put("DL_GPU_BACKEND", GpuBackendMode.MALIBRIDGE.key)
            if (gpuInfo.quirks.needsR38p1BridgeErratum) {
                put("VKB_MALI_R38P1_ERRATUM", "1")
            }
            if (gpuInfo.quirks.disableFirefoxHwAccel) {
                put("MOZ_ACCELERATED", "0")
            }
        }

        fun buildGuestBinds(socketDir: String): List<String> = buildList {
            if (socketDir.isNotBlank()) add("$socketDir:$socketDir")
            add("/dev/mali0:/dev/mali0")
            add("/dev/mali0:$MALI_RENDER_NODE_STANDIN")
        }
    }
}

/**
 * 3. Hybrid mode: runs KDE KWin on MaliBridge (via per-executable vk_loader_settings.json)
 * while desktop apps and Xwayland use PanVK-kbase directly.
 */
class HybridMaliBridgePanVkBackend(
    private val gpuInfo: GpuInfo,
) : AcceleratorBackend {
    override val kind: AcceleratorKind = AcceleratorKind.GPU
    override val id: String = GpuBackendMode.HYBRID_MALIBRIDGE_PANVK.key

    private val bridgeDelegate = MaliBridgeBackend(gpuInfo)
    private val panvkDelegate = PanVkKbaseBackend(gpuInfo)
    private val health = MutableStateFlow(AcceleratorHealth.IDLE)

    override val transportSpec: AcceleratorTransportSpec?
        get() = bridgeDelegate.transportSpec

    override fun probe(context: Context): AcceleratorCapabilities {
        val panvkCap = panvkDelegate.probe(context)
        val bridgeCap = bridgeDelegate.probe(context)
        val supported = panvkCap.supported && bridgeCap.supported
        val reason = when {
            !panvkCap.supported -> panvkCap.reasonIfUnavailable
            !bridgeCap.supported -> bridgeCap.reasonIfUnavailable
            else -> null
        }
        return AcceleratorCapabilities(
            kind = AcceleratorKind.GPU,
            id = id,
            displayName = GpuBackendMode.HYBRID_MALIBRIDGE_PANVK.displayName,
            vendor = "MaliBridge + Mesa PanVK",
            driverVersion = gpuInfo.maliDdk?.toString() ?: "hybrid",
            supported = supported,
            reasonIfUnavailable = reason,
        )
    }

    override fun start(context: Context) {
        bridgeDelegate.start(context)
        panvkDelegate.start(context)
        health.value = if (bridgeDelegate.isRunning()) AcceleratorHealth.READY else AcceleratorHealth.FAILED
    }

    override fun stop() {
        panvkDelegate.stop()
        bridgeDelegate.stop()
        health.value = AcceleratorHealth.IDLE
    }

    override fun isRunning(): Boolean = bridgeDelegate.isRunning() && panvkDelegate.isRunning()

    override fun guestEnvironment(context: Context): Map<String, String> =
        buildGuestEnvironment(gpuInfo, MaliBridgeBackend.socketFile(context).absolutePath)

    override fun guestBinds(context: Context): List<String> =
        (bridgeDelegate.guestBinds(context) + panvkDelegate.guestBinds(context)).distinct()

    override fun healthState(): StateFlow<AcceleratorHealth> = health.asStateFlow()

    companion object {
        /**
         * Produces the Khronos Vulkan Loader `vk_loader_settings.json` snippet assigning
         * MaliBridge exclusively to [kwinExecutable] while leaving all other apps on PanVK.
         */
        fun buildHybridLoaderSettingsJson(
            kwinExecutable: String = "/usr/bin/kwin_wayland",
            bridgeIcdPath: String = MALIBRIDGE_ICD_GUEST_PATH,
        ): String =
            """{"file_format_version":"1.0.0","settings":{"app_keys":["$kwinExecutable"],"additional_drivers_use_exclusively":true,"additional_drivers":[{"path":"$bridgeIcdPath"}]}}"""

        fun buildGuestEnvironment(gpuInfo: GpuInfo, socketPath: String): Map<String, String> = buildMap {
            // Default driver for desktop apps & Xwayland is PanVK-kbase;
            // droidlinux-kwin-vulkan applies vk_loader_settings.json to route kwin_wayland to MaliBridge.
            put("VK_DRIVER_FILES", PANVK_ICD_GUEST_PATH)
            put("VK_ICD_FILENAMES", PANVK_ICD_GUEST_PATH)
            put("DL_PANVK_ICD", PANVK_ICD_GUEST_PATH)
            put("DL_MALIBRIDGE_ICD", MALIBRIDGE_ICD_GUEST_PATH)
            put("VKBRIDGE_SOCKET", socketPath)
            put("DL_HYBRID_KWIN_BRIDGE", "1")
            put("MESA_LOADER_DRIVER_OVERRIDE", "zink")
            put("KWIN_RENDER_NODES", MALI_RENDER_NODE_STANDIN)
            put("DL_GPU_BACKEND", GpuBackendMode.HYBRID_MALIBRIDGE_PANVK.key)
            if (gpuInfo.quirks.needsR38p1BridgeErratum) {
                put("VKB_MALI_R38P1_ERRATUM", "1")
            }
            if (gpuInfo.quirks.disableFirefoxHwAccel) {
                put("MOZ_ACCELERATED", "0")
            }
        }
    }
}

/**
 * 4. Mesa Venus (virglrenderer vtest) + VkLayer_droidlinux_mali_compat.
 */
class VenusBackend(
    private val gpuInfo: GpuInfo,
) : AcceleratorBackend {
    override val kind: AcceleratorKind = AcceleratorKind.GPU
    override val id: String = GpuBackendMode.VENUS.key
    override val transportSpec: AcceleratorTransportSpec = AcceleratorTransportSpec(
        abstractSocketName = "org.droidlinux.app.accel.venus",
        serviceProcessSuffix = ":accel_gpu",
        supportsAhbFdPassing = true,
        peerUidEnforced = true,
    )

    private val health = MutableStateFlow(AcceleratorHealth.IDLE)
    @Volatile private var running = false
    @Volatile private var serverProcess: java.lang.Process? = null

    override fun probe(context: Context): AcceleratorCapabilities {
        val libDir = context.applicationInfo.nativeLibraryDir
        val hasServer = File(libDir, VTEST_SERVER_BINARY).isFile &&
            File(libDir, RENDER_SERVER_BINARY).isFile
        val supported = gpuInfo.hostVulkanAtLeast12 && hasServer
        val reason = when {
            !gpuInfo.hostVulkanAtLeast12 ->
                "Host Vulkan API (${gpuInfo.vulkanApiVersion}) is below required 1.2 for Mesa Venus"
            !hasServer -> "$VTEST_SERVER_BINARY / $RENDER_SERVER_BINARY missing from nativeLibraryDir"
            else -> null
        }
        return AcceleratorCapabilities(
            kind = AcceleratorKind.GPU,
            id = id,
            displayName = GpuBackendMode.VENUS.displayName,
            vendor = "Mesa Venus / virglrenderer",
            driverVersion = gpuInfo.vulkanApiVersion,
            supported = supported,
            reasonIfUnavailable = reason,
        )
    }

    override fun start(context: Context) {
        stop()
        health.value = AcceleratorHealth.STARTING
        val libDir = context.applicationInfo.nativeLibraryDir
        val server = File(libDir, VTEST_SERVER_BINARY)
        if (!server.isFile) {
            health.value = AcceleratorHealth.FAILED
            return
        }
        val socket = socketFile(context)
        socket.parentFile?.mkdirs()
        socket.delete()
        try {
            val pb = ProcessBuilder(
                server.absolutePath,
                "--venus",
                "--no-virgl",
                "--socket-path", socket.absolutePath,
            ).directory(context.filesDir).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = libDir
            pb.environment()["RENDER_SERVER_EXEC_PATH"] = File(libDir, RENDER_SERVER_BINARY).absolutePath
            pb.environment()["TMPDIR"] = context.cacheDir.absolutePath
            serverProcess = pb.start()
            running = true
            health.value = AcceleratorHealth.READY
        } catch (_: Exception) {
            running = false
            health.value = AcceleratorHealth.FAILED
        }
    }

    override fun stop() {
        running = false
        val proc = serverProcess
        serverProcess = null
        if (proc != null && proc.isAlive) {
            runCatching { proc.destroy() }
            if (proc.isAlive) runCatching { proc.destroyForcibly() }
        }
        health.value = AcceleratorHealth.IDLE
    }

    override fun isRunning(): Boolean = running && (serverProcess?.isAlive != false)

    override fun guestEnvironment(context: Context): Map<String, String> =
        buildGuestEnvironment(gpuInfo, icdFile(context).absolutePath, socketFile(context).absolutePath)

    override fun guestBinds(context: Context): List<String> =
        buildGuestBinds(File(context.filesDir, "venus").absolutePath)

    override fun healthState(): StateFlow<AcceleratorHealth> = health.asStateFlow()

    companion object {
        const val VTEST_SERVER_BINARY = "libvirgl_test_server.so"
        const val RENDER_SERVER_BINARY = "libvirgl_render_server.so"

        fun socketFile(context: Context): File = File(File(context.filesDir, "venus"), "vtest.sock")
        fun icdFile(context: Context): File = File(File(context.filesDir, "venus"), "virtio_icd.json")

        fun buildGuestEnvironment(
            gpuInfo: GpuInfo,
            icdJsonPath: String,
            socketPath: String,
        ): Map<String, String> = buildMap {
            put("VK_DRIVER_FILES", icdJsonPath)
            put("VK_ICD_FILENAMES", icdJsonPath)
            put("VN_DEBUG", "vtest")
            put("VTEST_SOCKET_NAME", socketPath)
            put("MESA_VK_WSI_DEBUG", "sw")
            put("MESA_LOADER_DRIVER_OVERRIDE", "zink")
            put("DROIDLINUX_MALI_COMPAT", "1")
            put("DL_VENUS", "1")
            put("DL_GPU_BACKEND", GpuBackendMode.VENUS.key)
            if (gpuInfo.quirks.hideZinkGeometryShader) {
                // Prevents r38p1 cmpbe_v2_compile_multiple_shaders SIGSEGV in Mesa Zink
                put("DROIDLINUX_MALI_COMPAT_NO_GS", "1")
            }
            if (gpuInfo.quirks.disableFirefoxHwAccel) {
                put("MOZ_ACCELERATED", "0")
            }
        }

        fun buildGuestBinds(venusDir: String): List<String> = buildList {
            if (venusDir.isNotBlank()) add("$venusDir:$venusDir")
            add("/dev/dma_heap:/dev/dma_heap")
        }
    }
}

/**
 * 5. Software (llvmpipe): guaranteed safe fallback when all hardware GPU probes fail.
 */
class SoftwareBackend : AcceleratorBackend {
    override val kind: AcceleratorKind = AcceleratorKind.GPU
    override val id: String = GpuBackendMode.SOFTWARE.key

    private val health = MutableStateFlow(AcceleratorHealth.IDLE)
    @Volatile private var running = false

    override fun probe(context: Context): AcceleratorCapabilities = AcceleratorCapabilities(
        kind = AcceleratorKind.GPU,
        id = id,
        displayName = GpuBackendMode.SOFTWARE.displayName,
        vendor = "Mesa llvmpipe",
        driverVersion = "software",
        supported = true,
    )

    override fun start(context: Context) {
        running = true
        health.value = AcceleratorHealth.READY
    }

    override fun stop() {
        running = false
        health.value = AcceleratorHealth.IDLE
    }

    override fun isRunning(): Boolean = running

    override fun guestEnvironment(context: Context): Map<String, String> = buildGuestEnvironment()

    override fun guestBinds(context: Context): List<String> = emptyList()

    override fun healthState(): StateFlow<AcceleratorHealth> = health.asStateFlow()

    companion object {
        fun buildGuestEnvironment(): Map<String, String> = mapOf(
            "VK_DRIVER_FILES" to LLVMPIPE_ICD_GUEST_PATH,
            "VK_ICD_FILENAMES" to LLVMPIPE_ICD_GUEST_PATH,
            "LIBGL_ALWAYS_SOFTWARE" to "1",
            "KWIN_COMPOSE" to "Q",
            "MOZ_ACCELERATED" to "0",
            "DL_GPU_BACKEND" to GpuBackendMode.SOFTWARE.key,
        )
    }
}
