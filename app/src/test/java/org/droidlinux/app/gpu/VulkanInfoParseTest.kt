/*
 * DroidLinux - Unit tests for VulkanInfo key-value output parsing.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.gpu

import org.junit.Assert.assertEquals
import org.junit.Test

class VulkanInfoParseTest {
    @Test
    fun parsesMaliDriverOutput() {
        val sample = """
            loader=1.3.290
            device=Mali-G68
            api=1.3.279
            driver_name=ARM Proprietary
            driver_info=r49p1-00eac0
            dual_src_blend=yes
            geometry_shader=yes
        """.trimIndent()

        val map = VulkanInfo.parseKeyValues(sample)
        assertEquals("Mali-G68", map["device"])
        assertEquals("r49p1-00eac0", map["driver_info"])
        assertEquals("yes", map["dual_src_blend"])
    }
}
