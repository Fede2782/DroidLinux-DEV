/*
 * DroidLinux - Shared binary protocol & memfd triple-buffer ring layout for
 * the userspace Android -> Linux camera bridge (CameraBridgeService, droidlinux-camd,
 * and libv4l2_droidlinux.so).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#ifndef DROIDLINUX_CAM_PROTO_H
#define DROIDLINUX_CAM_PROTO_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DL_CAM_MAGIC          0x444C4341u /* "DLCA" */
#define DL_CAM_PROTO_VERSION  1u
#define DL_CAM_RING_SLOTS     3u
#define DL_CAM_RING_DATA_OFF  4096u

/* V4L2-compatible FourCC pixel format codes */
#define DL_CAM_FMT_NV12       0x3231564Eu /* 'NV12' */
#define DL_CAM_FMT_I420       0x30323449u /* 'YU12' / 'I420' */

#define DL_CAM_FMT_MASK_NV12  (1u << 0)
#define DL_CAM_FMT_MASK_I420  (1u << 1)

/* Lens identifiers */
#define DL_CAM_LENS_AUTO      0u
#define DL_CAM_LENS_FRONT     1u
#define DL_CAM_LENS_BACK      2u

/* Client -> Host commands */
#define DL_CAM_CMD_HELLO        1u
#define DL_CAM_CMD_START_STREAM 2u
#define DL_CAM_CMD_STOP_STREAM  3u
#define DL_CAM_CMD_PING         4u

/* Host -> Client responses & notifications */
#define DL_CAM_RESP_HELLO          101u
#define DL_CAM_RESP_STREAM_STARTED 102u
#define DL_CAM_RESP_FRAME_READY    103u
#define DL_CAM_RESP_STOPPED        104u
#define DL_CAM_RESP_PONG           105u
#define DL_CAM_RESP_ERROR          199u

struct dl_cam_msg_header {
    uint32_t magic;
    uint32_t version;
    uint32_t type;
    uint32_t payload_len;
};

struct dl_cam_profile {
    uint32_t width;
    uint32_t height;
    uint32_t fps;
};

struct dl_cam_hello_resp {
    char name[64];
    uint32_t active_lens;
    uint32_t supported_formats_mask;
    uint32_t profile_count;
    uint32_t reserved;
    struct dl_cam_profile profiles[4];
};

struct dl_cam_start_req {
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    uint32_t pixel_format;
};

/* Sent with SCM_RIGHTS carrying the shared memfd ring buffer FD */
struct dl_cam_stream_started_resp {
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    uint32_t pixel_format;
    uint32_t slot_count;
    uint32_t slot_size;
    uint32_t ring_total_size;
    uint32_t reserved;
};

struct dl_cam_frame_ready {
    uint32_t slot_index;
    uint32_t sequence;
    uint32_t bytes_used;
    uint32_t privacy_muted;
    int64_t timestamp_ns;
};

struct dl_cam_error_resp {
    int32_t err_code;
    char message[60];
};

/* Shared memory header at offset 0 of the memfd; frame slots start at DL_CAM_RING_DATA_OFF */
struct dl_cam_ring_header {
    uint32_t magic;
    uint32_t version;
    uint32_t width;
    uint32_t height;
    uint32_t pixel_format;
    uint32_t slot_count;
    uint32_t slot_size;
    uint32_t privacy_muted;
    volatile uint32_t write_seq;
    volatile uint32_t latest_slot;
    uint32_t reserved[2];
    int64_t timestamps_ns[DL_CAM_RING_SLOTS];
    uint32_t bytes_used[DL_CAM_RING_SLOTS];
};

static inline uint32_t dl_cam_yuv420_frame_bytes(uint32_t width, uint32_t height) {
    return width * height + ((width * height) / 2u);
}

static inline uint32_t dl_cam_align4k(uint32_t size) {
    return (size + 4095u) & ~4095u;
}

static inline uint32_t dl_cam_ring_total_bytes(uint32_t width, uint32_t height, uint32_t slots) {
    uint32_t slot_sz = dl_cam_align4k(dl_cam_yuv420_frame_bytes(width, height));
    return DL_CAM_RING_DATA_OFF + slot_sz * slots;
}

#ifdef __cplusplus
}
#endif

#endif /* DROIDLINUX_CAM_PROTO_H */
