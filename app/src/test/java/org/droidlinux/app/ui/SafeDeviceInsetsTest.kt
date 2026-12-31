// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeDeviceInsetsTest {
    @Test
    fun computesExactGeometricRoundedCornerClearance() {
        assertEquals(0, SafeDeviceInsets.cornerClearancePx(0))
        // For radius=100px: ceil(100 * (1 - cos(45°))) = ceil(29.289...) = 30px
        assertEquals(30, SafeDeviceInsets.cornerClearancePx(100, extraMarginPx = 0))
        assertEquals(34, SafeDeviceInsets.cornerClearancePx(100, extraMarginPx = 4))
    }

    @Test
    fun takesMaximumOfSafeDrawingAndRoundedCornerClearance() {
        // Portrait phone with top camera cutout (110px), small nav bar (48px),
        // zero side safeDrawing, and steep 120px physical display corners.
        val merged = SafeDeviceInsets.computeSafeInsetsPx(
            safeDrawingLeft = 0,
            safeDrawingTop = 110,
            safeDrawingRight = 0,
            safeDrawingBottom = 48,
            topLeftRadius = 120,
            topRightRadius = 120,
            bottomLeftRadius = 120,
            bottomRightRadius = 120,
            extraCornerMarginPx = 4,
        )

        // Corner clearance = ceil(120 * 0.29289) + 4 = 36 + 4 = 40px
        assertEquals(40, merged.left)
        assertEquals(110, merged.top) // cutout > corner clearance
        assertEquals(40, merged.right)
        assertEquals(48, merged.bottom) // nav bar > corner clearance
    }

    @Test
    fun respectsLandscapeCameraCutoutOnLeftEdge() {
        val merged = SafeDeviceInsets.computeSafeInsetsPx(
            safeDrawingLeft = 104,
            safeDrawingTop = 0,
            safeDrawingRight = 0,
            safeDrawingBottom = 24,
            topLeftRadius = 96,
            topRightRadius = 96,
            bottomLeftRadius = 96,
            bottomRightRadius = 96,
            extraCornerMarginPx = 2,
        )

        assertEquals(104, merged.left)
        assertTrue(merged.top >= 30)
        assertTrue(merged.right >= 30)
        assertTrue(merged.bottom >= 30)
    }

    @Test
    fun mapsPhysicalLeftRightToLogicalStartEndForLtrAndRtl() {
        assertEquals(104 to 30, SafeDeviceInsets.physicalToLogicalHorizontal(104, 30, isRtl = false))
        assertEquals(30 to 104, SafeDeviceInsets.physicalToLogicalHorizontal(104, 30, isRtl = true))
    }
}
