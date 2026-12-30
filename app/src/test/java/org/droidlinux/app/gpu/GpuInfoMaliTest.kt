/*
 * DroidLinux - Unit tests for Mali-G68 GPU detection and r49p1 / r38p1 quirk matrix.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuInfoMaliTest {

    companion object {
        fun dimensity1080R49p1(): GpuInfo = GpuInfo.detectFrom(
            vulkanMap = mapOf(
                "device" to "Mali-G68 MC4",
                "api" to "1.3.279",
                "vendor_id" to "0x13b5",
                "driver_name" to "ARM Proprietary",
                "driver_info" to "r49p1-00eac0",
                "dual_src_blend" to "yes",
                "geometry_shader" to "yes",
            ),
            socIds = listOf("MT6877V", "mt6877"),
            manufacturer = "Xiaomi",
            hasMaliDevice = true,
        )

        fun exynos1380R38p1(): GpuInfo = GpuInfo.detectFrom(
            vulkanMap = mapOf(
                "device" to "Mali-G68",
                "api" to "1.3.231",
                "vendor_id" to "0x13b5",
                "driver_name" to "ARM Proprietary",
                "driver_info" to "r38p1-01eac0",
                "dual_src_blend" to "no",
                "geometry_shader" to "yes",
            ),
            socIds = listOf("s5e8835"),
            manufacturer = "samsung",
            hasMaliDevice = true,
        )
    }

    @Test
    fun detectsDimensity1080R49p1WithNativeDualSourceBlending() {
        val info = dimensity1080R49p1()
        assertEquals(GpuInfo.Family.MALI_JM, info.family)
        assertEquals("MediaTek Dimensity 1080", info.socDisplayName)
        assertEquals(MaliDdkVersion(49, 1, "r49p1-00eac0"), info.maliDdk)
        assertTrue(info.panVkKbaseCovered)
        assertTrue(info.hostVulkanAtLeast12)
        assertTrue(info.supportsDualSrcBlend)

        assertFalse(info.quirks.isR38p1)
        assertFalse(info.quirks.needsR38p1BridgeErratum)
        assertFalse(info.quirks.needsSpirv13Cap)
        assertFalse(info.quirks.hideZinkGeometryShader)
        assertFalse(info.quirks.disableFirefoxHwAccel)
        assertFalse(info.quirks.needsDualSrcBlendEmulation)
        assertFalse(info.quirks.preferNonMmapAAudio)

        val bridgeEnv = MaliBridgeBackend.buildGuestEnvironment(info, "/run/vkbridge.sock")
        assertNull(bridgeEnv["VKB_MALI_R38P1_ERRATUM"])
        assertNull(bridgeEnv["MOZ_ACCELERATED"])
    }

    @Test
    fun detectsExynos1380R38p1WithAllRequiredMitigations() {
        val info = exynos1380R38p1()
        assertEquals(GpuInfo.Family.MALI_JM, info.family)
        assertEquals("Samsung Exynos 1380", info.socDisplayName)
        assertEquals(MaliDdkVersion(38, 1, "r38p1-01eac0"), info.maliDdk)
        assertTrue(info.panVkKbaseCovered)
        assertTrue(info.hostVulkanAtLeast12)
        assertFalse(info.supportsDualSrcBlend)

        assertTrue(info.quirks.isR38p1)
        assertTrue(info.quirks.needsR38p1BridgeErratum)
        assertTrue(info.quirks.needsSpirv13Cap)
        assertTrue(info.quirks.hideZinkGeometryShader)
        assertTrue(info.quirks.disableFirefoxHwAccel)
        assertTrue(info.quirks.needsDualSrcBlendEmulation)
        assertTrue(info.quirks.preferNonMmapAAudio)

        val bridgeEnv = MaliBridgeBackend.buildGuestEnvironment(info, "/run/vkbridge.sock")
        assertEquals("1", bridgeEnv["VKB_MALI_R38P1_ERRATUM"])
        assertEquals("0", bridgeEnv["MOZ_ACCELERATED"])

        val venusEnv = VenusBackend.buildGuestEnvironment(info, "/data/venus/virtio_icd.json", "/data/venus/vtest.sock")
        assertEquals("1", venusEnv["DROIDLINUX_MALI_COMPAT"])
        assertEquals("1", venusEnv["DROIDLINUX_MALI_COMPAT_NO_GS"])
        assertEquals("sw", venusEnv["MESA_VK_WSI_DEBUG"])
        assertEquals("vtest", venusEnv["VN_DEBUG"])
        assertEquals("0", venusEnv["MOZ_ACCELERATED"])
    }

    @Test
    fun fallsBackToSocTableAndNumericDriverVersionParsing() {
        val fromSocOnly = GpuInfo.detectFrom(
            vulkanMap = mapOf("driver_version" to "38.1.0", "api" to "1.2.198"),
            socIds = listOf("s5e8835"),
            manufacturer = "samsung",
            hasMaliDevice = true,
        )
        assertEquals("Mali-G68 MP5", fromSocOnly.name)
        assertEquals(MaliDdkVersion(38, 1, "38.1.0"), fromSocOnly.maliDdk)
        assertTrue(fromSocOnly.quirks.isR38p1)
        assertTrue(fromSocOnly.panVkKbaseCovered)

        assertEquals(GpuInfo.Family.MALI_G720, GpuInfo.maliFamily("Mali-G720-Immortalis MC12"))
        assertEquals(GpuInfo.Family.MALI_LATEST, GpuInfo.maliFamily("Mali-G925"))
        assertFalse(GpuInfo.maliKbaseCovered("Mali-G52"))
        assertTrue(GpuInfo.maliKbaseCovered("Mali-G68 MC4"))
    }
}
