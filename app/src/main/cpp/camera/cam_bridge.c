/*
 * DroidLinux - Native Android Camera Bridge (Unix socket server + memfd triple-buffer ring
 * + SCM_RIGHTS FD passing + YUV_420_888 -> NV12/I420 rotation converter).
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "cam_proto.h"

#define TAG "DroidLinuxCam"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif

static int create_memfd(const char *name) {
#ifdef __NR_memfd_create
    return (int)syscall(__NR_memfd_create, name, MFD_CLOEXEC);
#else
    errno = ENOSYS;
    return -1;
#endif
}

struct dl_cam_server {
    pthread_mutex_t lock;
    pthread_t thread;
    bool running;
    int listen_fd;
    int client_fd;
    int wake_pipe[2];
    char sock_path[256];

    /* Ring buffer */
    int ring_fd;
    void *ring_map;
    size_t ring_size;
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    uint32_t pixel_format;
    uint32_t slot_size;
    uint32_t write_seq;
    bool streaming;
    bool privacy_muted;

    /* Metadata */
    char camera_name[64];
    uint32_t active_lens;

    /* JNI callbacks */
    JavaVM *jvm;
    jclass bridge_cls;
    jmethodID mid_on_start;
    jmethodID mid_on_stop;
};

static struct dl_cam_server g_srv = {
    .lock = PTHREAD_MUTEX_INITIALIZER,
    .running = false,
    .listen_fd = -1,
    .client_fd = -1,
    .wake_pipe = { -1, -1 },
    .ring_fd = -1,
    .ring_map = NULL,
    .camera_name = "DroidLinux Camera",
    .active_lens = DL_CAM_LENS_FRONT,
};

static int send_all_with_fd(int fd, const void *buf, size_t len, int attach_fd) {
    struct iovec iov = { .iov_base = (void *)buf, .iov_len = len };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;

    char cbuf[CMSG_SPACE(sizeof(int))];
    if (attach_fd >= 0) {
        memset(cbuf, 0, sizeof(cbuf));
        msg.msg_control = cbuf;
        msg.msg_controllen = sizeof(cbuf);
        struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(cmsg), &attach_fd, sizeof(int));
    }

    ssize_t n = sendmsg(fd, &msg, MSG_NOSIGNAL);
    return (n == (ssize_t)len) ? 0 : -1;
}

static int recv_exact(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    size_t got = 0;
    while (got < len) {
        ssize_t n = recv(fd, p + got, len - got, 0);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return -1;
        }
        got += (size_t)n;
    }
    return 0;
}

static int send_msg(int fd, uint32_t type, const void *payload, uint32_t payload_len, int attach_fd) {
    struct dl_cam_msg_header hdr = {
        .magic = DL_CAM_MAGIC,
        .version = DL_CAM_PROTO_VERSION,
        .type = type,
        .payload_len = payload_len,
    };
    uint8_t frame[sizeof(hdr) + 512];
    if (payload_len > 512) return -1;
    memcpy(frame, &hdr, sizeof(hdr));
    if (payload_len > 0 && payload) {
        memcpy(frame + sizeof(hdr), payload, payload_len);
    }
    return send_all_with_fd(fd, frame, sizeof(hdr) + payload_len, attach_fd);
}

static void release_ring_locked(void) {
    if (g_srv.ring_map && g_srv.ring_map != MAP_FAILED) {
        munmap(g_srv.ring_map, g_srv.ring_size);
    }
    g_srv.ring_map = NULL;
    g_srv.ring_size = 0;
    if (g_srv.ring_fd >= 0) {
        close(g_srv.ring_fd);
        g_srv.ring_fd = -1;
    }
}

