/*
 * DroidLinux - Internal Android camera bridge configuration & sensor orientation math.
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.camera

enum class CameraLens(val key: String, val displayName: String, val protoId: Int) {
    AUTO("auto", "Auto (Front preferred)", 0),
    FRONT("front", "Front Camera", 1),
    BACK("back", "Back Camera", 2);

    companion object {
        fun fromKey(key: String?): CameraLens = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class CameraProfile(
    val key: String,
    val displayName: String,
    val width: Int,
    val height: Int,
    val fps: Int,
) {
    SD_480P("480p30", "640×480 @ 30 fps", 640, 480, 30),
    HD_720P("720p30", "1280×720 @ 30 fps", 1280, 720, 30),
    FHD_1080P("1080p30", "1920×1080 @ 30 fps", 1920, 1080, 30);

    companion object {
        fun fromKey(key: String?): CameraProfile = entries.firstOrNull { it.key == key } ?: HD_720P
    }
}

enum class CameraPixelFormat(val key: String, val fourcc: Int) {
    NV12("NV12", 0x3231564E),
    I420("I420", 0x30323449);

    companion object {
        fun fromFourcc(fourcc: Int): CameraPixelFormat =
            entries.firstOrNull { it.fourcc == fourcc } ?: NV12
    }
}

object CameraRotation {
    /**
     * Computes clockwise rotation degrees (0, 90, 180, or 270) required to orient raw
     * Android camera sensor buffers upright for Linux desktop consumers.
     */
    fun computeUprightRotation(
        sensorOrientationDegrees: Int,
        displayRotationDegrees: Int,
        isFrontFacing: Boolean,
    ): Int {
        val sensor = ((sensorOrientationDegrees % 360) + 360) % 360
        val display = ((displayRotationDegrees % 360) + 360) % 360
        return if (isFrontFacing) {
            (sensor + display) % 360
        } else {
            (sensor - display + 360) % 360
        }
    }
}
