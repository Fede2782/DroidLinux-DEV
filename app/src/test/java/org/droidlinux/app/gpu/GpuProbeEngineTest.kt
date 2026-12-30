/*
 * DroidLinux - Unit tests for Mali GPU boot-time auto-probing & fallback state machine.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuProbeEngineTest {

    private class StubProber(
        private val panvk: BackendProbeOutcome,
        private val bridge: BackendProbeOutcome,
        private val venus: BackendProbeOutcome,
    ) : GpuBackendProber {
        override fun probePanVkKbase(gpuInfo: GpuInfo): BackendProbeOutcome = panvk
        override fun probeMaliBridge(gpuInfo: GpuInfo): BackendProbeOutcome = bridge
        override fun probeVenus(gpuInfo: GpuInfo): BackendProbeOutcome = venus
    }

    @Test
    fun autoSelectsHybridWhenBothPanVkAndMaliBridgePassOnDimensity1080() {
        val gpu = GpuInfoMaliTest.dimensity1080R49p1()
        val report = GpuProbeEngine.selectBackend(
            gpuInfo = gpu,
            requestedMode = GpuBackendMode.AUTO,
            prober = StubProber(
                panvk = BackendProbeOutcome.Passed("PanVK-kbase ok"),
                bridge = BackendProbeOutcome.Passed("MaliBridge self-test ok"),
                venus = BackendProbeOutcome.Passed("Venus ok"),
            ),
        )
        assertEquals(GpuBackendMode.HYBRID_MALIBRIDGE_PANVK, report.selectedMode)
        assertFalse(report.fallbackOccurred)
        assertNull(report.diagnosticBanner)

        val settingsJson = HybridMaliBridgePanVkBackend.buildHybridLoaderSettingsJson()
        assertTrue(settingsJson.contains("/usr/bin/kwin_wayland"))
        assertTrue(settingsJson.contains("droidbridge_icd.json"))
        assertTrue(settingsJson.contains("\"additional_drivers_use_exclusively\":true"))
    }

    @Test
    fun autoSelectsPanVkAloneWhenMaliBridgeFails() {
        val gpu = GpuInfoMaliTest.dimensity1080R49p1()
        val report = GpuProbeEngine.selectBackend(
            gpuInfo = gpu,
            requestedMode = GpuBackendMode.AUTO,
            prober = StubProber(
                panvk = BackendProbeOutcome.Passed("PanVK-kbase ok"),
                bridge = BackendProbeOutcome.Failed("SELF_TEST_FAIL", "memory sharing failed"),
                venus = BackendProbeOutcome.Passed("Venus ok"),
            ),
        )
        assertEquals(GpuBackendMode.PANVK_KBASE, report.selectedMode)
        assertFalse(report.fallbackOccurred)
    }

    @Test
    fun autoFallsBackFromPanVkMemExecInitEpermToMaliBridgeOnExynos1380() {
        val gpu = GpuInfoMaliTest.exynos1380R38p1()
        val panvkOutcome = GpuProbeEngine.parsePanVkProbeOutput(
            "panvk: KBASE_IOCTL_MEM_EXEC_INIT failed: EPERM\nPROBE_FAIL=KBASE_MEM_EXEC_INIT_EPERM",
            exitCode = 1,
        )
        assertTrue(panvkOutcome is BackendProbeOutcome.Failed)
        assertEquals("KBASE_MEM_EXEC_INIT_EPERM", (panvkOutcome as BackendProbeOutcome.Failed).code)

        val report = GpuProbeEngine.selectBackend(
            gpuInfo = gpu,
            requestedMode = GpuBackendMode.AUTO,
            prober = StubProber(
                panvk = panvkOutcome,
                bridge = BackendProbeOutcome.Passed("MaliBridge r38p1 erratum ok"),
                venus = BackendProbeOutcome.Passed("Venus ok"),
            ),
        )
        assertEquals(GpuBackendMode.MALIBRIDGE, report.selectedMode)
        assertFalse(report.fallbackOccurred)
    }

    @Test
    fun autoFallsBackToVenusThenSoftwareWhenHardwareProbesFail() {
        val gpu = GpuInfoMaliTest.exynos1380R38p1()
        val venusReport = GpuProbeEngine.selectBackend(
            gpuInfo = gpu,
            requestedMode = GpuBackendMode.AUTO,
            prober = StubProber(
                panvk = BackendProbeOutcome.Failed("NO_NULL_DESCRIPTOR", "missing nullDescriptor"),
                bridge = BackendProbeOutcome.Failed("SELF_TEST_FAIL", "bridge failed"),
                venus = BackendProbeOutcome.Passed("Venus + Mali compat ok"),
            ),
        )
        assertEquals(GpuBackendMode.VENUS, venusReport.selectedMode)
        assertFalse(venusReport.fallbackOccurred)

        // When host Vulkan is < 1.2, Venus is skipped and Software (llvmpipe) is selected with banner.
        val oldVulkanGpu = gpu.copy(vulkanApiVersion = "1.1.190")
        val swReport = GpuProbeEngine.selectBackend(
            gpuInfo = oldVulkanGpu,
            requestedMode = GpuBackendMode.AUTO,
            prober = StubProber(
                panvk = BackendProbeOutcome.Failed("KBASE_MEM_EXEC_INIT_EPERM", "EPERM"),
                bridge = BackendProbeOutcome.Failed("SELF_TEST_FAIL", "failed"),
                venus = BackendProbeOutcome.Passed("unreachable"),
            ),
        )
        assertEquals(GpuBackendMode.SOFTWARE, swReport.selectedMode)
        assertTrue(swReport.fallbackOccurred)
        assertNotNull(swReport.diagnosticBanner)
        assertTrue(swReport.steps.any { it.backend == GpuBackendMode.VENUS && it.detail.contains("HOST_VULKAN_TOO_OLD") })
    }

    @Test
    fun manualOverrideHonorsHealthySelectionAndFallsBackSafelyOnFailure() {
        val gpu = GpuInfoMaliTest.dimensity1080R49p1()
        val okVenus = GpuProbeEngine.selectBackend(
            gpuInfo = gpu,
            requestedMode = GpuBackendMode.VENUS,
            prober = StubProber(
                panvk = BackendProbeOutcome.Passed(),
                bridge = BackendProbeOutcome.Passed(),
                venus = BackendProbeOutcome.Passed("Venus ok"),
            ),
        )
        assertEquals(GpuBackendMode.VENUS, okVenus.selectedMode)
        assertFalse(okVenus.fallbackOccurred)

        val failedPanVk = GpuProbeEngine.selectBackend(
            gpuInfo = gpu,
            requestedMode = GpuBackendMode.PANVK_KBASE,
            prober = StubProber(
                panvk = BackendProbeOutcome.Failed("KBASE_MEM_EXEC_INIT_EPERM", "EPERM"),
                bridge = BackendProbeOutcome.Passed(),
                venus = BackendProbeOutcome.Passed(),
            ),
        )
        assertEquals(GpuBackendMode.SOFTWARE, failedPanVk.selectedMode)
        assertTrue(failedPanVk.fallbackOccurred)
        assertNotNull(failedPanVk.diagnosticBanner)
    }

    @Test
    fun parsesVulkaninfoPanVkOutputAccurately() {
        val good = """
            driverID = DRIVER_ID_MESA_PANVK
            nullDescriptor = true
        """.trimIndent()
        assertTrue(GpuProbeEngine.parsePanVkProbeOutput(good, 0) is BackendProbeOutcome.Passed)

        val noNullDesc = """
            driverID = DRIVER_ID_MESA_PANVK
            nullDescriptor = false
        """.trimIndent()
        val res = GpuProbeEngine.parsePanVkProbeOutput(noNullDesc, 0)
        assertTrue(res is BackendProbeOutcome.Failed)
        assertEquals("NO_NULL_DESCRIPTOR", (res as BackendProbeOutcome.Failed).code)
    }
}