static int alloc_ring_locked(uint32_t width, uint32_t height, uint32_t fps, uint32_t pixfmt) {
    release_ring_locked();
    if (width < 160 || width > 3840 || height < 120 || height > 2160) return -1;
    width &= ~1u;
    height &= ~1u;
    if (pixfmt != DL_CAM_FMT_NV12 && pixfmt != DL_CAM_FMT_I420) {
        pixfmt = DL_CAM_FMT_NV12;
    }
    if (fps == 0 || fps > 60) fps = 30;

    uint32_t slot_sz = dl_cam_align4k(dl_cam_yuv420_frame_bytes(width, height));
    size_t total_sz = DL_CAM_RING_DATA_OFF + (size_t)slot_sz * DL_CAM_RING_SLOTS;

    int fd = create_memfd("droidlinux-cam-ring");
    if (fd < 0) {
        LOGE("memfd_create failed: %s", strerror(errno));
        return -1;
    }
    if (ftruncate(fd, (off_t)total_sz) != 0) {
        LOGE("ftruncate(%zu) failed: %s", total_sz, strerror(errno));
        close(fd);
        return -1;
    }
    void *map = mmap(NULL, total_sz, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (map == MAP_FAILED) {
        LOGE("mmap(%zu) failed: %s", total_sz, strerror(errno));
        close(fd);
        return -1;
    }
    memset(map, 0, DL_CAM_RING_DATA_OFF);

    struct dl_cam_ring_header *rh = (struct dl_cam_ring_header *)map;
    rh->magic = DL_CAM_MAGIC;
    rh->version = DL_CAM_PROTO_VERSION;
    rh->width = width;
    rh->height = height;
    rh->pixel_format = pixfmt;
    rh->slot_count = DL_CAM_RING_SLOTS;
    rh->slot_size = slot_sz;
    rh->privacy_muted = g_srv.privacy_muted ? 1u : 0u;
    rh->write_seq = 0;
    rh->latest_slot = 0;

    g_srv.ring_fd = fd;
    g_srv.ring_map = map;
    g_srv.ring_size = total_sz;
    g_srv.width = width;
    g_srv.height = height;
    g_srv.fps = fps;
    g_srv.pixel_format = pixfmt;
    g_srv.slot_size = slot_sz;
    g_srv.write_seq = 0;
    return 0;
}

static void notify_java_start(uint32_t w, uint32_t h, uint32_t fps, uint32_t fmt) {
    if (!g_srv.jvm || !g_srv.bridge_cls || !g_srv.mid_on_start) return;
    JNIEnv *env = NULL;
    bool detach = false;
    if ((*g_srv.jvm)->GetEnv(g_srv.jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_srv.jvm)->AttachCurrentThread(g_srv.jvm, &env, NULL) != JNI_OK) return;
        detach = true;
    }
    (*env)->CallStaticVoidMethod(env, g_srv.bridge_cls, g_srv.mid_on_start,
                                 (jint)w, (jint)h, (jint)fps, (jint)fmt);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (detach) (*g_srv.jvm)->DetachCurrentThread(g_srv.jvm);
}

static void notify_java_stop(void) {
    if (!g_srv.jvm || !g_srv.bridge_cls || !g_srv.mid_on_stop) return;
    JNIEnv *env = NULL;
    bool detach = false;
    if ((*g_srv.jvm)->GetEnv(g_srv.jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_srv.jvm)->AttachCurrentThread(g_srv.jvm, &env, NULL) != JNI_OK) return;
        detach = true;
    }
    (*env)->CallStaticVoidMethod(env, g_srv.bridge_cls, g_srv.mid_on_stop);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    if (detach) (*g_srv.jvm)->DetachCurrentThread(g_srv.jvm);
}

