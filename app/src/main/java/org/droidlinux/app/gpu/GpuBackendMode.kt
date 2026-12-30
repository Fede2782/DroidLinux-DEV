/*
 * DroidLinux - GPU Backend selection modes (auto-probe and manual Settings overrides).
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

enum class GpuBackendMode(val key: String, val displayName: String) {
    AUTO("auto", "Automatic (Recommended)"),
    PANVK_KBASE("panvk_kbase", "PanVK-kbase (Open Source Mali)"),
    MALIBRIDGE("malibridge", "MaliBridge (Vendor Mali Driver)"),
    HYBRID_MALIBRIDGE_PANVK("hybrid_malibridge_panvk", "Hybrid (KWin: MaliBridge, Apps: PanVK)"),
    VENUS("venus", "Mesa Venus (virglrenderer vtest + Mali Compat)"),
    SOFTWARE("software", "Software (llvmpipe)");

    companion object {
        fun fromKey(key: String?): GpuBackendMode =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}
