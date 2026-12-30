/*
 * DroidLinux - Boot-time Mali GPU backend auto-probing & fallback state machine.
 * Implements SPEC.md §5.2 probing order for Dimensity 1080 (r49p1), Exynos 1380 (r38p1),
 * and other ARM Mali devices with manual Settings overrides and llvmpipe safety net.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

sealed class BackendProbeOutcome {
    data class Passed(val detail: String = "ok") : BackendProbeOutcome()
    data class Failed(val code: String, val reason: String) : BackendProbeOutcome()
}

interface GpuBackendProber {
    fun probePanVkKbase(gpuInfo: GpuInfo): BackendProbeOutcome
    fun probeMaliBridge(gpuInfo: GpuInfo): BackendProbeOutcome
    fun probeVenus(gpuInfo: GpuInfo): BackendProbeOutcome
}

data class GpuProbeStep(
    val backend: GpuBackendMode,
    val passed: Boolean,
    val detail: String,
)

data class GpuProbeReport(
    val gpuInfo: GpuInfo,
    val requestedMode: GpuBackendMode,
    val selectedMode: GpuBackendMode,
    val fallbackOccurred: Boolean,
    val diagnosticBanner: String?,
    val steps: List<GpuProbeStep>,
) {
    fun formatSummary(): String = buildString {
        appendLine("GPU: ${gpuInfo.name} (${gpuInfo.socDisplayName}, DDK: ${gpuInfo.maliDdk ?: "unknown"})")
        appendLine("Vulkan API: ${gpuInfo.vulkanApiVersion}")
        appendLine("Requested: ${requestedMode.key} -> Selected: ${selectedMode.key}")
        val quirks = gpuInfo.quirks.summaryList()
        if (quirks.isNotEmpty()) {
            appendLine("Active quirks: ${quirks.joinToString("; ")}")
        }
        steps.forEach { step ->
            appendLine("  [${if (step.passed) "PASS" else "FAIL"}] ${step.backend.key}: ${step.detail}")
        }
        diagnosticBanner?.let { appendLine("Notice: $it") }
    }
}

object GpuProbeEngine {

    /**
     * Fast static recommendation based on detected [GpuInfo] before live Vulkan probe execution.
     */
    fun recommendedModeFor(gpuInfo: GpuInfo): GpuBackendMode = when {
        gpuInfo.family.isMali && gpuInfo.hasMaliKbaseDevice && gpuInfo.panVkKbaseCovered && gpuInfo.hostVulkanAtLeast12 ->
            GpuBackendMode.HYBRID_MALIBRIDGE_PANVK
        gpuInfo.family.isMali && gpuInfo.hasMaliKbaseDevice && gpuInfo.panVkKbaseCovered ->
            GpuBackendMode.PANVK_KBASE
        gpuInfo.family.isMali && gpuInfo.hostVulkanAtLeast12 ->
            GpuBackendMode.MALIBRIDGE
        gpuInfo.hostVulkanAtLeast12 ->
            GpuBackendMode.VENUS
        else ->
            GpuBackendMode.SOFTWARE
    }

    /**
     * Parses stdout/stderr from `droidlinux-panvk-probe` or `vulkaninfo` to classify
     * `KBASE_IOCTL_MEM_EXEC_INIT` EPERM, missing `nullDescriptor`, or valid PanVK-kbase.
     */
    fun parsePanVkProbeOutput(output: String, exitCode: Int): BackendProbeOutcome {
        if (output.contains("KBASE_MEM_EXEC_INIT_EPERM") || output.contains("MEM_EXEC_INIT", ignoreCase = true)) {
            return BackendProbeOutcome.Failed(
                code = "KBASE_MEM_EXEC_INIT_EPERM",
                reason = "Kernel kbase driver rejected KBASE_IOCTL_MEM_EXEC_INIT with EPERM",
            )
        }
        if (output.contains("PROBE_FAIL=NO_NULL_DESCRIPTOR")) {
            return BackendProbeOutcome.Failed(
                code = "NO_NULL_DESCRIPTOR",
                reason = "PanVK driver does not advertise nullDescriptor required by Mesa Zink",
            )
        }
        if (output.contains("PROBE_OK=PANVK_KBASE") && exitCode == 0) {
            return BackendProbeOutcome.Passed("DRIVER_ID_MESA_PANVK + nullDescriptor verified")
        }
        val hasPanVk = Regex("""driverID\s*=\s*DRIVER_ID_MESA_PANVK""").containsMatchIn(output)
        val hasNullDesc = Regex("""nullDescriptor\s*=\s*true""").containsMatchIn(output)
        if (exitCode == 0 && hasPanVk && hasNullDesc) {
            return BackendProbeOutcome.Passed("DRIVER_ID_MESA_PANVK + nullDescriptor verified")
        }
        if (hasPanVk && !hasNullDesc) {
            return BackendProbeOutcome.Failed(
                code = "NO_NULL_DESCRIPTOR",
                reason = "PanVK lacks nullDescriptor required for Zink desktop OpenGL",
            )
        }
        return BackendProbeOutcome.Failed(
            code = "PANVK_PROBE_FAILED",
            reason = "PanVK probe exited $exitCode without DRIVER_ID_MESA_PANVK",
        )
    }

    /**
     * Runs the boot-time probing state machine for [requestedMode] per SPEC.md §5.2.
     */
    fun selectBackend(
        gpuInfo: GpuInfo,
        requestedMode: GpuBackendMode,
        prober: GpuBackendProber,
    ): GpuProbeReport {
        val steps = mutableListOf<GpuProbeStep>()

        fun record(mode: GpuBackendMode, outcome: BackendProbeOutcome): Boolean {
            val passed = outcome is BackendProbeOutcome.Passed
            val detail = when (outcome) {
                is BackendProbeOutcome.Passed -> outcome.detail
                is BackendProbeOutcome.Failed -> "${outcome.code}: ${outcome.reason}"
            }
            steps.add(GpuProbeStep(mode, passed, detail))
            return passed
        }

        if (requestedMode == GpuBackendMode.SOFTWARE) {
            steps.add(GpuProbeStep(GpuBackendMode.SOFTWARE, true, "Explicit software rendering requested"))
            return GpuProbeReport(
                gpuInfo = gpuInfo,
                requestedMode = requestedMode,
                selectedMode = GpuBackendMode.SOFTWARE,
                fallbackOccurred = false,
                diagnosticBanner = null,
                steps = steps,
            )
        }

        if (requestedMode != GpuBackendMode.AUTO) {
            return selectManualOverride(gpuInfo, requestedMode, prober, steps, ::record)
        }

        // AUTO probing order (SPEC.md §5.2):
        // 1. Test PanVK-kbase (if Mali kbase-covered). If it passes AND MaliBridge also passes -> Hybrid,
        //    else PanVK-kbase alone.
        val panVkEligible = gpuInfo.family.isMali && gpuInfo.hasMaliKbaseDevice && gpuInfo.panVkKbaseCovered
        val panVkPassed = if (panVkEligible) {
            record(GpuBackendMode.PANVK_KBASE, prober.probePanVkKbase(gpuInfo))
        } else {
            steps.add(
                GpuProbeStep(
                    GpuBackendMode.PANVK_KBASE,
                    false,
                    "Skipped: GPU ${gpuInfo.name} /dev/mali0=${gpuInfo.hasMaliKbaseDevice} kbaseCovered=${gpuInfo.panVkKbaseCovered}",
                )
            )
            false
        }

        val maliBridgePassed = if (gpuInfo.family.isMali) {
            record(GpuBackendMode.MALIBRIDGE, prober.probeMaliBridge(gpuInfo))
        } else {
            steps.add(GpuProbeStep(GpuBackendMode.MALIBRIDGE, false, "Skipped: non-Mali GPU"))
            false
        }

        if (panVkPassed && maliBridgePassed) {
            steps.add(
                GpuProbeStep(
                    GpuBackendMode.HYBRID_MALIBRIDGE_PANVK,
                    true,
                    "Selected Hybrid: KWin on MaliBridge + desktop apps/Xwayland on PanVK-kbase",
                )
            )
            return GpuProbeReport(
                gpuInfo = gpuInfo,
                requestedMode = requestedMode,
                selectedMode = GpuBackendMode.HYBRID_MALIBRIDGE_PANVK,
                fallbackOccurred = false,
                diagnosticBanner = null,
                steps = steps,
            )
        }

        if (panVkPassed) {
            return GpuProbeReport(
                gpuInfo = gpuInfo,
                requestedMode = requestedMode,
                selectedMode = GpuBackendMode.PANVK_KBASE,
                fallbackOccurred = false,
                diagnosticBanner = null,
                steps = steps,
            )
        }

        // 2. If PanVK failed (e.g. KBASE_IOCTL_MEM_EXEC_INIT EPERM), use MaliBridge if healthy.
        if (maliBridgePassed) {
            return GpuProbeReport(
                gpuInfo = gpuInfo,
                requestedMode = requestedMode,
                selectedMode = GpuBackendMode.MALIBRIDGE,
                fallbackOccurred = false,
                diagnosticBanner = null,
                steps = steps,
            )
        }

        // 3. If MaliBridge failed, test Mesa Venus (vtest) + Mali Compatibility Layer (requires Vulkan >= 1.2).
        val venusPassed = if (gpuInfo.hostVulkanAtLeast12) {
            record(GpuBackendMode.VENUS, prober.probeVenus(gpuInfo))
        } else {
            steps.add(
                GpuProbeStep(
                    GpuBackendMode.VENUS,
                    false,
                    "HOST_VULKAN_TOO_OLD: Vulkan ${gpuInfo.vulkanApiVersion} < 1.2 required by Venus",
                )
            )
            false
        }

        if (venusPassed) {
            return GpuProbeReport(
                gpuInfo = gpuInfo,
                requestedMode = requestedMode,
                selectedMode = GpuBackendMode.VENUS,
                fallbackOccurred = false,
                diagnosticBanner = null,
                steps = steps,
            )
        }

        // 4. Guaranteed safety fallback to Software (llvmpipe) with diagnostic banner.
        steps.add(GpuProbeStep(GpuBackendMode.SOFTWARE, true, "Fallback to llvmpipe after hardware probes failed"))
        return GpuProbeReport(
            gpuInfo = gpuInfo,
            requestedMode = requestedMode,
            selectedMode = GpuBackendMode.SOFTWARE,
            fallbackOccurred = true,
            diagnosticBanner = "All hardware GPU backends failed probing on ${gpuInfo.name}; running on software llvmpipe. Open Diagnostics for details.",
            steps = steps,
        )
    }

    private fun selectManualOverride(
        gpuInfo: GpuInfo,
        requestedMode: GpuBackendMode,
        prober: GpuBackendProber,
        steps: MutableList<GpuProbeStep>,
        record: (GpuBackendMode, BackendProbeOutcome) -> Boolean,
    ): GpuProbeReport {
        val ok = when (requestedMode) {
            GpuBackendMode.PANVK_KBASE -> record(GpuBackendMode.PANVK_KBASE, prober.probePanVkKbase(gpuInfo))
            GpuBackendMode.MALIBRIDGE -> record(GpuBackendMode.MALIBRIDGE, prober.probeMaliBridge(gpuInfo))
            GpuBackendMode.HYBRID_MALIBRIDGE_PANVK -> {
                val p = record(GpuBackendMode.PANVK_KBASE, prober.probePanVkKbase(gpuInfo))
                val m = record(GpuBackendMode.MALIBRIDGE, prober.probeMaliBridge(gpuInfo))
                p && m
            }
            GpuBackendMode.VENUS -> {
                if (!gpuInfo.hostVulkanAtLeast12) {
                    steps.add(
                        GpuProbeStep(
                            GpuBackendMode.VENUS,
                            false,
                            "HOST_VULKAN_TOO_OLD: Vulkan ${gpuInfo.vulkanApiVersion} < 1.2",
                        )
                    )
                    false
                } else {
                    record(GpuBackendMode.VENUS, prober.probeVenus(gpuInfo))
                }
            }
            else -> true
        }

        if (ok) {
            return GpuProbeReport(
                gpuInfo = gpuInfo,
                requestedMode = requestedMode,
                selectedMode = requestedMode,
                fallbackOccurred = false,
                diagnosticBanner = null,
                steps = steps,
            )
        }

        steps.add(
            GpuProbeStep(
                GpuBackendMode.SOFTWARE,
                true,
                "Safety fallback to llvmpipe because manual backend ${requestedMode.key} failed probe",
            )
        )
        return GpuProbeReport(
            gpuInfo = gpuInfo,
            requestedMode = requestedMode,
            selectedMode = GpuBackendMode.SOFTWARE,
            fallbackOccurred = true,
            diagnosticBanner = "Selected GPU backend '${requestedMode.displayName}' failed hardware probe; fell back to software llvmpipe.",
            steps = steps,
        )
    }
}
