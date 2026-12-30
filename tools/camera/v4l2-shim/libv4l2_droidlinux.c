/*
 * DroidLinux - Userspace V4L2 LD_PRELOAD Shim (libv4l2_droidlinux.so).
 * Intercepts /dev/video0 open/ioctl/mmap/poll/close for legacy Linux V4L2 tools
 * (ffmpeg, mpv, v4l2-ctl, cheese) on unrooted Android without kernel v4l2loopback.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "../../../app/src/main/cpp/camera/cam_proto.h"

#define MAX_V4L2_FDS 16

struct v4l2_buf_slot {
    bool queued;
    uint32_t bytes_used;
    uint32_t sequence;
    int64_t timestamp_ns;
};

struct v4l2_virt_dev {
    int fd;
    int ring_fd;
    void *ring_map;
    size_t ring_size;
    uint32_t width;
    uint32_t height;
    uint32_t fps;
    uint32_t pixel_format;
    uint32_t slot_count;
    uint32_t slot_size;
    bool streaming;
    uint32_t req_count;
    struct v4l2_buf_slot slots[DL_CAM_RING_SLOTS];
    uint32_t last_seq;
};

static pthread_mutex_t g_v4l2_lock = PTHREAD_MUTEX_INITIALIZER;
static struct v4l2_virt_dev g_devs[MAX_V4L2_FDS];
static bool g_devs_init = false;

#ifdef __ANDROID__
typedef int dl_ioctl_req_t;
#else
typedef unsigned long dl_ioctl_req_t;
#endif

static int (*real_open)(const char *, int, ...) = NULL;
static int (*real_open64)(const char *, int, ...) = NULL;
static int (*real_openat)(int, const char *, int, ...) = NULL;
static int (*real_close)(int) = NULL;
static int (*real_ioctl)(int, dl_ioctl_req_t, ...) = NULL;
static void *(*real_mmap)(void *, size_t, int, int, int, off_t) = NULL;
static int (*real_munmap)(void *, size_t) = NULL;

static void init_syms(void) {
    if (!real_open) real_open = dlsym(RTLD_NEXT, "open");
    if (!real_open64) real_open64 = dlsym(RTLD_NEXT, "open64");
    if (!real_openat) real_openat = dlsym(RTLD_NEXT, "openat");
    if (!real_close) real_close = dlsym(RTLD_NEXT, "close");
    if (!real_ioctl) real_ioctl = dlsym(RTLD_NEXT, "ioctl");
    if (!real_mmap) real_mmap = dlsym(RTLD_NEXT, "mmap");
    if (!real_munmap) real_munmap = dlsym(RTLD_NEXT, "munmap");
    if (!g_devs_init) {
        for (int i = 0; i < MAX_V4L2_FDS; i++) {
            g_devs[i].fd = -1;
            g_devs[i].ring_fd = -1;
        }
        g_devs_init = true;
    }
}

static bool is_virtual_video_path(const char *path) {
    if (!path) return false;
    const char *env_dev = getenv("DROIDLINUX_V4L2_DEV");
    const char *target = (env_dev && env_dev[0]) ? env_dev : "/dev/video0";
    return strcmp(path, target) == 0;
}

static struct v4l2_virt_dev *find_dev_locked(int fd) {
    if (fd < 0) return NULL;
    for (int i = 0; i < MAX_V4L2_FDS; i++) {
        if (g_devs[i].fd == fd) return &g_devs[i];
    }
    return NULL;
}

static int cam_send_cmd(int fd, uint32_t type, const void *payload, uint32_t len) {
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
    return (send(fd, buf, sizeof(hdr) + len, MSG_NOSIGNAL) == (ssize_t)(sizeof(hdr) + len)) ? 0 : -1;
}

static int cam_recv_msg(int fd, struct dl_cam_msg_header *hdr, void *payload,
                        size_t max_payload, int *out_fd) {
    if (out_fd) *out_fd = -1;
    struct iovec iov = { .iov_base = hdr, .iov_len = sizeof(*hdr) };
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t n = recvmsg(fd, &msg, 0);
    if (n != (ssize_t)sizeof(*hdr)) return -1;
    if (hdr->magic != DL_CAM_MAGIC || hdr->version != DL_CAM_PROTO_VERSION ||
        hdr->payload_len > max_payload) {
        return -1;
    }
    if (out_fd) {
        for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
            if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
                memcpy(out_fd, CMSG_DATA(c), sizeof(int));
                break;
            }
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

static int open_virtual_camera(int flags) {
    const char *sock_path = getenv("DROIDLINUX_CAM_SOCK");
    if (!sock_path || !sock_path[0]) sock_path = "/run/droidlinux/camera/cam.sock";

    int sflags = SOCK_STREAM;
    if (flags & O_CLOEXEC) sflags |= SOCK_CLOEXEC;
    int sfd = socket(AF_UNIX, sflags, 0);
    if (sfd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", sock_path);
    if (connect(sfd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        int saved = errno;
        real_close(sfd);
        errno = saved;
        return -1;
    }

    pthread_mutex_lock(&g_v4l2_lock);
    struct v4l2_virt_dev *dev = NULL;
    for (int i = 0; i < MAX_V4L2_FDS; i++) {
        if (g_devs[i].fd < 0) {
            dev = &g_devs[i];
            break;
        }
    }
    if (!dev) {
        pthread_mutex_unlock(&g_v4l2_lock);
        real_close(sfd);
        errno = EMFILE;
        return -1;
    }

    memset(dev, 0, sizeof(*dev));
    dev->fd = sfd;
    dev->ring_fd = -1;
    dev->width = 1280;
    dev->height = 720;
    dev->fps = 30;
    dev->pixel_format = DL_CAM_FMT_NV12;
    dev->slot_count = DL_CAM_RING_SLOTS;
    dev->slot_size = dl_cam_align4k(dl_cam_yuv420_frame_bytes(dev->width, dev->height));
    pthread_mutex_unlock(&g_v4l2_lock);
    return sfd;
}

int open(const char *pathname, int flags, ...) {
    init_syms();
    if (is_virtual_video_path(pathname)) {
        return open_virtual_camera(flags);
    }
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    return real_open(pathname, flags, mode);
}

int open64(const char *pathname, int flags, ...) {
    init_syms();
    if (is_virtual_video_path(pathname)) {
        return open_virtual_camera(flags);
    }
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    return (real_open64 ? real_open64 : real_open)(pathname, flags, mode);
}

int openat(int dirfd, const char *pathname, int flags, ...) {
    init_syms();
    if (is_virtual_video_path(pathname)) {
        return open_virtual_camera(flags);
    }
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    return real_openat(dirfd, pathname, flags, mode);
}

int close(int fd) {
    init_syms();
    pthread_mutex_lock(&g_v4l2_lock);
    struct v4l2_virt_dev *dev = find_dev_locked(fd);
    if (dev) {
        if (dev->streaming) {
            cam_send_cmd(dev->fd, DL_CAM_CMD_STOP_STREAM, NULL, 0);
        }
        if (dev->ring_map && dev->ring_map != MAP_FAILED) {
            real_munmap(dev->ring_map, dev->ring_size);
        }
        if (dev->ring_fd >= 0) {
            real_close(dev->ring_fd);
        }
        dev->fd = -1;
        dev->ring_fd = -1;
        dev->ring_map = NULL;
    }
    pthread_mutex_unlock(&g_v4l2_lock);
    return real_close(fd);
}

static void fill_v4l2_pix_format(const struct v4l2_virt_dev *dev, struct v4l2_pix_format *pix) {
    memset(pix, 0, sizeof(*pix));
    pix->width = dev->width;
    pix->height = dev->height;
    pix->pixelformat = (dev->pixel_format == DL_CAM_FMT_I420)
                           ? V4L2_PIX_FMT_YUV420
                           : V4L2_PIX_FMT_NV12;
    pix->field = V4L2_FIELD_NONE;
    pix->bytesperline = dev->width;
    pix->sizeimage = dl_cam_yuv420_frame_bytes(dev->width, dev->height);
    pix->colorspace = V4L2_COLORSPACE_SRGB;
}

static int ensure_stream_started_locked(struct v4l2_virt_dev *dev) {
    if (dev->streaming && dev->ring_fd >= 0) return 0;
    struct dl_cam_start_req req = {
        .width = dev->width,
        .height = dev->height,
        .fps = dev->fps,
        .pixel_format = dev->pixel_format,
    };
    if (cam_send_cmd(dev->fd, DL_CAM_CMD_START_STREAM, &req, sizeof(req)) != 0) {
        errno = EIO;
        return -1;
    }
    struct dl_cam_msg_header hdr;
    struct dl_cam_stream_started_resp resp;
    int rfd = -1;
    if (cam_recv_msg(dev->fd, &hdr, &resp, sizeof(resp), &rfd) != 0 ||
        hdr.type != DL_CAM_RESP_STREAM_STARTED || rfd < 0) {
        if (rfd >= 0) real_close(rfd);
        errno = EIO;
        return -1;
    }
    if (dev->ring_fd >= 0) real_close(dev->ring_fd);
    dev->ring_fd = rfd;
    dev->width = resp.width;
    dev->height = resp.height;
    dev->fps = resp.fps;
    dev->pixel_format = resp.pixel_format;
    dev->slot_count = resp.slot_count;
    dev->slot_size = resp.slot_size;
    dev->ring_size = resp.ring_total_size;
    dev->streaming = true;
    return 0;
}

static int handle_v4l2_ioctl(struct v4l2_virt_dev *dev, unsigned long request, void *arg) {
    switch (request) {
        case VIDIOC_QUERYCAP: {
            struct v4l2_capability *cap = (struct v4l2_capability *)arg;
            memset(cap, 0, sizeof(*cap));
            snprintf((char *)cap->driver, sizeof(cap->driver), "droidlinux_v4l2");
            snprintf((char *)cap->card, sizeof(cap->card), "DroidLinux Camera");
            snprintf((char *)cap->bus_info, sizeof(cap->bus_info), "platform:droidlinux-cam");
            cap->version = 0x00010000;
            cap->device_caps = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING;
            cap->capabilities = cap->device_caps | V4L2_CAP_DEVICE_CAPS;
            return 0;
        }
        case VIDIOC_ENUM_FMT: {
            struct v4l2_fmtdesc *fmt = (struct v4l2_fmtdesc *)arg;
            if (fmt->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || fmt->index > 1) {
                errno = EINVAL;
                return -1;
            }
            if (fmt->index == 0) {
                fmt->pixelformat = V4L2_PIX_FMT_NV12;
                snprintf((char *)fmt->description, sizeof(fmt->description), "Y/UV 4:2:0 (NV12)");
            } else {
                fmt->pixelformat = V4L2_PIX_FMT_YUV420;
                snprintf((char *)fmt->description, sizeof(fmt->description), "Planar YUV 4:2:0 (I420)");
            }
            return 0;
        }
        case VIDIOC_ENUM_FRAMESIZES: {
            static const uint32_t widths[3]  = { 640, 1280, 1920 };
            static const uint32_t heights[3] = { 480, 720,  1080 };
            struct v4l2_frmsizeenum *fs = (struct v4l2_frmsizeenum *)arg;
            if (fs->index >= 3) { errno = EINVAL; return -1; }
            fs->type = V4L2_FRMSIZE_TYPE_DISCRETE;
            fs->discrete.width = widths[fs->index];
            fs->discrete.height = heights[fs->index];
            return 0;
        }
        case VIDIOC_ENUM_FRAMEINTERVALS: {
            struct v4l2_frmivalenum *fi = (struct v4l2_frmivalenum *)arg;
            if (fi->index > 0) { errno = EINVAL; return -1; }
            fi->type = V4L2_FRMIVAL_TYPE_DISCRETE;
            fi->discrete.numerator = 1;
            fi->discrete.denominator = 30;
            return 0;
        }
        case VIDIOC_G_FMT: {
            struct v4l2_format *f = (struct v4l2_format *)arg;
            if (f->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) { errno = EINVAL; return -1; }
            fill_v4l2_pix_format(dev, &f->fmt.pix);
            return 0;
        }
        case VIDIOC_TRY_FMT:
        case VIDIOC_S_FMT: {
            struct v4l2_format *f = (struct v4l2_format *)arg;
            if (f->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) { errno = EINVAL; return -1; }
            uint32_t w = f->fmt.pix.width ? (f->fmt.pix.width & ~1u) : 1280u;
            uint32_t h = f->fmt.pix.height ? (f->fmt.pix.height & ~1u) : 720u;
            if (w < 160) w = 160; else if (w > 1920) w = 1920;
            if (h < 120) h = 120; else if (h > 1080) h = 1080;
            uint32_t pf = (f->fmt.pix.pixelformat == V4L2_PIX_FMT_YUV420)
                              ? DL_CAM_FMT_I420
                              : DL_CAM_FMT_NV12;
            if (request == VIDIOC_S_FMT) {
                dev->width = w;
                dev->height = h;
                dev->pixel_format = pf;
                dev->slot_size = dl_cam_align4k(dl_cam_yuv420_frame_bytes(w, h));
            }
            struct v4l2_virt_dev tmp = *dev;
            tmp.width = w; tmp.height = h; tmp.pixel_format = pf;
            fill_v4l2_pix_format(&tmp, &f->fmt.pix);
            return 0;
        }
        case VIDIOC_REQBUFS: {
            struct v4l2_requestbuffers *rb = (struct v4l2_requestbuffers *)arg;
            if (rb->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || rb->memory != V4L2_MEMORY_MMAP) {
                errno = EINVAL;
                return -1;
            }
            if (rb->count == 0) {
                dev->req_count = 0;
                return 0;
            }
            if (rb->count > DL_CAM_RING_SLOTS) rb->count = DL_CAM_RING_SLOTS;
            dev->req_count = rb->count;
            /* Pre-start stream to obtain memfd so subsequent mmap(QUERYBUF.m.offset) works */
            if (ensure_stream_started_locked(dev) != 0) return -1;
            return 0;
        }
        case VIDIOC_QUERYBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (b->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || b->index >= dev->req_count) {
                errno = EINVAL;
                return -1;
            }
            b->memory = V4L2_MEMORY_MMAP;
            b->length = dev->slot_size;
            b->m.offset = DL_CAM_RING_DATA_OFF + b->index * dev->slot_size;
            b->flags = dev->slots[b->index].queued ? V4L2_BUF_FLAG_QUEUED : 0;
            return 0;
        }
        case VIDIOC_QBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (b->index >= DL_CAM_RING_SLOTS) { errno = EINVAL; return -1; }
            dev->slots[b->index].queued = true;
            b->flags = V4L2_BUF_FLAG_QUEUED;
            return 0;
        }
        case VIDIOC_DQBUF: {
            struct v4l2_buffer *b = (struct v4l2_buffer *)arg;
            if (!dev->streaming) { errno = EINVAL; return -1; }
            struct dl_cam_msg_header hdr;
            uint8_t payload[128];
            int rfd = -1;
            while (1) {
                if (cam_recv_msg(dev->fd, &hdr, payload, sizeof(payload), &rfd) != 0) {
                    if (rfd >= 0) real_close(rfd);
                    errno = EIO;
                    return -1;
                }
                if (rfd >= 0) real_close(rfd);
                if (hdr.type == DL_CAM_RESP_FRAME_READY &&
                    hdr.payload_len == sizeof(struct dl_cam_frame_ready)) {
                    struct dl_cam_frame_ready fr;
                    memcpy(&fr, payload, sizeof(fr));
                    uint32_t idx = fr.slot_index % (dev->req_count ? dev->req_count : 1u);
                    dev->slots[idx].queued = false;
                    dev->slots[idx].bytes_used = fr.bytes_used;
                    dev->slots[idx].sequence = fr.sequence;
                    dev->slots[idx].timestamp_ns = fr.timestamp_ns;
                    b->index = idx;
                    b->bytesused = fr.bytes_used;
                    b->sequence = fr.sequence;
                    b->field = V4L2_FIELD_NONE;
                    b->timestamp.tv_sec = fr.timestamp_ns / 1000000000LL;
                    b->timestamp.tv_usec = (fr.timestamp_ns % 1000000000LL) / 1000LL;
                    b->flags = V4L2_BUF_FLAG_DONE;
                    return 0;
                }
            }
        }
        case VIDIOC_STREAMON:
            return ensure_stream_started_locked(dev);
        case VIDIOC_STREAMOFF:
            if (dev->streaming) {
                cam_send_cmd(dev->fd, DL_CAM_CMD_STOP_STREAM, NULL, 0);
                dev->streaming = false;
            }
            return 0;
        default:
            errno = ENOTTY;
            return -1;
    }
}

int ioctl(int fd, dl_ioctl_req_t request, ...) {
    init_syms();
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);

    pthread_mutex_lock(&g_v4l2_lock);
    struct v4l2_virt_dev *dev = find_dev_locked(fd);
    if (dev) {
        int rc = handle_v4l2_ioctl(dev, (unsigned long)(uint32_t)request, arg);
        pthread_mutex_unlock(&g_v4l2_lock);
        return rc;
    }
    pthread_mutex_unlock(&g_v4l2_lock);
    return real_ioctl(fd, request, arg);
}

void *mmap(void *addr, size_t length, int prot, int flags, int fd, off_t offset) {
    init_syms();
    pthread_mutex_lock(&g_v4l2_lock);
    struct v4l2_virt_dev *dev = find_dev_locked(fd);
    int rfd = (dev && dev->ring_fd >= 0) ? dev->ring_fd : -1;
    pthread_mutex_unlock(&g_v4l2_lock);
    if (rfd >= 0) {
        return real_mmap(addr, length, prot & ~PROT_WRITE, flags, rfd, offset);
    }
    return real_mmap(addr, length, prot, flags, fd, offset);
}