static void handle_client_msg(int cfd) {
    struct dl_cam_msg_header hdr;
    if (recv_exact(cfd, &hdr, sizeof(hdr)) != 0 ||
        hdr.magic != DL_CAM_MAGIC ||
        hdr.version != DL_CAM_PROTO_VERSION ||
        hdr.payload_len > 256) {
        bool was_streaming = false;
        pthread_mutex_lock(&g_srv.lock);
        if (g_srv.client_fd == cfd) {
            close(cfd);
            g_srv.client_fd = -1;
            was_streaming = g_srv.streaming;
            g_srv.streaming = false;
        }
        pthread_mutex_unlock(&g_srv.lock);
        if (was_streaming) notify_java_stop();
        return;
    }

    uint8_t payload[256];
    if (hdr.payload_len > 0 && recv_exact(cfd, payload, hdr.payload_len) != 0) {
        return;
    }

    if (hdr.type == DL_CAM_CMD_HELLO) {
        struct dl_cam_hello_resp resp;
        memset(&resp, 0, sizeof(resp));
        pthread_mutex_lock(&g_srv.lock);
        snprintf(resp.name, sizeof(resp.name), "%s", g_srv.camera_name);
        resp.active_lens = g_srv.active_lens;
        pthread_mutex_unlock(&g_srv.lock);
        resp.supported_formats_mask = DL_CAM_FMT_MASK_NV12 | DL_CAM_FMT_MASK_I420;
        resp.profile_count = 3;
        resp.profiles[0] = (struct dl_cam_profile){ 640, 480, 30 };
        resp.profiles[1] = (struct dl_cam_profile){ 1280, 720, 30 };
        resp.profiles[2] = (struct dl_cam_profile){ 1920, 1080, 30 };
        send_msg(cfd, DL_CAM_RESP_HELLO, &resp, sizeof(resp), -1);
    } else if (hdr.type == DL_CAM_CMD_START_STREAM && hdr.payload_len == sizeof(struct dl_cam_start_req)) {
        struct dl_cam_start_req req;
        memcpy(&req, payload, sizeof(req));
        uint32_t w = req.width ? req.width : 1280u;
        uint32_t h = req.height ? req.height : 720u;
        uint32_t fps = req.fps ? req.fps : 30u;
        uint32_t fmt = req.pixel_format ? req.pixel_format : DL_CAM_FMT_NV12;

        pthread_mutex_lock(&g_srv.lock);
        int rc = alloc_ring_locked(w, h, fps, fmt);
        if (rc == 0) {
            g_srv.streaming = true;
            struct dl_cam_stream_started_resp resp = {
                .width = g_srv.width,
                .height = g_srv.height,
                .fps = g_srv.fps,
                .pixel_format = g_srv.pixel_format,
                .slot_count = DL_CAM_RING_SLOTS,
                .slot_size = g_srv.slot_size,
                .ring_total_size = (uint32_t)g_srv.ring_size,
                .reserved = 0,
            };
            int rfd = g_srv.ring_fd;
            w = g_srv.width;
            h = g_srv.height;
            fps = g_srv.fps;
            fmt = g_srv.pixel_format;
            pthread_mutex_unlock(&g_srv.lock);
            send_msg(cfd, DL_CAM_RESP_STREAM_STARTED, &resp, sizeof(resp), rfd);
            notify_java_start(w, h, fps, fmt);
        } else {
            pthread_mutex_unlock(&g_srv.lock);
            struct dl_cam_error_resp err = { .err_code = -ENOMEM };
            snprintf(err.message, sizeof(err.message), "Failed to allocate camera ring");
            send_msg(cfd, DL_CAM_RESP_ERROR, &err, sizeof(err), -1);
        }
    } else if (hdr.type == DL_CAM_CMD_STOP_STREAM) {
        bool was_streaming = false;
        pthread_mutex_lock(&g_srv.lock);
        was_streaming = g_srv.streaming;
        g_srv.streaming = false;
        pthread_mutex_unlock(&g_srv.lock);
        send_msg(cfd, DL_CAM_RESP_STOPPED, NULL, 0, -1);
        if (was_streaming) notify_java_stop();
    } else if (hdr.type == DL_CAM_CMD_PING) {
        send_msg(cfd, DL_CAM_RESP_PONG, NULL, 0, -1);
    }
}

