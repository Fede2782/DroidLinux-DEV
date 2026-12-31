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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pixel-level physical safe inset rectangle combining Android `safeDrawing`
 * (systemBars + displayCutout + IME) with exact geometric clearance for physical
 * rounded display corners (`RoundedCorner`).
 */
data class SafeInsetsPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Logical `Dp` safe-area insets for edge-to-edge Material 3 Expressive layouts.
 *
 * Per Android 15–17 edge-to-edge guidelines, colored surfaces (top bars, bottom
 * extra-keys bar, screen backgrounds) extend full-bleed behind system bars and
 * cutouts while ONLY interactive content (text, icons, buttons, terminal cells)
 * is padded by these insets.
 */
data class SafeDeviceInsetsDp(
    val start: Dp,
    val top: Dp,
    val end: Dp,
    val bottom: Dp,
) {
    fun toPaddingValues(): PaddingValues = PaddingValues(start = start, top = top, end = end, bottom = bottom)
}

/**
 * Pure geometric inset calculations for display cutouts and rounded corners.
 *
 * Instead of blindly applying a large symmetric horizontal inset even when the
 * status bar or navigation bar already pushes content past the corner curve
 * (which would create ugly side borders on portrait phones), we:
 *  1. Ensure `top` and `bottom` clear at least `r * (1 - cos(45°))` for their corners.
 *  2. Compute the exact horizontal circular-arc chord inset at the already-secured
 *     vertical distance `y`:
 *       `x(y) = 0` when `y >= r`, else `r - sqrt(r^2 - (r - y)^2)`.
 *
 * This guarantees zero clipping on every orientation and rounded display while
 * keeping portrait screens clean and border-free.
 */
object SafeDeviceInsets {
    private val ONE_MINUS_COS_45 = 1.0 - cos(Math.PI / 4.0)

    /** Compute 45-degree diagonal pixel clearance for a single rounded corner radius. */
    fun cornerClearancePx(radiusPx: Int, extraMarginPx: Int = 0): Int {
        if (radiusPx <= 0) return 0
        return ceil(radiusPx * ONE_MINUS_COS_45).toInt() + extraMarginPx.coerceAtLeast(0)
    }

    /**
     * Compute the exact horizontal inset needed to clear a circular corner of [radiusPx]
     * at vertical distance [verticalInsetPx] from the screen edge. Returns `0` once
     * [verticalInsetPx] reaches or exceeds [radiusPx].
     */
    fun horizontalCornerClearancePx(
        radiusPx: Int,
        verticalInsetPx: Int,
        extraMarginPx: Int = 0,
    ): Int {
        if (radiusPx <= 0 || verticalInsetPx >= radiusPx) return 0
        val dy = (radiusPx - verticalInsetPx.coerceAtLeast(0)).toDouble()
        val r = radiusPx.toDouble()
        val chord = r - sqrt((r * r - dy * dy).coerceAtLeast(0.0))
        val px = ceil(chord).toInt()
        return if (px <= 0) 0 else px + extraMarginPx.coerceAtLeast(0)
    }

    /**
     * Merge physical `safeDrawing` insets (system bars + display cutout + IME) with
     * exact circular-arc rounded corner clearances for all four corners.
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
        val top = max(
            safeDrawingTop,
            max(
                cornerClearancePx(topLeftRadius, extraCornerMarginPx),
                cornerClearancePx(topRightRadius, extraCornerMarginPx),
            ),
        )
        val bottom = max(
            safeDrawingBottom,
            max(
                cornerClearancePx(bottomLeftRadius, extraCornerMarginPx),
                cornerClearancePx(bottomRightRadius, extraCornerMarginPx),
            ),
        )

        val leftCorner = max(
            horizontalCornerClearancePx(topLeftRadius, top, extraCornerMarginPx),
            horizontalCornerClearancePx(bottomLeftRadius, bottom, extraCornerMarginPx),
        )
        val rightCorner = max(
            horizontalCornerClearancePx(topRightRadius, top, extraCornerMarginPx),
            horizontalCornerClearancePx(bottomRightRadius, bottom, extraCornerMarginPx),
        )

        val left = max(safeDrawingLeft, leftCorner)
        val right = max(safeDrawingRight, rightCorner)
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
 * Returns individual logical safe-area insets (`start`, `top`, `end`, `bottom`) so screens
 * can render edge-to-edge colored surfaces while keeping text, icons, buttons, and PTY
 * cells strictly inside cutouts, system bars, IME, and rounded display corners.
 */
@Composable
fun rememberSafeDeviceInsets(extraCornerMarginDp: Int = 2): SafeDeviceInsetsDp {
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
        SafeDeviceInsetsDp(
            start = startPx.toDp(),
            top = merged.top.toDp(),
            end = endPx.toDp(),
            bottom = merged.bottom.toDp(),
        )
    }
}

/** Convenience wrapper returning [rememberSafeDeviceInsets] as [PaddingValues]. */
@Composable
fun rememberSafeDevicePadding(extraCornerMarginDp: Int = 2): PaddingValues =
    rememberSafeDeviceInsets(extraCornerMarginDp).toPaddingValues()
