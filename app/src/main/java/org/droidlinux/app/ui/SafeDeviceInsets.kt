// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782

package org.droidlinux.app.ui

import android.view.RoundedCorner
import android.view.WindowInsets
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets as ComposeWindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max

/**
 * Pixel-level physical safe inset rectangle combining Android `safeDrawing`
 * (systemBars + displayCutout + IME) with geometric clearance for physical
 * rounded display corners (`RoundedCorner`).
 */
data class SafeInsetsPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Pure geometric inset calculations for display cutouts and rounded corners.
 *
 * On Android 15-17 devices with punch-hole cameras and steep rounded display
 * corners, UI elements or terminal columns drawn flush against a corner can be
 * physically clipped even when system bars are hidden or in landscape mode.
 *
 * Corner clearance formula: for a circular corner of radius `r`, the diagonal
 * inset from the outer bounding corner to the arc at 45 degrees is:
 *   `r * (1 - cos(45°))` ≈ `0.2929 * r`
 * Adding a small breathing margin (`extraMarginPx`) guarantees zero text/UI clipping.
 */
object SafeDeviceInsets {
    private val ONE_MINUS_COS_45 = 1.0 - cos(Math.PI / 4.0)

    /** Compute geometric pixel clearance for a single rounded corner radius. */
    fun cornerClearancePx(radiusPx: Int, extraMarginPx: Int = 0): Int {
        if (radiusPx <= 0) return 0
        return ceil(radiusPx * ONE_MINUS_COS_45).toInt() + extraMarginPx.coerceAtLeast(0)
    }

    /**
     * Merge physical `safeDrawing` insets (system bars + display cutout + IME) with
     * rounded corner clearances for all four corners.
     */
    fun computeSafeInsetsPx(
        safeDrawingLeft: Int,
        safeDrawingTop: Int,
        safeDrawingRight: Int,
        safeDrawingBottom: Int,
        topLeftRadius: Int,
        topRightRadius: Int,
        bottomLeftRadius: Int,
        bottomRightRadius: Int,
        extraCornerMarginPx: Int = 0,
    ): SafeInsetsPx {
        val tl = cornerClearancePx(topLeftRadius, extraCornerMarginPx)
        val tr = cornerClearancePx(topRightRadius, extraCornerMarginPx)
        val bl = cornerClearancePx(bottomLeftRadius, extraCornerMarginPx)
        val br = cornerClearancePx(bottomRightRadius, extraCornerMarginPx)

        val left = max(safeDrawingLeft, max(tl, bl))
        val top = max(safeDrawingTop, max(tl, tr))
        val right = max(safeDrawingRight, max(tr, br))
        val bottom = max(safeDrawingBottom, max(bl, br))
        return SafeInsetsPx(left = left, top = top, right = right, bottom = bottom)
    }

    /** Read all four rounded corner radii from an Android [WindowInsets] instance. */
    fun readCornerRadii(insets: WindowInsets?): IntArray {
        if (insets == null) return intArrayOf(0, 0, 0, 0)
        return intArrayOf(
            insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
            insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0,
            insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
            insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
        )
    }

    /**
     * Map physical `(left, right)` insets to logical `(start, end)` padding values
     * for both LTR and RTL locales (Android 13+ per-app languages such as Arabic).
     */
    fun physicalToLogicalHorizontal(
        leftPx: Int,
        rightPx: Int,
        isRtl: Boolean,
    ): Pair<Int, Int> = if (isRtl) rightPx to leftPx else leftPx to rightPx
}

/**
 * Composable safe-area padding that respects system bars, camera punch-hole cutouts,
 * IME keyboard height, AND physical rounded display corners on every orientation,
 * locale direction, and multi-window configuration.
 *
 * Important: never installs a `ViewCompat.setOnApplyWindowInsetsListener` on Compose's
 * root `AndroidComposeView` (doing so overwrites Compose's internal `WindowInsetsHolder`
 * listener). Instead, reading `ComposeWindowInsets.safeDrawing` and `LocalConfiguration`
 * triggers recomposition automatically on every inset, IME, or rotation change.
 */
@Composable
fun rememberSafeDevicePadding(extraCornerMarginDp: Int = 2): PaddingValues {
    val view = LocalView.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    // Observing configuration guarantees recomposition across orientation & window-size changes.
    @Suppress("UNUSED_VARIABLE")
    val configuration = LocalConfiguration.current

    val safeDrawing = ComposeWindowInsets.safeDrawing.asPaddingValues()
    val safeLeftPx = with(density) { safeDrawing.calculateLeftPadding(layoutDirection).roundToPx() }
    val safeTopPx = with(density) { safeDrawing.calculateTopPadding().roundToPx() }
    val safeRightPx = with(density) { safeDrawing.calculateRightPadding(layoutDirection).roundToPx() }
    val safeBottomPx = with(density) { safeDrawing.calculateBottomPadding().roundToPx() }
    val marginPx = with(density) { extraCornerMarginDp.dp.roundToPx() }

    val radii = SafeDeviceInsets.readCornerRadii(view.rootWindowInsets)
    val merged = SafeDeviceInsets.computeSafeInsetsPx(
        safeDrawingLeft = safeLeftPx,
        safeDrawingTop = safeTopPx,
        safeDrawingRight = safeRightPx,
        safeDrawingBottom = safeBottomPx,
        topLeftRadius = radii[0],
        topRightRadius = radii[1],
        bottomLeftRadius = radii[2],
        bottomRightRadius = radii[3],
        extraCornerMarginPx = marginPx,
    )

    val (startPx, endPx) = SafeDeviceInsets.physicalToLogicalHorizontal(
        leftPx = merged.left,
        rightPx = merged.right,
        isRtl = layoutDirection == LayoutDirection.Rtl,
    )

    return with(density) {
        PaddingValues(
            start = startPx.toDp(),
            top = merged.top.toDp(),
            end = endPx.toDp(),
            bottom = merged.bottom.toDp(),
        )
    }
}
