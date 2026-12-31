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
    fun computesZeroHorizontalCornerInsetWhenVerticalBarsAlreadyClearCornerArc() {
        // When top/bottom inset >= radius, the vertical screen edges are straight -> 0px needed.
        assertEquals(0, SafeDeviceInsets.horizontalCornerClearancePx(100, verticalInsetPx = 100))
        assertEquals(0, SafeDeviceInsets.horizontalCornerClearancePx(100, verticalInsetPx = 140))

        // Portrait phone with top status bar (110px >= 100px) and nav bar (100px >= 100px):
        // zero ugly side borders!
        val portrait = SafeDeviceInsets.computeSafeInsetsPx(
            safeDrawingLeft = 0,
            safeDrawingTop = 110,
            safeDrawingRight = 0,
            safeDrawingBottom = 100,
            topLeftRadius = 100,
            topRightRadius = 100,
            bottomLeftRadius = 100,
            bottomRightRadius = 100,
            extraCornerMarginPx = 4,
        )
        assertEquals(0, portrait.left)
        assertEquals(110, portrait.top)
        assertEquals(0, portrait.right)
        assertEquals(100, portrait.bottom)
    }

    @Test
    fun computesMinimalChordClearanceWhenBottomBarIsShorterThanCornerRadius() {
        // Portrait phone with top cutout (110px), shorter gesture bar (64px), and 100px corners.
        // At y=64 on r=100: x = 100 - sqrt(100^2 - 36^2) = 100 - 93.295 = 6.705 -> ceil = 7 + 2 = 9px.
        val merged = SafeDeviceInsets.computeSafeInsetsPx(
            safeDrawingLeft = 0,
            safeDrawingTop = 110,
            safeDrawingRight = 0,
            safeDrawingBottom = 64,
            topLeftRadius = 100,
            topRightRadius = 100,
            bottomLeftRadius = 100,
            bottomRightRadius = 100,
            extraCornerMarginPx = 2,
        )
        assertEquals(9, merged.left)
        assertEquals(110, merged.top)
        assertEquals(9, merged.right)
        assertEquals(64, merged.bottom)

        // Zone-specific insets: top bar and middle body (Terminal) stay 0px regardless of IME state!
        assertEquals(0, merged.topLeft)
        assertEquals(0, merged.topRight)
        assertEquals(0, merged.bodyLeft)
        assertEquals(0, merged.bodyRight)
        assertEquals(9, merged.bottomLeft)
        assertEquals(9, merged.bottomRight)

        // When the IME keyboard opens (bottom=900px), top bar and body stay identically 0px (zero shift!).
        val imeOpen = SafeDeviceInsets.computeSafeInsetsPx(
            safeDrawingLeft = 0,
            safeDrawingTop = 110,
            safeDrawingRight = 0,
            safeDrawingBottom = 900,
            topLeftRadius = 100,
            topRightRadius = 100,
            bottomLeftRadius = 100,
            bottomRightRadius = 100,
            extraCornerMarginPx = 2,
        )
        assertEquals(merged.topLeft, imeOpen.topLeft)
        assertEquals(merged.topRight, imeOpen.topRight)
        assertEquals(merged.bodyLeft, imeOpen.bodyLeft)
        assertEquals(merged.bodyRight, imeOpen.bodyRight)
        assertEquals(0, imeOpen.bottomLeft)
        assertEquals(0, imeOpen.bottomRight)
    }

    @Test
    fun respectsLandscapeCameraCutoutOnLeftEdgeAndCornerOnRightEdge() {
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
        assertTrue(merged.right >= 24)
        assertTrue(merged.bottom >= 30)
    }

    @Test
    fun mapsPhysicalLeftRightToLogicalStartEndForLtrAndRtl() {
        assertEquals(104 to 30, SafeDeviceInsets.physicalToLogicalHorizontal(104, 30, isRtl = false))
        assertEquals(30 to 104, SafeDeviceInsets.physicalToLogicalHorizontal(104, 30, isRtl = true))
    }
}
