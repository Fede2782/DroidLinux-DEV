/*
 * DroidLinux - Verification tests ensuring guest V4L2 shim and PipeWire camera daemon
 * stay aligned with cam_proto.h and required V4L2 capture ioctls.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.camera

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V4l2ShimAndCamdContractTest {
    private fun repoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
        )
        return candidates.first { it.isFile }
    }

    @Test
    fun v4l2ShimImplementsAllRequiredCaptureIoctlsAndSyscallHooks() {
        val src = repoFile("tools/camera/v4l2-shim/libv4l2_droidlinux.c").readText()
        val requiredIoctls = listOf(
            "VIDIOC_QUERYCAP",
            "VIDIOC_ENUM_FMT",
            "VIDIOC_ENUM_FRAMESIZES",
            "VIDIOC_ENUM_FRAMEINTERVALS",
            "VIDIOC_G_FMT",
            "VIDIOC_S_FMT",
            "VIDIOC_TRY_FMT",
            "VIDIOC_REQBUFS",
            "VIDIOC_QUERYBUF",
            "VIDIOC_QBUF",
            "VIDIOC_DQBUF",
            "VIDIOC_STREAMON",
            "VIDIOC_STREAMOFF",
        )
        for (ioctl in requiredIoctls) {
            assertTrue("V4L2 shim missing $ioctl", src.contains(ioctl))
        }
        assertTrue(src.contains("SCM_RIGHTS"))
        assertTrue(src.contains("DL_CAM_CMD_START_STREAM"))
        assertTrue(src.contains("DL_CAM_CMD_STOP_STREAM"))
        assertTrue(src.contains("void *mmap("))
    }

    @Test
    fun pipewireCamdAdvertisesVideoSourceAndLazyStreams() {
        val src = repoFile("tools/camera/droidlinux-camd/droidlinux-camd.c").readText()
        assertTrue(src.contains("PW_KEY_MEDIA_CLASS, \"Video/Source\""))
        assertTrue(src.contains("PW_KEY_MEDIA_ROLE, \"Camera\""))
        assertTrue(src.contains("PW_STREAM_STATE_STREAMING"))
        assertTrue(src.contains("DL_CAM_CMD_START_STREAM"))
        assertTrue(src.contains("DL_CAM_CMD_STOP_STREAM"))
        assertTrue(src.contains("SCM_RIGHTS"))
    }
}
