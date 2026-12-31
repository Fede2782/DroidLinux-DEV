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
 * Pixel-level physical safe insets separated by vertical screen zone so that
 * opening or closing the on-screen keyboard (IME) NEVER causes lateral margins
 * on the top bar or middle body (Terminal) to shift.
 */
data class SafeInsetsPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val topLeft: Int = left,
    val topRight: Int = right,
    val bodyLeft: Int = left,
    val bodyRight: Int = right,
    val bottomLeft: Int = left,
    val bottomRight: Int = right,
)

/**
 * Logical `Dp` safe-area insets for edge-to-edge Material 3 Expressive layouts:
 *  - `topBarStart` / `topBarEnd`: horizontal clearance for top bars (top corners + cutout ONLY).
 *  - `bodyStart` / `bodyEnd`: horizontal clearance for middle content such as the Terminal
 *    canvas (display cutout ONLY — 0dp in portrait whether the keyboard is open or closed).
 *  - `bottomBarStart` / `bottomBarEnd`: horizontal clearance for bottom-edge bars
 *    (bottom corners + cutout).
 *  - `start` / `end`: conservative union (`max` across zones) for single-scroll screens.
 */
data class SafeDeviceInsetsDp(
    val start: Dp,
    val top: Dp,
    val end: Dp,
    val bottom: Dp,
    val topBarStart: Dp = start,
    val topBarEnd: Dp = end,
    val bodyStart: Dp = start,
    val bodyEnd: Dp = end,
    val bottomBarStart: Dp = start,
    val bottomBarEnd: Dp = end,
) {
    fun toPaddingValues(): PaddingValues = PaddingValues(start = start, top = top, end = end, bottom = bottom)
}

/**
 * Pure geometric inset calculations for display cutouts and rounded corners.
 *
 * Computes zone-specific circular-arc chord clearances so:
 *  - Top bars depend ONLY on top corners + side cutout (never affected by IME).
 *  - Middle body (Terminal) depends ONLY on side cutout (`safeDrawingLeft`/`Right`),
 *    keeping a rock-solid 0dp side margin on portrait phones whether IME is open or closed.
 *  - Bottom bars depend ONLY on bottom corners + side cutout.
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
     * zone-specific circular-arc rounded corner clearances for all four corners.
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

        val topLeft = max(safeDrawingLeft, horizontalCornerClearancePx(topLeftRadius, top, extraCornerMarginPx))
        val topRight = max(safeDrawingRight, horizontalCornerClearancePx(topRightRadius, top, extraCornerMarginPx))
        val bottomLeft = max(safeDrawingLeft, horizontalCornerClearancePx(bottomLeftRadius, bottom, extraCornerMarginPx))
        val bottomRight = max(safeDrawingRight, horizontalCornerClearancePx(bottomRightRadius, bottom, extraCornerMarginPx))

        val left = max(topLeft, bottomLeft)
        val right = max(topRight, bottomRight)
        return SafeInsetsPx(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            topLeft = topLeft,
            topRight = topRight,
            bodyLeft = safeDrawingLeft,
            bodyRight = safeDrawingRight,
            bottomLeft = bottomLeft,
            bottomRight = bottomRight,
        )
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
 * Returns zone-specific logical safe-area insets so screens can render edge-to-edge
 * colored surfaces without lateral margins shifting when the IME keyboard opens or closes.
 */
@Composable
fun rememberSafeDeviceInsets(extraCornerMarginDp: Int = 2): SafeDeviceInsetsDp {
    val view = LocalView.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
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

    val isRtl = layoutDirection == LayoutDirection.Rtl
    val (startPx, endPx) = SafeDeviceInsets.physicalToLogicalHorizontal(merged.left, merged.right, isRtl)
    val (topStartPx, topEndPx) = SafeDeviceInsets.physicalToLogicalHorizontal(merged.topLeft, merged.topRight, isRtl)
    val (bodyStartPx, bodyEndPx) = SafeDeviceInsets.physicalToLogicalHorizontal(merged.bodyLeft, merged.bodyRight, isRtl)
    val (botStartPx, botEndPx) = SafeDeviceInsets.physicalToLogicalHorizontal(merged.bottomLeft, merged.bottomRight, isRtl)

    return with(density) {
        SafeDeviceInsetsDp(
            start = startPx.toDp(),
            top = merged.top.toDp(),
            end = endPx.toDp(),
            bottom = merged.bottom.toDp(),
            topBarStart = topStartPx.toDp(),
            topBarEnd = topEndPx.toDp(),
            bodyStart = bodyStartPx.toDp(),
            bodyEnd = bodyEndPx.toDp(),
            bottomBarStart = botStartPx.toDp(),
            bottomBarEnd = botEndPx.toDp(),
        )
    }
}

/** Convenience wrapper returning [rememberSafeDeviceInsets] as [PaddingValues]. */
@Composable
fun rememberSafeDevicePadding(extraCornerMarginDp: Int = 2): PaddingValues =
    rememberSafeDeviceInsets(extraCornerMarginDp).toPaddingValues()
