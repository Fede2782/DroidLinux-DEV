/*
 * DroidLinux - Unit tests for NPU-ready AcceleratorBridge SPI & Registry decoupling.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.accel

import org.droidlinux.app.gpu.GpuInfoMaliTest
import org.droidlinux.app.gpu.MaliBridgeBackend
import org.droidlinux.app.gpu.PanVkKbaseBackend
import org.droidlinux.app.gpu.SoftwareBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcceleratorRegistryTest {

    @Test
    fun decouplesGpuAndNpuBackendsInsideRegistry() {
        val registry = AcceleratorRegistry()
        val gpuInfo = GpuInfoMaliTest.dimensity1080R49p1()

        val panvk = PanVkKbaseBackend(gpuInfo)
        val bridge = MaliBridgeBackend(gpuInfo)
        val sw = SoftwareBackend()
        val npu = PlannedNpuBackend(socIdProvider = { "MT6877V" })

        registry.register(panvk)
        registry.register(bridge)
        registry.register(sw)
        registry.register(npu)

        assertEquals(3, registry.backendsFor(AcceleratorKind.GPU).size)
        assertEquals(1, registry.backendsFor(AcceleratorKind.NPU).size)
        assertNotNull(registry.find(AcceleratorKind.NPU, "npu_planned"))
        assertNull(registry.find(AcceleratorKind.GPU, "npu_planned"))

        // Verify NPU transport contract declares isolated :accel_npu + AHB FD passing + peer UID enforcement
        val npuSpec = npu.transportSpec
        assertEquals(":accel_npu", npuSpec.serviceProcessSuffix)
        assertTrue(npuSpec.supportsAhbFdPassing)
        assertTrue(npuSpec.peerUidEnforced)

        // Verify GPU bridge transport contract uses isolated :accel_gpu
        assertEquals(":accel_gpu", bridge.transportSpec.serviceProcessSuffix)
        assertTrue(bridge.transportSpec.supportsAhbFdPassing)
        assertTrue(bridge.transportSpec.peerUidEnforced)
    }

    @Test
    fun detectsPlannedNpuCandidateForBothTargetSocs() {
        val (mtkVendor, mtkName) = PlannedNpuBackend.detectNpuCandidate("mt6877v")
        assertEquals("MediaTek", mtkVendor)
        assertTrue(mtkName.contains("NeuroPilot"))

        val (exynosVendor, exynosName) = PlannedNpuBackend.detectNpuCandidate("s5e8835")
        assertEquals("Samsung", exynosVendor)
        assertTrue(exynosName.contains("Exynos NPU"))

        val (genericVendor, genericName) = PlannedNpuBackend.detectNpuCandidate("unknown")
        assertEquals("Android", genericVendor)
        assertTrue(genericName.contains("NNAPI"))

        val npu = PlannedNpuBackend(socIdProvider = { "s5e8835" })
        assertEquals(AcceleratorHealth.IDLE, npu.healthState().value)
        assertFalse(npu.isRunning())
    }
}
