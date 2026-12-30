/*
 * DroidLinux - Unit tests for Mali Compatibility Vulkan Layer (SPIR-V 1.3 lowering,
 * Zink geometryShader suppression for r38p1, and dualSrcBlend emulation).
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaliCompatLayerTest {

    private fun packWord(len: Int, op: Int): Int = (len shl 16) or (op and 0xffff)

    @Test
    fun lowersSpirv14And16To13AndStripsNonIoEntryPointInterfaces() {
        // Minimal SPIR-V 1.4 module with OpEntryPoint listing Input (id=10), Output (id=11),
        // and Uniform (id=12, storage class 2) + Private (id=13, storage class 6) interface IDs.
        // Name "main\0" packed little-endian into 2 words: 'm','a','i','n' and '\0'
        val nameWord0 = ('m'.code) or ('a'.code shl 8) or ('i'.code shl 16) or ('n'.code shl 24)
        val nameWord1 = 0

        val spirv14 = intArrayOf(
            MaliCompatLayerPolicy.SPIRV_MAGIC,
            MaliCompatLayerPolicy.SPIRV_VERSION_1_4,
            0, // generator
            20, // bound
            0, // schema
            // OpEntryPoint Vertex %1 "main" %10 %11 %12 %13 (length = 9)
            packWord(9, MaliCompatLayerPolicy.OP_ENTRY_POINT),
            0, 1, nameWord0, nameWord1, 10, 11, 12, 13,
            // OpVariable %type %10 Input (1)
            packWord(4, MaliCompatLayerPolicy.OP_VARIABLE), 2, 10, MaliCompatLayerPolicy.STORAGE_CLASS_INPUT,
            // OpVariable %type %11 Output (3)
            packWord(4, MaliCompatLayerPolicy.OP_VARIABLE), 2, 11, MaliCompatLayerPolicy.STORAGE_CLASS_OUTPUT,
            // OpVariable %type %12 Uniform (2)
            packWord(4, MaliCompatLayerPolicy.OP_VARIABLE), 2, 12, 2,
            // OpVariable %type %13 Private (6)
            packWord(4, MaliCompatLayerPolicy.OP_VARIABLE), 2, 13, 6,
        )

        val lowered = MaliCompatLayerPolicy.lowerSpirvTo13(spirv14)
        assertTrue(lowered.modified)
        assertEquals(MaliCompatLayerPolicy.SPIRV_VERSION_1_4, lowered.originalVersion)
        assertEquals(MaliCompatLayerPolicy.SPIRV_VERSION_1_3, lowered.finalVersion)
        assertEquals(MaliCompatLayerPolicy.SPIRV_VERSION_1_3, lowered.words[1])
        assertEquals(2, lowered.strippedEntryPointInterfaceIds)
        // New OpEntryPoint length should be 9 - 2 = 7
        assertEquals(packWord(7, MaliCompatLayerPolicy.OP_ENTRY_POINT), lowered.words[5])

        // Re-running on lowered SPIR-V 1.3 module must be a no-op
        val second = MaliCompatLayerPolicy.lowerSpirvTo13(lowered.words)
        assertFalse(second.modified)
        assertEquals(MaliCompatLayerPolicy.SPIRV_VERSION_1_3, second.finalVersion)
    }

    @Test
    fun hidesGeometryShaderFromZinkOnArmMaliAndEmulatesDualSrcBlend() {
        val r38Raw = VulkanFeatureSet(
            geometryShader = true,
            dualSrcBlend = false,
            nullDescriptor = false,
        )

        // Mesa Zink on ARM Mali (0x13b5): geometryShader hidden, dualSrcBlend + nullDescriptor emulated
        val forZink = MaliCompatLayerPolicy.filterPhysicalDeviceFeatures(
            engineName = "mesa zink",
            vendorId = MaliCompatLayerPolicy.ARM_VENDOR_ID,
            rawFeatures = r38Raw,
        )
        assertFalse(forZink.advertised.geometryShader)
        assertTrue(forZink.hiddenGeometryShader)
        assertTrue(forZink.advertised.dualSrcBlend)
        assertTrue(forZink.emulateDualSrcBlend)
        assertTrue(forZink.advertised.nullDescriptor)
        assertTrue(forZink.emulateNullDescriptor)

        // Regular native Vulkan app on ARM Mali keeps geometryShader unless explicitly forced off
        val forNativeVk = MaliCompatLayerPolicy.filterPhysicalDeviceFeatures(
            engineName = "vkcube",
            vendorId = MaliCompatLayerPolicy.ARM_VENDOR_ID,
            rawFeatures = r38Raw,
        )
        assertTrue(forNativeVk.advertised.geometryShader)
        assertFalse(forNativeVk.hiddenGeometryShader)

        // Explicit DROIDLINUX_MALI_COMPAT_NO_GS=1 hides geometryShader for all apps
        val forcedOff = MaliCompatLayerPolicy.filterPhysicalDeviceFeatures(
            engineName = "vkcube",
            vendorId = MaliCompatLayerPolicy.ARM_VENDOR_ID,
            rawFeatures = r38Raw,
            noGsOverride = "1",
        )
        assertFalse(forcedOff.advertised.geometryShader)
        assertTrue(forcedOff.hiddenGeometryShader)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidSpirvMagic() {
        MaliCompatLayerPolicy.lowerSpirvTo13(intArrayOf(0x12345678, 0, 0, 0, 0))
    }
}
