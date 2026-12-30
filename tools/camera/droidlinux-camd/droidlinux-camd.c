/*
 * DroidLinux - Guest PipeWire Virtual Camera Daemon (droidlinux-camd).
 * Connects to Android CameraBridgeService over cam.sock (memfd triple-buffered ring via
 * SCM_RIGHTS) and registers a PipeWire Video/Source camera node for WirePlumber,
 * xdg-desktop-portal, Firefox/Chromium WebRTC, OBS Studio, and KDE Plasma.
 *
 * Lazily starts/stops Android camera capture on PW_STREAM_STATE_STREAMING transitions
 * so Android's camera hardware and green privacy indicator remain off when idle.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <pipewire/pipewire.h>
#include <spa/param/video/format-utils.h>
#include <spa/pod/builder.h>

#include "../../../app/src/main/cpp/camera/cam_proto.h"

struct camd_ctx {
    struct pw_main_loop *loop;
    struct pw_stream *stream;
    struct spa_source *sock_source;
    char sock_path[256];
    int sock_fd;
    int ring_fd;
    void *ring_map;
    size_t ring_size;
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    uint32_t pixel_format;
    uint32_t slot_size;
    bool streaming;
    struct spa_video_info_raw video_info;
};

static struct camd_ctx g_ctx;

static int send_cmd(int fd, uint32_t type, const void *payload, uint32_t len) {
    struct dl_cam_msg_header hdr = {
        .magic = DL_CAM_MAGIC,
        .version = DL_CAM_PROTO_VERSION,
        .type = type,
        .payload_len = len,
    };
    uint8_t buf[sizeof(hdr) + 128];
    if (len > 128) return -1;
    memcpy(buf, &hdr, sizeof(hdr));
    if (len > 0 && payload) memcpy(buf + sizeof(hdr), payload, len);
    ssize_t n = send(fd, buf, sizeof(hdr) + len, MSG_NOSIGNAL);
    return (n == (ssize_t)(sizeof(hdr) + len)) ? 0 : -1;
}

static int recv_msg_with_fd(int fd, struct dl_cam_msg_header *hdr, void *payload,
                            size_t max_payload, int *received_fd) {
    *received_fd = -1;
    uint8_t raw[sizeof(*hdr) + 512];
    struct iovec iov = { .iov_base = raw, .iov_len = sizeof(*hdr) };
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t n = recvmsg(fd, &msg, 0);
    if (n != (ssize_t)sizeof(*hdr)) return -1;
    memcpy(hdr, raw, sizeof(*hdr));
    if (hdr->magic != DL_CAM_MAGIC || hdr->version != DL_CAM_PROTO_VERSION ||
        hdr->payload_len > max_payload) {
        return -1;
    }

    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            memcpy(received_fd, CMSG_DATA(c), sizeof(int));
            break;
        }
    }

    size_t got = 0;
    while (got < hdr->payload_len) {
        ssize_t r = recv(fd, (uint8_t *)payload + got, hdr->payload_len - got, 0);
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static void unmap_ring(struct camd_ctx *ctx) {
    if (ctx->ring_map && ctx->ring_map != MAP_FAILED) {
        munmap(ctx->ring_map, ctx->ring_size);
    }
    ctx->ring_map = NULL;
    ctx->ring_size = 0;
    if (ctx->ring_fd >= 0) {
        close(ctx->ring_fd);
        ctx->ring_fd = -1;
    }
}

static int connect_cam_socket(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", path);
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void stop_android_stream(struct camd_ctx *ctx) {
    if (!ctx->streaming) return;
    ctx->streaming = false;
    if (ctx->sock_fd >= 0) {
        send_cmd(ctx->sock_fd, DL_CAM_CMD_STOP_STREAM, NULL, 0);
    }
    unmap_ring(ctx);
}

static void start_android_stream(struct camd_ctx *ctx) {
    if (ctx->streaming || ctx->sock_fd < 0) return;
    struct dl_cam_start_req req = {
        .width = ctx->width ? ctx->width : 1280u,
        .height = ctx->height ? ctx->height : 720u,
        .fps = ctx->fps ? ctx->fps : 30u,
        .pixel_format = ctx->pixel_format ? ctx->pixel_format : DL_CAM_FMT_NV12,
    };
    if (send_cmd(ctx->sock_fd, DL_CAM_CMD_START_STREAM, &req, sizeof(req)) != 0) return;

    struct dl_cam_msg_header hdr;
    struct dl_cam_stream_started_resp resp;
    int rfd = -1;
    if (recv_msg_with_fd(ctx->sock_fd, &hdr, &resp, sizeof(resp), &rfd) != 0 ||
        hdr.type != DL_CAM_RESP_STREAM_STARTED || rfd < 0) {
        if (rfd >= 0) close(rfd);
        return;
    }
    void *map = mmap(NULL, resp.ring_total_size, PROT_READ, MAP_SHARED, rfd, 0);
    if (map == MAP_FAILED) {
        close(rfd);
        return;
    }
    unmap_ring(ctx);
    ctx->ring_fd = rfd;
    ctx->ring_map = map;
    ctx->ring_size = resp.ring_total_size;
    ctx->width = resp.width;
    ctx->height = resp.height;
    ctx->fps = resp.fps;
    ctx->pixel_format = resp.pixel_format;
    ctx->slot_size = resp.slot_size;
    ctx->streaming = true;
}

static void push_frame_to_pipewire(struct camd_ctx *ctx, const struct dl_cam_frame_ready *fr) {
    if (!ctx->stream || !ctx->ring_map || !ctx->streaming) return;
    if (fr->slot_index >= DL_CAM_RING_SLOTS) return;

    struct pw_buffer *b = pw_stream_dequeue_buffer(ctx->stream);
    if (!b) return;
    struct spa_buffer *buf = b->buffer;
    if (!buf || buf->n_datas < 1 || !buf->datas[0].data) {
        pw_stream_queue_buffer(ctx->stream, b);
        return;
    }

    const uint8_t *src = (const uint8_t *)ctx->ring_map +
                         DL_CAM_RING_DATA_OFF +
                         (size_t)fr->slot_index * ctx->slot_size;
    uint32_t copy_len = fr->bytes_used;
    if (copy_len > buf->datas[0].maxsize) copy_len = buf->datas[0].maxsize;
    memcpy(buf->datas[0].data, src, copy_len);

    buf->datas[0].chunk->offset = 0;
    buf->datas[0].chunk->stride = (int32_t)ctx->width;
    buf->datas[0].chunk->size = copy_len;
    pw_stream_queue_buffer(ctx->stream, b);
}

static void on_socket_event(void *userdata, int fd, uint32_t mask) {
    struct camd_ctx *ctx = (struct camd_ctx *)userdata;
    if (mask & (SPA_IO_ERR | SPA_IO_HUP)) {
        stop_android_stream(ctx);
        pw_main_loop_quit(ctx->loop);
        return;
    }
    if (mask & SPA_IO_IN) {
        struct dl_cam_msg_header hdr;
        uint8_t payload[512];
        int rfd = -1;
        if (recv_msg_with_fd(fd, &hdr, payload, sizeof(payload), &rfd) != 0) {
            if (rfd >= 0) close(rfd);
            return;
        }
        if (rfd >= 0) close(rfd);
        if (hdr.type == DL_CAM_RESP_FRAME_READY && hdr.payload_len == sizeof(struct dl_cam_frame_ready)) {
            struct dl_cam_frame_ready fr;
            memcpy(&fr, payload, sizeof(fr));
            push_frame_to_pipewire(ctx, &fr);
        }
    }
}

static void on_stream_state_changed(void *userdata, enum pw_stream_state old,
                                    enum pw_stream_state state, const char *error) {
    struct camd_ctx *ctx = (struct camd_ctx *)userdata;
    (void)old;
    (void)error;
    if (state == PW_STREAM_STATE_STREAMING) {
        start_android_stream(ctx);
    } else if (state == PW_STREAM_STATE_PAUSED || state == PW_STREAM_STATE_UNCONNECTED) {
        stop_android_stream(ctx);
    }
}

static void on_stream_param_changed(void *userdata, uint32_t id, const struct spa_pod *param) {
    struct camd_ctx *ctx = (struct camd_ctx *)userdata;
    if (!param || id != SPA_PARAM_Format) return;
    if (spa_format_video_raw_parse(param, &ctx->video_info) < 0) return;

    ctx->width = ctx->video_info.size.width ? ctx->video_info.size.width : 1280u;
    ctx->height = ctx->video_info.size.height ? ctx->video_info.size.height : 720u;
    ctx->fps = (ctx->video_info.framerate.denom > 0)
                   ? (ctx->video_info.framerate.num / ctx->video_info.framerate.denom)
                   : 30u;
    ctx->pixel_format = (ctx->video_info.format == SPA_VIDEO_FORMAT_I420)
                            ? DL_CAM_FMT_I420
                            : DL_CAM_FMT_NV12;

    uint32_t frame_bytes = dl_cam_yuv420_frame_bytes(ctx->width, ctx->height);
    uint8_t buffer[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buffer, sizeof(buffer));
    const struct spa_pod *params[1];
    params[0] = spa_pod_builder_add_object(
        &b, SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers,
        SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 8),
        SPA_PARAM_BUFFERS_blocks, SPA_POD_Int(1),
        SPA_PARAM_BUFFERS_size, SPA_POD_Int((int32_t)frame_bytes),
        SPA_PARAM_BUFFERS_stride, SPA_POD_Int((int32_t)ctx->width));
    pw_stream_update_params(ctx->stream, params, 1);
}

static const struct pw_stream_events g_stream_events = {
    PW_VERSION_STREAM_EVENTS,
    .state_changed = on_stream_state_changed,
    .param_changed = on_stream_param_changed,
};

static void on_signal(void *userdata, int signal_number) {
    (void)signal_number;
    struct camd_ctx *ctx = (struct camd_ctx *)userdata;
    pw_main_loop_quit(ctx->loop);
}

int main(int argc, char **argv) {
    memset(&g_ctx, 0, sizeof(g_ctx));
    g_ctx.sock_fd = -1;
    g_ctx.ring_fd = -1;
    g_ctx.width = 1280;
    g_ctx.height = 720;
    g_ctx.fps = 30;
    g_ctx.pixel_format = DL_CAM_FMT_NV12;
    snprintf(g_ctx.sock_path, sizeof(g_ctx.sock_path), "%s",
             getenv("DROIDLINUX_CAM_SOCK") ? getenv("DROIDLINUX_CAM_SOCK")
                                           : "/run/droidlinux/camera/cam.sock");

    for (int i = 1; i + 1 < argc; i++) {
        if (strcmp(argv[i], "--socket") == 0) {
            snprintf(g_ctx.sock_path, sizeof(g_ctx.sock_path), "%s", argv[++i]);
        }
    }

    g_ctx.sock_fd = connect_cam_socket(g_ctx.sock_path);
    if (g_ctx.sock_fd < 0) {
        fprintf(stderr, "droidlinux-camd: could not connect to %s: %s\n",
                g_ctx.sock_path, strerror(errno));
        return 1;
    }

    /* Probe advertised camera metadata */
    send_cmd(g_ctx.sock_fd, DL_CAM_CMD_HELLO, NULL, 0);
    struct dl_cam_msg_header hdr;
    struct dl_cam_hello_resp hello;
    int ignored_fd = -1;
    if (recv_msg_with_fd(g_ctx.sock_fd, &hdr, &hello, sizeof(hello), &ignored_fd) != 0 ||
        hdr.type != DL_CAM_RESP_HELLO) {
        snprintf(hello.name, sizeof(hello.name), "DroidLinux Camera");
    }
    if (ignored_fd >= 0) close(ignored_fd);

    pw_init(&argc, &argv);
    g_ctx.loop = pw_main_loop_new(NULL);
    struct pw_loop *pwloop = pw_main_loop_get_loop(g_ctx.loop);
    pw_loop_add_signal(pwloop, SIGINT, on_signal, &g_ctx);
    pw_loop_add_signal(pwloop, SIGTERM, on_signal, &g_ctx);

    g_ctx.sock_source = pw_loop_add_io(pwloop, g_ctx.sock_fd,
                                       SPA_IO_IN | SPA_IO_ERR | SPA_IO_HUP,
                                       false, on_socket_event, &g_ctx);

    struct pw_properties *props = pw_properties_new(
        PW_KEY_MEDIA_TYPE, "Video",
        PW_KEY_MEDIA_CATEGORY, "Capture",
        PW_KEY_MEDIA_ROLE, "Camera",
        PW_KEY_MEDIA_CLASS, "Video/Source",
        PW_KEY_NODE_NAME, "droidlinux-camera",
        PW_KEY_NODE_DESCRIPTION, hello.name[0] ? hello.name : "DroidLinux Camera",
        NULL);

    g_ctx.stream = pw_stream_new_simple(pwloop, "droidlinux-camera", props,
                                        &g_stream_events, &g_ctx);

    uint8_t pod_buf[1024];
    struct spa_pod_builder b = SPA_POD_BUILDER_INIT(pod_buf, sizeof(pod_buf));
    const struct spa_pod *params[1];
    params[0] = spa_pod_builder_add_object(
        &b, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
        SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
        SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
        SPA_FORMAT_VIDEO_format, SPA_POD_CHOICE_ENUM_Id(
            3, SPA_VIDEO_FORMAT_NV12, SPA_VIDEO_FORMAT_NV12, SPA_VIDEO_FORMAT_I420),
        SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_ENUM_Rectangle(
            4,
            SPA_RECTANGLE(1280, 720),
            SPA_RECTANGLE(640, 480),
            SPA_RECTANGLE(1280, 720),
            SPA_RECTANGLE(1920, 1080)),
        SPA_FORMAT_VIDEO_framerate, SPA_POD_Fraction(&SPA_FRACTION(30, 1)));

    pw_stream_connect(g_ctx.stream, PW_DIRECTION_OUTPUT, PW_ID_ANY,
                      PW_STREAM_FLAG_DRIVER | PW_STREAM_FLAG_MAP_BUFFERS,
                      params, 1);

    pw_main_loop_run(g_ctx.loop);

    stop_android_stream(&g_ctx);
    if (g_ctx.sock_source) pw_loop_destroy_source(pwloop, g_ctx.sock_source);
    if (g_ctx.stream) pw_stream_destroy(g_ctx.stream);
    if (g_ctx.loop) pw_main_loop_destroy(g_ctx.loop);
    if (g_ctx.sock_fd >= 0) close(g_ctx.sock_fd);
    pw_deinit();
    return 0;
}