static void *server_thread_fn(void *arg) {
    (void)arg;
    LOGI("Camera bridge socket thread started on %s", g_srv.sock_path);

    while (1) {
        pthread_mutex_lock(&g_srv.lock);
        bool run = g_srv.running;
        int lfd = g_srv.listen_fd;
        int cfd = g_srv.client_fd;
        int wfd = g_srv.wake_pipe[0];
        pthread_mutex_unlock(&g_srv.lock);
        if (!run || lfd < 0) break;

        struct pollfd pfds[3];
        nfds_t nfds = 0;
        pfds[nfds++] = (struct pollfd){ .fd = wfd, .events = POLLIN };
        pfds[nfds++] = (struct pollfd){ .fd = lfd, .events = POLLIN };
        if (cfd >= 0) {
            pfds[nfds++] = (struct pollfd){ .fd = cfd, .events = POLLIN };
        }

        int n = poll(pfds, nfds, 500);
        if (n <= 0) continue;

        if (pfds[0].revents & POLLIN) {
            char drain[16];
            ssize_t ignored = read(wfd, drain, sizeof(drain));
            (void)ignored;
            continue;
        }

        if (pfds[1].revents & POLLIN) {
            int nfd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
            if (nfd >= 0) {
                struct ucred cred;
                socklen_t clen = sizeof(cred);
                if (getsockopt(nfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) != 0 ||
                    cred.uid != getuid()) {
                    LOGW("Rejected camera socket peer uid=%u (expected %u)",
                         (unsigned)cred.uid, (unsigned)getuid());
                    close(nfd);
                } else {
                    bool stop_prev = false;
                    pthread_mutex_lock(&g_srv.lock);
                    if (g_srv.client_fd >= 0) {
                        close(g_srv.client_fd);
                        stop_prev = g_srv.streaming;
                        g_srv.streaming = false;
                    }
                    g_srv.client_fd = nfd;
                    pthread_mutex_unlock(&g_srv.lock);
                    if (stop_prev) notify_java_stop();
                }
            }
        }

        if (cfd >= 0 && nfds >= 3 && (pfds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
            handle_client_msg(cfd);
        }
    }

    LOGI("Camera bridge socket thread stopped");
    return NULL;
}

static inline void map_rotated_coord(int dx, int dy, int dst_w, int dst_h,
                                     int src_w, int src_h, int rot_deg,
                                     int *sx_out, int *sy_out) {
    /* Scale destination coords back to source space and apply clockwise rotation */
    int rx, ry, rw, rh;
    switch (rot_deg) {
        case 90:
            rw = dst_h; rh = dst_w;
            rx = dy; ry = dst_w - 1 - dx;
            break;
        case 180:
            rw = dst_w; rh = dst_h;
            rx = dst_w - 1 - dx; ry = dst_h - 1 - dy;
            break;
        case 270:
            rw = dst_h; rh = dst_w;
            rx = dst_h - 1 - dy; ry = dx;
            break;
        default:
            rw = dst_w; rh = dst_h;
            rx = dx; ry = dy;
            break;
    }
    int sx = (rw > 0) ? (int)((int64_t)rx * src_w / rw) : 0;
    int sy = (rh > 0) ? (int)((int64_t)ry * src_h / rh) : 0;
    if (sx < 0) sx = 0; else if (sx >= src_w) sx = src_w - 1;
    if (sy < 0) sy = 0; else if (sy >= src_h) sy = src_h - 1;
    *sx_out = sx;
    *sy_out = sy;
}

static void convert_yuv420_to_ring_slot(
    uint8_t *dst,
    uint32_t dst_w, uint32_t dst_h, uint32_t dst_fmt,
    const uint8_t *src_y, int y_row_stride, int y_pix_stride,
    const uint8_t *src_u, int u_row_stride, int u_pix_stride,
    const uint8_t *src_v, int v_row_stride, int v_pix_stride,
    int src_w, int src_h, int rot_deg, bool mirror_x
) {
    /* Fast path: exact dimensions, 0 deg, unmirrored, contiguous pixel strides */
    if (rot_deg == 0 && !mirror_x && (int)dst_w == src_w && (int)dst_h == src_h && y_pix_stride == 1) {
        for (uint32_t y = 0; y < dst_h; y++) {
            memcpy(dst + (size_t)y * dst_w, src_y + (size_t)y * y_row_stride, dst_w);
        }
        uint8_t *dst_uv = dst + (size_t)dst_w * dst_h;
        uint32_t cw = dst_w / 2u;
        uint32_t ch = dst_h / 2u;
        if (dst_fmt == DL_CAM_FMT_NV12) {
            for (uint32_t y = 0; y < ch; y++) {
                const uint8_t *ru = src_u + (size_t)y * u_row_stride;
                const uint8_t *rv = src_v + (size_t)y * v_row_stride;
                uint8_t *out = dst_uv + (size_t)y * dst_w;
                for (uint32_t x = 0; x < cw; x++) {
                    out[x * 2]     = ru[(size_t)x * u_pix_stride];
                    out[x * 2 + 1] = rv[(size_t)x * v_pix_stride];
                }
            }
        } else {
            uint8_t *dst_v = dst_uv + (size_t)cw * ch;
            for (uint32_t y = 0; y < ch; y++) {
                const uint8_t *ru = src_u + (size_t)y * u_row_stride;
                const uint8_t *rv = src_v + (size_t)y * v_row_stride;
                uint8_t *ou = dst_uv + (size_t)y * cw;
                uint8_t *ov = dst_v + (size_t)y * cw;
                for (uint32_t x = 0; x < cw; x++) {
                    ou[x] = ru[(size_t)x * u_pix_stride];
                    ov[x] = rv[(size_t)x * v_pix_stride];
                }
            }
        }
        return;
    }

    /* General path: rotation + optional front-lens mirror + nearest-neighbor scaling */
    for (uint32_t y = 0; y < dst_h; y++) {
        uint8_t *out_y = dst + (size_t)y * dst_w;
        for (uint32_t x = 0; x < dst_w; x++) {
            int dx = mirror_x ? (int)(dst_w - 1u - x) : (int)x;
            int sx, sy;
            map_rotated_coord(dx, (int)y, (int)dst_w, (int)dst_h, src_w, src_h, rot_deg, &sx, &sy);
            out_y[x] = src_y[(size_t)sy * y_row_stride + (size_t)sx * y_pix_stride];
        }
    }

    uint8_t *dst_uv = dst + (size_t)dst_w * dst_h;
    uint32_t cw = dst_w / 2u;
    uint32_t ch = dst_h / 2u;
    uint8_t *dst_v = dst_uv + (size_t)cw * ch;

    for (uint32_t cy = 0; cy < ch; cy++) {
        for (uint32_t cx = 0; cx < cw; cx++) {
            int dx = mirror_x ? (int)(dst_w - 2u - cx * 2u) : (int)(cx * 2u);
            int sx, sy;
            map_rotated_coord(dx, (int)(cy * 2u), (int)dst_w, (int)dst_h, src_w, src_h, rot_deg, &sx, &sy);
            int csx = sx / 2;
            int csy = sy / 2;
            uint8_t u = src_u[(size_t)csy * u_row_stride + (size_t)csx * u_pix_stride];
            uint8_t v = src_v[(size_t)csy * v_row_stride + (size_t)csx * v_pix_stride];
            if (dst_fmt == DL_CAM_FMT_NV12) {
                uint8_t *out = dst_uv + (size_t)cy * dst_w + (size_t)cx * 2u;
                out[0] = u;
                out[1] = v;
            } else {
                dst_uv[(size_t)cy * cw + cx] = u;
                dst_v[(size_t)cy * cw + cx] = v;
            }
        }
    }
}

static void publish_slot_locked(uint32_t slot, uint32_t bytes_used, int64_t ts_ns, bool muted) {
    struct dl_cam_ring_header *rh = (struct dl_cam_ring_header *)g_srv.ring_map;
    if (!rh) return;
    g_srv.write_seq++;
    rh->timestamps_ns[slot] = ts_ns;
    rh->bytes_used[slot] = bytes_used;
    rh->privacy_muted = muted ? 1u : 0u;
    rh->latest_slot = slot;
    __sync_synchronize();
    rh->write_seq = g_srv.write_seq;

    if (g_srv.client_fd >= 0 && g_srv.streaming) {
        struct dl_cam_frame_ready notif = {
            .slot_index = slot,
            .sequence = g_srv.write_seq,
            .bytes_used = bytes_used,
            .privacy_muted = muted ? 1u : 0u,
            .timestamp_ns = ts_ns,
        };
        send_msg(g_srv.client_fd, DL_CAM_RESP_FRAME_READY, &notif, sizeof(notif), -1);
    }
}

JNIEXPORT jint JNICALL
Java_org_droidlinux_app_camera_CameraBridgeNative_nativeStartServer(
    JNIEnv *env, jclass cls, jstring socketPath, jstring cameraName, jint activeLens
) {
    const char *path = (*env)->GetStringUTFChars(env, socketPath, NULL);
    const char *name = cameraName ? (*env)->GetStringUTFChars(env, cameraName, NULL) : NULL;
    if (!path) return -1;

    pthread_mutex_lock(&g_srv.lock);
    if (g_srv.running) {
        pthread_mutex_unlock(&g_srv.lock);
        (*env)->ReleaseStringUTFChars(env, socketPath, path);
        if (name) (*env)->ReleaseStringUTFChars(env, cameraName, name);
        return 0;
    }

    (*env)->GetJavaVM(env, &g_srv.jvm);
    if (!g_srv.bridge_cls) {
        g_srv.bridge_cls = (jclass)(*env)->NewGlobalRef(env, cls);
        g_srv.mid_on_start = (*env)->GetStaticMethodID(env, g_srv.bridge_cls,
                                                       "onStreamRequested", "(IIII)V");
        g_srv.mid_on_stop = (*env)->GetStaticMethodID(env, g_srv.bridge_cls,
                                                      "onStreamStopped", "()V");
    }

    snprintf(g_srv.sock_path, sizeof(g_srv.sock_path), "%s", path);
    if (name) snprintf(g_srv.camera_name, sizeof(g_srv.camera_name), "%s", name);
    g_srv.active_lens = (uint32_t)activeLens;

    unlink(g_srv.sock_path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        pthread_mutex_unlock(&g_srv.lock);
        (*env)->ReleaseStringUTFChars(env, socketPath, path);
        if (name) (*env)->ReleaseStringUTFChars(env, cameraName, name);
        return -1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", g_srv.sock_path);

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || listen(fd, 4) != 0) {
        LOGE("bind/listen(%s) failed: %s", g_srv.sock_path, strerror(errno));
        close(fd);
        pthread_mutex_unlock(&g_srv.lock);
        (*env)->ReleaseStringUTFChars(env, socketPath, path);
        if (name) (*env)->ReleaseStringUTFChars(env, cameraName, name);
        return -1;
    }
    chmod(g_srv.sock_path, 0660);

    if (pipe2(g_srv.wake_pipe, O_CLOEXEC | O_NONBLOCK) != 0) {
        close(fd);
        pthread_mutex_unlock(&g_srv.lock);
        (*env)->ReleaseStringUTFChars(env, socketPath, path);
        if (name) (*env)->ReleaseStringUTFChars(env, cameraName, name);
        return -1;
    }

    g_srv.listen_fd = fd;
    g_srv.running = true;
    pthread_create(&g_srv.thread, NULL, server_thread_fn, NULL);
    pthread_mutex_unlock(&g_srv.lock);

    (*env)->ReleaseStringUTFChars(env, socketPath, path);
    if (name) (*env)->ReleaseStringUTFChars(env, cameraName, name);
    return 0;
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_camera_CameraBridgeNative_nativeStopServer(JNIEnv *env, jclass cls) {
    pthread_t th;
    bool was_running;

    pthread_mutex_lock(&g_srv.lock);
    was_running = g_srv.running;
    g_srv.running = false;
    g_srv.streaming = false;
    if (g_srv.wake_pipe[1] >= 0) {
        char b = 1;
        ssize_t ignored = write(g_srv.wake_pipe[1], &b, 1);
        (void)ignored;
    }
    th = g_srv.thread;
    pthread_mutex_unlock(&g_srv.lock);

    if (was_running) {
        pthread_join(th, NULL);
    }

    pthread_mutex_lock(&g_srv.lock);
    if (g_srv.client_fd >= 0) { close(g_srv.client_fd); g_srv.client_fd = -1; }
    if (g_srv.listen_fd >= 0) { close(g_srv.listen_fd); g_srv.listen_fd = -1; }
    if (g_srv.wake_pipe[0] >= 0) { close(g_srv.wake_pipe[0]); g_srv.wake_pipe[0] = -1; }
    if (g_srv.wake_pipe[1] >= 0) { close(g_srv.wake_pipe[1]); g_srv.wake_pipe[1] = -1; }
    if (g_srv.sock_path[0]) unlink(g_srv.sock_path);
    release_ring_locked();
    pthread_mutex_unlock(&g_srv.lock);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_camera_CameraBridgeNative_nativeUpdateMetadata(
    JNIEnv *env, jclass cls, jstring cameraName, jint activeLens, jboolean privacyMuted
) {
    const char *name = cameraName ? (*env)->GetStringUTFChars(env, cameraName, NULL) : NULL;
    pthread_mutex_lock(&g_srv.lock);
    if (name) snprintf(g_srv.camera_name, sizeof(g_srv.camera_name), "%s", name);
    g_srv.active_lens = (uint32_t)activeLens;
    g_srv.privacy_muted = (privacyMuted == JNI_TRUE);
    if (g_srv.ring_map) {
        ((struct dl_cam_ring_header *)g_srv.ring_map)->privacy_muted = g_srv.privacy_muted ? 1u : 0u;
    }
    pthread_mutex_unlock(&g_srv.lock);
    if (name) (*env)->ReleaseStringUTFChars(env, cameraName, name);
}

JNIEXPORT jboolean JNICALL
Java_org_droidlinux_app_camera_CameraBridgeNative_nativeIsClientStreaming(JNIEnv *env, jclass cls) {
    pthread_mutex_lock(&g_srv.lock);
    bool s = g_srv.running && g_srv.streaming && g_srv.ring_map != NULL;
    pthread_mutex_unlock(&g_srv.lock);
    return s ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_droidlinux_app_camera_CameraBridgeNative_nativeWriteYuvFrame(
    JNIEnv *env, jclass cls,
    jobject yBuf, jint yRowStride, jint yPixStride,
    jobject uBuf, jint uRowStride, jint uPixStride,
    jobject vBuf, jint vRowStride, jint vPixStride,
    jint srcW, jint srcH, jint rotDeg, jboolean mirrorX, jlong timestampNs
) {
    const uint8_t *sy = (const uint8_t *)(*env)->GetDirectBufferAddress(env, yBuf);
    const uint8_t *su = (const uint8_t *)(*env)->GetDirectBufferAddress(env, uBuf);
    const uint8_t *sv = (const uint8_t *)(*env)->GetDirectBufferAddress(env, vBuf);
    if (!sy || !su || !sv) return JNI_FALSE;

    pthread_mutex_lock(&g_srv.lock);
    if (!g_srv.streaming || !g_srv.ring_map) {
        pthread_mutex_unlock(&g_srv.lock);
        return JNI_FALSE;
    }
    uint32_t slot = (g_srv.write_seq) % DL_CAM_RING_SLOTS;
    uint8_t *dst = (uint8_t *)g_srv.ring_map + DL_CAM_RING_DATA_OFF + (size_t)slot * g_srv.slot_size;
    uint32_t bytes_used = dl_cam_yuv420_frame_bytes(g_srv.width, g_srv.height);

    if (g_srv.privacy_muted) {
        size_t y_bytes = (size_t)g_srv.width * g_srv.height;
        memset(dst, 16, y_bytes);
        memset(dst + y_bytes, 128, y_bytes / 2u);
        publish_slot_locked(slot, bytes_used, (int64_t)timestampNs, true);
    } else {
        convert_yuv420_to_ring_slot(
            dst, g_srv.width, g_srv.height, g_srv.pixel_format,
            sy, yRowStride, yPixStride,
            su, uRowStride, uPixStride,
            sv, vRowStride, vPixStride,
            srcW, srcH, rotDeg, mirrorX == JNI_TRUE
        );
        publish_slot_locked(slot, bytes_used, (int64_t)timestampNs, false);
    }
    pthread_mutex_unlock(&g_srv.lock);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_org_droidlinux_app_camera_CameraBridgeNative_nativeWriteBlackFrame(
    JNIEnv *env, jclass cls, jlong timestampNs
) {
    pthread_mutex_lock(&g_srv.lock);
    if (!g_srv.streaming || !g_srv.ring_map) {
        pthread_mutex_unlock(&g_srv.lock);
        return JNI_FALSE;
    }
    uint32_t slot = (g_srv.write_seq) % DL_CAM_RING_SLOTS;
    uint8_t *dst = (uint8_t *)g_srv.ring_map + DL_CAM_RING_DATA_OFF + (size_t)slot * g_srv.slot_size;
    size_t y_bytes = (size_t)g_srv.width * g_srv.height;
    uint32_t bytes_used = dl_cam_yuv420_frame_bytes(g_srv.width, g_srv.height);
    memset(dst, 16, y_bytes);
    memset(dst + y_bytes, 128, y_bytes / 2u);
    publish_slot_locked(slot, bytes_used, (int64_t)timestampNs, true);
    pthread_mutex_unlock(&g_srv.lock);
    return JNI_TRUE;
}
