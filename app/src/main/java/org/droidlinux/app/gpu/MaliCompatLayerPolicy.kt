/*
 * DroidLinux - Mali Compatibility Vulkan Layer policy & SPIR-V 1.3 lowering mirror.
 * Mirrors the exact behavior of tools/venus/layer/{layer.c,spirv.c} so SPIR-V 1.3
 * capping, Zink geometryShader suppression on r38p1, and dualSrcBlend emulation are
 * deterministically verified by JVM unit tests.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

data class VulkanFeatureSet(
    val geometryShader: Boolean,
    val dualSrcBlend: Boolean,
    val nullDescriptor: Boolean,
)

data class FilteredFeaturesResult(
    val advertised: VulkanFeatureSet,
    val hiddenGeometryShader: Boolean,
    val emulateDualSrcBlend: Boolean,
    val emulateNullDescriptor: Boolean,
)

data class SpirvLowerResult(
    val words: IntArray,
    val modified: Boolean,
    val originalVersion: Int,
    val finalVersion: Int,
    val strippedEntryPointInterfaceIds: Int,
)

object MaliCompatLayerPolicy {
    const val SPIRV_MAGIC = 0x07230203
    const val SPIRV_VERSION_1_3 = 0x00010300
    const val SPIRV_VERSION_1_4 = 0x00010400
    const val SPIRV_VERSION_1_5 = 0x00010500
    const val SPIRV_VERSION_1_6 = 0x00010600

    const val ARM_VENDOR_ID = 0x13b5
    const val OP_ENTRY_POINT = 15
    const val OP_VARIABLE = 59
    const val STORAGE_CLASS_INPUT = 1
    const val STORAGE_CLASS_OUTPUT = 3

    /**
     * Applies `VkLayer_droidlinux_mali_compat` feature filtering rules (tools/venus/layer/layer.c):
     * - Hides `geometryShader` from `mesa zink` on ARM Mali (avoiding `cmpbe_v2_compile_multiple_shaders`
     *   SIGSEGV on Exynos 1380 r38p1) unless explicitly overridden with `DROIDLINUX_MALI_COMPAT_NO_GS=0`.
     * - Emulates `dualSrcBlend` and `nullDescriptor` when missing on the underlying driver.
     */
    fun filterPhysicalDeviceFeatures(
        engineName: String?,
        vendorId: Int,
        rawFeatures: VulkanFeatureSet,
        noGsOverride: String? = null,
    ): FilteredFeaturesResult {
        val isZink = engineName == "mesa zink"
        val hideGs = when {
            !noGsOverride.isNullOrEmpty() -> noGsOverride == "1"
            else -> isZink && vendorId == ARM_VENDOR_ID
        }
        val emulateDualSrc = !rawFeatures.dualSrcBlend
        val emulateNullDesc = !rawFeatures.nullDescriptor
        return FilteredFeaturesResult(
            advertised = VulkanFeatureSet(
                geometryShader = if (hideGs) false else rawFeatures.geometryShader,
                dualSrcBlend = true,
                nullDescriptor = true,
            ),
            hiddenGeometryShader = hideGs && rawFeatures.geometryShader,
            emulateDualSrcBlend = emulateDualSrc,
            emulateNullDescriptor = emulateNullDesc,
        )
    }

    /**
     * Mirrors `tools/venus/layer/spirv.c` SPIR-V 1.4–1.6 → 1.3 lowering:
     * 1. Leaves valid modules at SPIR-V <= 1.3 untouched.
     * 2. Caps header version word (word 1) from 1.4–1.6 down to 1.3 (`0x00010300`).
     * 3. Strips non-Input/Output variable IDs from `OpEntryPoint` interface lists (which SPIR-V 1.4
     *    added and Mali r38p1's SPIR-V 1.3 compiler rejects).
     */
    fun lowerSpirvTo13(words: IntArray): SpirvLowerResult {
        require(words.size >= 5 && words[0] == SPIRV_MAGIC) { "Not a valid SPIR-V module" }
        val origVersion = words[1]
        if (origVersion <= SPIRV_VERSION_1_3) {
            return SpirvLowerResult(
                words = words.copyOf(),
                modified = false,
                originalVersion = origVersion,
                finalVersion = origVersion,
                strippedEntryPointInterfaceIds = 0,
            )
        }

        // First pass: map OpVariable result ID -> storage class
        val storageClasses = HashMap<Int, Int>()
        var idx = 5
        while (idx < words.size) {
            val header = words[idx]
            val op = header and 0xffff
            val len = header ushr 16
            if (len <= 0 || idx + len > words.size) break
            if (op == OP_VARIABLE && len >= 4) {
                val resultId = words[idx + 2]
                val storageClass = words[idx + 3]
                storageClasses[resultId] = storageClass
            }
            idx += len
        }

        // Second pass: rebuild stream capping version to 1.3 and filtering OpEntryPoint interfaces
        val out = ArrayList<Int>(words.size)
        out.add(words[0])
        out.add(SPIRV_VERSION_1_3)
        out.add(words[2])
        out.add(words[3])
        out.add(words[4])

        var strippedCount = 0
        idx = 5
        while (idx < words.size) {
            val header = words[idx]
            val op = header and 0xffff
            val len = header ushr 16
            if (len <= 0 || idx + len > words.size) {
                for (j in idx until words.size) out.add(words[j])
                break
            }
            if (op == OP_ENTRY_POINT && len >= 4) {
                // OpEntryPoint layout: [header, execModel, entryPointId, nameStringWords..., interfaceIds...]
                var nameEnd = idx + 3
                while (nameEnd < idx + len) {
                    val w = words[nameEnd]
                    val hasNull = ((w and 0xff) == 0) ||
                        (((w ushr 8) and 0xff) == 0) ||
                        (((w ushr 16) and 0xff) == 0) ||
                        (((w ushr 24) and 0xff) == 0)
                    nameEnd++
                    if (hasNull) break
                }
                val keptInterfaces = ArrayList<Int>()
                for (j in nameEnd until idx + len) {
                    val id = words[j]
                    val sc = storageClasses[id]
                    if (sc == null || sc == STORAGE_CLASS_INPUT || sc == STORAGE_CLASS_OUTPUT) {
                        keptInterfaces.add(id)
                    } else {
                        strippedCount++
                    }
                }
                val newLen = (nameEnd - idx) + keptInterfaces.size
                out.add((newLen shl 16) or OP_ENTRY_POINT)
                for (j in (idx + 1) until nameEnd) out.add(words[j])
                out.addAll(keptInterfaces)
            } else {
                for (j in idx until idx + len) out.add(words[j])
            }
            idx += len
        }

        return SpirvLowerResult(
            words = out.toIntArray(),
            modified = true,
            originalVersion = origVersion,
            finalVersion = SPIRV_VERSION_1_3,
            strippedEntryPointInterfaceIds = strippedCount,
        )
    }
}
