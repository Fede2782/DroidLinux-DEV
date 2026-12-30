/*
 * DroidLinux - ARM Mali GPU detection, DDK version parsing, and r49p1/r38p1 quirk matrix.
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * app/src/main/java/com/droiddeck/launcher/gpu/GpuInfo.kt,
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

import android.os.Build
import java.io.File

data class MaliDdkVersion(
    val major: Int,
    val patch: Int,
    val raw: String,
) : Comparable<MaliDdkVersion> {
    override fun compareTo(other: MaliDdkVersion): Int {
        val maj = major.compareTo(other.major)
        return if (maj != 0) maj else patch.compareTo(other.patch)
    }

    override fun toString(): String = "r${major}p${patch}"
}

data class MaliQuirks(
    val isR38p1: Boolean,
    val needsR38p1BridgeErratum: Boolean,
    val needsSpirv13Cap: Boolean,
    val hideZinkGeometryShader: Boolean,
    val disableFirefoxHwAccel: Boolean,
    val needsDualSrcBlendEmulation: Boolean,
    val preferNonMmapAAudio: Boolean,
) {
    fun summaryList(): List<String> = buildList {
        if (needsR38p1BridgeErratum) add("MaliBridge r38p1 driver erratum")
        if (needsSpirv13Cap) add("SPIR-V 1.3 lowering cap")
        if (hideZinkGeometryShader) add("Zink geometryShader hidden (avoids cmpbe_v2 SIGSEGV)")
        if (disableFirefoxHwAccel) add("MOZ_ACCELERATED=0 (< r49 lacks dual-source blend)")
        if (needsDualSrcBlendEmulation) add("Dual-source blend emulation")
        if (preferNonMmapAAudio) add("Non-MMAP AAudio fallback preferred (Samsung One UI)")
    }
}

data class GpuInfo(
    val name: String,
    val vendor: String,
    val family: Family,
    val socId: String,
    val socDisplayName: String,
    val vulkanApiVersion: String,
    val driverName: String,
    val driverInfo: String,
    val maliDdk: MaliDdkVersion?,
    val hasMaliKbaseDevice: Boolean,
    val panVkKbaseCovered: Boolean,
    val supportsDualSrcBlend: Boolean,
    val supportsGeometryShader: Boolean,
    val quirks: MaliQuirks,
) {
    enum class Family(val label: String) {
        MALI_JM("Mali Valhall JM (G52–G78)"),
        MALI_G610_G710("Mali-G610/G710"),
        MALI_G615("Mali-G615"),
        MALI_G720("Mali-G720"),
        MALI_LATEST("Mali-G715/G725/G925"),
        MALI_OTHER("ARM Mali"),
        ADRENO("Qualcomm Adreno"),
        POWERVR("PowerVR / Xclipse"),
        UNKNOWN("Unknown GPU");

        val isMali: Boolean get() = name.startsWith("MALI_")
    }

    val hostVulkanAtLeast12: Boolean
        get() = isVulkanVersionAtLeast(vulkanApiVersion, major = 1, minor = 2)

    companion object {
        private val MALI_DDK_REGEX = Regex("""(?i)\br(\d{1,3})p(\d{1,2})\b""")
        private val MALI_NUMBER_REGEX = Regex("""(?i)G(\d{2,3})""")

        /**
         * Exact SoC -> Mali GPU mapping (adapted from DroidDeck GpuInfo.kt, covering
         * primary targets mt6877/MT6877V Dimensity 1080 and s5e8835 Exynos 1380).
         */
        private val MALI_SOCS: Map<String, Pair<String, String>> = mapOf(
            "mt6877" to ("Mali-G68 MC4" to "MediaTek Dimensity 1080"),
            "mt6877v" to ("Mali-G68 MC4" to "MediaTek Dimensity 1080"),
            "mt6877v/ttza" to ("Mali-G68 MC4" to "MediaTek Dimensity 1080"),
            "s5e8835" to ("Mali-G68 MP5" to "Samsung Exynos 1380"),
            "s5e8825" to ("Mali-G68 MP4" to "Samsung Exynos 1280"),
            "mt6993" to ("Mali-G1-Ultra" to "MediaTek Dimensity"),
            "mt6991" to ("Mali-G925" to "MediaTek Dimensity 9400"),
            "mt6989" to ("Mali-G720" to "MediaTek Dimensity 9300"),
            "mt6899" to ("Mali-G720" to "MediaTek Dimensity 8400"),
            "mt6985" to ("Mali-G715" to "MediaTek Dimensity 9200"),
            "mt6983" to ("Mali-G710" to "MediaTek Dimensity 9000"),
            "mt6897" to ("Mali-G615" to "MediaTek Dimensity 8300"),
            "mt6878" to ("Mali-G615" to "MediaTek Dimensity 7300"),
            "mt6895" to ("Mali-G610" to "MediaTek Dimensity 8100"),
            "mt6896" to ("Mali-G610" to "MediaTek Dimensity 8200"),
            "mt6886" to ("Mali-G610" to "MediaTek Dimensity 7200"),
            "mt6893" to ("Mali-G77" to "MediaTek Dimensity 1200"),
            "mt6891" to ("Mali-G77" to "MediaTek Dimensity 1100"),
            "mt6889" to ("Mali-G77" to "MediaTek Dimensity 1000+"),
            "mt6853" to ("Mali-G57" to "MediaTek Dimensity 720"),
            "mt6833" to ("Mali-G57" to "MediaTek Dimensity 700"),
            "mt6789" to ("Mali-G57" to "MediaTek Helio G99"),
            "gs101" to ("Mali-G78" to "Google Tensor"),
            "gs201" to ("Mali-G710" to "Google Tensor G2"),
            "zuma" to ("Mali-G715" to "Google Tensor G3"),
            "zumapro" to ("Mali-G715" to "Google Tensor G4"),
        )

        fun detect(): GpuInfo {
            val vkMap = runCatching { VulkanInfo.queryMap() }.getOrElse { emptyMap() }
            val socIds = listOfNotNull(
                Build.SOC_MODEL,
                systemProperty("ro.board.platform"),
                systemProperty("ro.soc.model"),
                Build.HARDWARE,
                Build.BOARD,
            ).filter { it.isNotBlank() }
            val gpuinfoSysfs = runCatching {
                File("/sys/class/misc/mali0/device/gpuinfo").takeIf { it.canRead() }?.readText()?.trim()
            }.getOrNull()
            return detectFrom(
                vulkanMap = vkMap,
                socIds = socIds,
                manufacturer = Build.MANUFACTURER.orEmpty(),
                hasMaliDevice = File("/dev/mali0").exists(),
                maliSysfsGpuInfo = gpuinfoSysfs,
            )
        }

        /** Pure detection entry point for deterministic unit testing across target hardware. */
        fun detectFrom(
            vulkanMap: Map<String, String>,
            socIds: List<String>,
            manufacturer: String = "",
            hasMaliDevice: Boolean = false,
            maliSysfsGpuInfo: String? = null,
        ): GpuInfo {
            val vkDevice = vulkanMap["device"].orEmpty()
            val vkApi = vulkanMap["api"].orEmpty()
            val driverName = vulkanMap["driver_name"].orEmpty()
            val driverInfo = vulkanMap["driver_info"].orEmpty()
            val driverVersion = vulkanMap["driver_version"].orEmpty()
            val vendorId = vulkanMap["vendor_id"].orEmpty().lowercase()

            val matchedSocEntry = socIds.firstNotNullOfOrNull { raw ->
                val norm = raw.trim().lowercase()
                MALI_SOCS[norm]?.let { norm to it }
                    ?: MALI_SOCS.entries.firstOrNull { (key, _) -> norm.startsWith(key) }?.let { it.key to it.value }
            }
            val socId = matchedSocEntry?.first ?: socIds.firstOrNull()?.trim().orEmpty()
            val socDisplay = matchedSocEntry?.second?.second ?: socId.ifBlank { "Unknown SoC" }

            val isMaliByVendor = vendorId == "0x13b5" ||
                vkDevice.contains("Mali", ignoreCase = true) ||
                driverName.contains("ARM", ignoreCase = true) ||
                hasMaliDevice ||
                matchedSocEntry != null

            val resolvedName = when {
                vkDevice.isNotBlank() -> vkDevice
                !maliSysfsGpuInfo.isNullOrBlank() -> maliSysfsGpuInfo.substringBefore(' ')
                matchedSocEntry != null -> matchedSocEntry.second.first
                else -> "Unknown GPU"
            }

            val family = when {
                vkDevice.contains("Adreno", ignoreCase = true) || vendorId == "0x5143" -> Family.ADRENO
                vkDevice.contains("Xclipse", ignoreCase = true) || vkDevice.contains("PowerVR", ignoreCase = true) -> Family.POWERVR
                isMaliByVendor -> maliFamily(resolvedName)
                else -> Family.UNKNOWN
            }

            val vendor = when {
                family.isMali -> "ARM"
                family == Family.ADRENO -> "Qualcomm"
                family == Family.POWERVR -> if (resolvedName.contains("Xclipse", ignoreCase = true)) "Samsung / AMD" else "Imagination"
                else -> driverName.ifBlank { "Unknown" }
            }

            val ddk = if (family.isMali) {
                parseMaliDdkVersion(driverInfo)
                    ?: parseMaliDdkVersion(driverName)
                    ?: parseMaliDdkFromVulkanDriverVersion(driverVersion)
            } else {
                null
            }

            val dualSrcBlend = vulkanMap["dual_src_blend"]?.equals("yes", ignoreCase = true)
                ?: (ddk != null && ddk.major >= 49)
            val geometryShader = vulkanMap["geometry_shader"]?.equals("yes", ignoreCase = true) ?: true

            val quirks = computeMaliQuirks(
                isMali = family.isMali,
                ddk = ddk,
                socIdLower = socId.lowercase(),
                manufacturerLower = manufacturer.lowercase(),
                dualSrcBlendSupported = dualSrcBlend,
            )

            return GpuInfo(
                name = resolvedName,
                vendor = vendor,
                family = family,
                socId = socId,
                socDisplayName = socDisplay,
                vulkanApiVersion = vkApi.ifBlank { "unknown" },
                driverName = driverName.ifBlank { if (family.isMali) "ARM Proprietary" else "Unknown" },
                driverInfo = driverInfo.ifBlank { ddk?.toString().orEmpty() },
                maliDdk = ddk,
                hasMaliKbaseDevice = hasMaliDevice,
                panVkKbaseCovered = family.isMali && maliKbaseCovered(resolvedName),
                supportsDualSrcBlend = dualSrcBlend,
                supportsGeometryShader = geometryShader,
                quirks = quirks,
            )
        }

        fun parseMaliDdkVersion(text: String): MaliDdkVersion? {
            if (text.isBlank()) return null
            val match = MALI_DDK_REGEX.find(text) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val patch = match.groupValues[2].toIntOrNull() ?: return null
            return MaliDdkVersion(major = major, patch = patch, raw = text.trim())
        }

        /**
         * Fallback when VK_KHR_driver_properties driverInfo does not embed `rXXpY`,
         * decoding ARM's `driverVersion` major.minor (e.g., `49.1.0` or `38.1.0`).
         */
        fun parseMaliDdkFromVulkanDriverVersion(driverVersion: String): MaliDdkVersion? {
            val parts = driverVersion.split('.').mapNotNull { it.trim().toIntOrNull() }
            if (parts.size < 2) return null
            val major = parts[0]
            val patch = parts[1]
            if (major in 20..99 && patch in 0..20) {
                return MaliDdkVersion(major = major, patch = patch, raw = driverVersion.trim())
            }
            return null
        }

        fun computeMaliQuirks(
            isMali: Boolean,
            ddk: MaliDdkVersion?,
            socIdLower: String,
            manufacturerLower: String,
            dualSrcBlendSupported: Boolean,
        ): MaliQuirks {
            if (!isMali) {
                return MaliQuirks(
                    isR38p1 = false,
                    needsR38p1BridgeErratum = false,
                    needsSpirv13Cap = false,
                    hideZinkGeometryShader = false,
                    disableFirefoxHwAccel = false,
                    needsDualSrcBlendEmulation = !dualSrcBlendSupported,
                    preferNonMmapAAudio = false,
                )
            }
            val major = ddk?.major
            val isR38p1 = major == 38 && (ddk.patch == 1 || ddk.patch == 0)
            val preR49 = major != null && major < 49
            val isSamsungExynos = socIdLower.startsWith("s5e8835") ||
                socIdLower.startsWith("s5e") ||
                manufacturerLower == "samsung"
            return MaliQuirks(
                isR38p1 = isR38p1,
                needsR38p1BridgeErratum = isR38p1,
                needsSpirv13Cap = preR49,
                hideZinkGeometryShader = preR49 || isR38p1,
                disableFirefoxHwAccel = preR49,
                needsDualSrcBlendEmulation = preR49 || !dualSrcBlendSupported,
                preferNonMmapAAudio = isSamsungExynos,
            )
        }

        fun maliNumber(name: String): Int? =
            MALI_NUMBER_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull()

        fun maliKbaseCovered(name: String): Boolean =
            maliNumber(name) in setOf(57, 68, 77, 78, 610, 710, 615, 715, 720, 725, 925)

        fun maliFamily(name: String): Family {
            val number = maliNumber(name) ?: return Family.MALI_OTHER
            return when (number) {
                31, 51, 52, 57, 68, 71, 72, 76, 77, 78 -> Family.MALI_JM
                610, 710 -> Family.MALI_G610_G710
                615 -> Family.MALI_G615
                720 -> Family.MALI_G720
                715, 725, 925 -> Family.MALI_LATEST
                else -> Family.MALI_OTHER
            }
        }

        fun isVulkanVersionAtLeast(apiVersion: String, major: Int, minor: Int): Boolean {
            val parts = apiVersion.split('.').mapNotNull { it.trim().toIntOrNull() }
            if (parts.size < 2) return false
            return parts[0] > major || (parts[0] == major && parts[1] >= minor)
        }

        private fun systemProperty(name: String): String = try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, name) as? String ?: ""
        } catch (_: Exception) {
            ""
        }
    }
}
