/*
 * DroidLinux - Streamlined in-process C Wayland compositor (libdroidlinuxwayland.so).
 *
 * Adapted and streamlined from DroidDeck (https://gitlab.com/droiddeck/DroidDeck, GPL-3.0),
 * stripping VR/XR/Cardboard/framegen/HDR-game complexity while retaining:
 *   - Vulkan presentation to Android SurfaceView (Mali system driver or override)
 *   - AHardwareBuffer / dma-buf import with linear mapped-copy & wl_shm fallback
 *   - Choreographer vsync + dynamic output resize (Android 17 adaptive windowing)
 *   - wlr-data-control bidirectional Android <-> Linux clipboard sync
 *   - text-input-unstable-v3 Android IME bridge + keyboard/pointer/touch/stylus routing
 *
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include "compositor.h"
#include "vk_present.h"

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include <wayland-server.h>
#include "xdg-shell-server-protocol.h"
#include "linux-dmabuf-v1-server-protocol.h"
#include "wayland-android-server-protocol.h"
#include "viewporter-server-protocol.h"
#include "presentation-time-server-protocol.h"
#include "relative-pointer-unstable-v1-server-protocol.h"
#include "pointer-constraints-unstable-v1-server-protocol.h"
#include "wlr-data-control-unstable-v1-server-protocol.h"
#include "text-input-unstable-v3-server-protocol.h"
#include "xdg-toplevel-icon-v1-server-protocol.h"
#include "single-pixel-buffer-v1-server-protocol.h"

#define TAG "DroidLinuxWayland"
#define DRM_FORMAT_ARGB8888 0x34325241u
#define DRM_FORMAT_XRGB8888 0x34325258u
#define DRM_FORMAT_ABGR8888 0x34324241u
#define DRM_FORMAT_XBGR8888 0x34324258u
#define MAX_EVENTS 512

static const char *DEFAULT_XKB_KEYMAP =
    "xkb_keymap {\n"
    "  xkb_keycodes  { include \"evdev+aliases(qwerty)\" };\n"
    "  xkb_types     { include \"complete\" };\n"
    "  xkb_compat    { include \"complete\" };\n"
    "  xkb_symbols   { include \"pc+us+inet(evdev)\" };\n"
    "  xkb_geometry  { include \"pc(pc105)\" };\n"
    "};\n";

enum dl_evt_kind {
    EVT_RESIZE,
    EVT_KEY,
    EVT_POINTER,
    EVT_SCROLL,
    EVT_TOUCH,
    EVT_PEN,
    EVT_VSYNC,
    EVT_CLIPBOARD,
    EVT_COMMIT_TEXT,
    EVT_DELETE_TEXT,
    EVT_STOP,
};

struct dl_evt {
    enum dl_evt_kind kind;
    int a, b, c;
    double dx, dy;
    float pressure;
    uint32_t u1, u2;
    int64_t ts;
    uint8_t *bytes;
    size_t len;
};

#define DL_BUF_MAGIC_DMABUF 0x444D4142u
#define DL_BUF_MAGIC_SINGLE 0x53504958u

struct dl_dmabuf_buffer {
    uint32_t magic;
    struct wl_resource *resource;
    int fd;
    int width, height, stride;
    uint32_t offset;
    uint32_t format;
};

struct dl_dmabuf_params {
    int fd;
    int width, height, stride;
    uint32_t offset;
    uint32_t format;
};

struct dl_single_pixel_buffer {
    uint32_t magic;
    struct wl_resource *resource;
    uint32_t rgba;
};

struct dl_surface {
    struct wl_resource *resource;
    struct wl_resource *pending_buffer;
    struct wl_resource *frame_cb;
    struct wl_resource *presentation_cb;
    struct wl_list link;
};

struct dl_xdg_toplevel {
    struct wl_resource *resource;
    struct wl_resource *xdg_surface;
    struct dl_surface *surface;
    struct wl_list link;
};

struct dl_res_node {
    struct wl_resource *resource;
    struct wl_list link;
};

struct dl_comp {
    struct wl_display *display;
    struct wl_event_loop *loop;
    struct dl_vk_presenter *presenter;
    dl_compositor_callbacks_t cb;

    pthread_t thread;
    atomic_bool running;
    int wake_fd;
    pthread_mutex_t queue_lock;
    struct dl_evt queue[MAX_EVENTS];
    int q_head, q_tail;

    int output_w, output_h, output_scale;
    int64_t last_vsync_ns;
    int64_t timeline_period_ns;
    bool first_frame_sent;

    char runtime_dir[512];
    char driver_path[512];
    char fault_msg[256];
    char *keymap_str;

    uint8_t *clipboard_utf8;
    size_t clipboard_len;

    struct wl_list outputs;
    struct wl_list keyboards;
    struct wl_list pointers;
    struct wl_list rel_pointers;
    struct wl_list touches;
    struct wl_list text_inputs;
    struct wl_list data_devices;
    struct wl_list surfaces;
    struct wl_list toplevels;
    struct dl_surface *focused_surface;
};

static struct dl_comp g_comp;
static pthread_mutex_t g_life_lock = PTHREAD_MUTEX_INITIALIZER;

static uint32_t now_msec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)(ts.tv_sec * 1000ULL + ts.tv_nsec / 1000000ULL);
}

static void enqueue_evt(const struct dl_evt *e) {
    pthread_mutex_lock(&g_comp.queue_lock);
    int next = (g_comp.q_tail + 1) % MAX_EVENTS;
    if (next != g_comp.q_head) {
        g_comp.queue[g_comp.q_tail] = *e;
        g_comp.q_tail = next;
    } else if (e->bytes) {
        free(e->bytes);
    }
    pthread_mutex_unlock(&g_comp.queue_lock);
    if (g_comp.wake_fd >= 0) {
        uint64_t one = 1;
        ssize_t ignored = write(g_comp.wake_fd, &one, sizeof(one));
        (void)ignored;
    }
}

static void res_node_destroy(struct wl_resource *res) {
    struct dl_res_node *n = wl_resource_get_user_data(res);
    if (n) {
        wl_list_remove(&n->link);
        free(n);
    }
}

static struct dl_res_node *add_res_node(struct wl_list *list, struct wl_resource *res) {
    struct dl_res_node *n = calloc(1, sizeof(*n));
    if (!n) return NULL;
    n->resource = res;
    wl_list_insert(list, &n->link);
    wl_resource_set_user_data(res, n);
    return n;
}

/* ---- wl_buffer helpers (dmabuf & single-pixel) ---- */

static void buffer_destroy_req(struct wl_client *client, struct wl_resource *resource) {
    wl_resource_destroy(resource);
}
static const struct wl_buffer_interface g_buffer_impl = { .destroy = buffer_destroy_req };

static void dmabuf_buffer_destroy(struct wl_resource *res) {
    struct dl_dmabuf_buffer *b = wl_resource_get_user_data(res);
    if (b) {
        if (b->fd >= 0) close(b->fd);
        free(b);
    }
}

static void single_pixel_buffer_destroy(struct wl_resource *res) {
    free(wl_resource_get_user_data(res));
}

/* ---- wl_surface & presentation ---- */

static void surface_present(struct dl_surface *s) {
    if (!s || !s->pending_buffer || !g_comp.presenter) return;
    struct wl_resource *buf = s->pending_buffer;
    int presented = -1;

    struct wl_shm_buffer *shm = wl_shm_buffer_get(buf);
    if (shm) {
        wl_shm_buffer_begin_access(shm);
        int w = wl_shm_buffer_get_width(shm);
        int h = wl_shm_buffer_get_height(shm);
        int stride = wl_shm_buffer_get_stride(shm);
        uint32_t fmt = wl_shm_buffer_get_format(shm);
        const void *data = wl_shm_buffer_get_data(shm);
        bool bgra = (fmt == WL_SHM_FORMAT_ARGB8888 || fmt == WL_SHM_FORMAT_XRGB8888);
        presented = dl_vk_presenter_present_pixels(g_comp.presenter, data, w, h, stride, bgra);
        wl_shm_buffer_end_access(shm);
    } else if (wl_resource_instance_of(buf, &wl_buffer_interface, &g_buffer_impl)) {
        void *ud = wl_resource_get_user_data(buf);
        uint32_t magic = ud ? *(uint32_t *)ud : 0u;
        if (magic == DL_BUF_MAGIC_DMABUF) {
            struct dl_dmabuf_buffer *db = (struct dl_dmabuf_buffer *)ud;
            presented = dl_vk_presenter_present_dmabuf(g_comp.presenter, db->fd,
                                                       db->width, db->height, db->stride,
                                                       db->offset, db->format);
        } else if (magic == DL_BUF_MAGIC_SINGLE) {
            struct dl_single_pixel_buffer *sp = (struct dl_single_pixel_buffer *)ud;
            presented = dl_vk_presenter_present_pixels(g_comp.presenter, &sp->rgba, 1, 1, 4, false);
        }
    }

    wl_buffer_send_release(buf);
    s->pending_buffer = NULL;

    if (presented == 0 && !g_comp.first_frame_sent) {
        g_comp.first_frame_sent = true;
        if (g_comp.cb.on_first_frame) g_comp.cb.on_first_frame();
    }
}

static void surface_destroy_req(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void surface_attach(struct wl_client *c, struct wl_resource *r, struct wl_resource *buf, int32_t x, int32_t y) {
    struct dl_surface *s = wl_resource_get_user_data(r);
    if (s) s->pending_buffer = buf;
}
static void surface_damage(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {}
static void surface_frame(struct wl_client *c, struct wl_resource *r, uint32_t cb_id) {
    struct dl_surface *s = wl_resource_get_user_data(r);
    struct wl_resource *cb = wl_resource_create(c, &wl_callback_interface, 1, cb_id);
    if (s) {
        if (s->frame_cb) {
            wl_callback_send_done(s->frame_cb, now_msec());
            wl_resource_destroy(s->frame_cb);
        }
        s->frame_cb = cb;
    }
}
static void surface_set_opaque_region(struct wl_client *c, struct wl_resource *r, struct wl_resource *reg) {}
static void surface_set_input_region(struct wl_client *c, struct wl_resource *r, struct wl_resource *reg) {}
static void surface_commit(struct wl_client *c, struct wl_resource *r) {
    struct dl_surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    if (!g_comp.focused_surface) g_comp.focused_surface = s;
    surface_present(s);
}
static void surface_set_buffer_transform(struct wl_client *c, struct wl_resource *r, int32_t t) {}
static void surface_set_buffer_scale(struct wl_client *c, struct wl_resource *r, int32_t scale) {}
static void surface_damage_buffer(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {}
static void surface_offset(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {}

static const struct wl_surface_interface g_surface_impl = {
    .destroy = surface_destroy_req,
    .attach = surface_attach,
    .damage = surface_damage,
    .frame = surface_frame,
    .set_opaque_region = surface_set_opaque_region,
    .set_input_region = surface_set_input_region,
    .commit = surface_commit,
    .set_buffer_transform = surface_set_buffer_transform,
    .set_buffer_scale = surface_set_buffer_scale,
    .damage_buffer = surface_damage_buffer,
    .offset = surface_offset,
};

static void surface_destructor(struct wl_resource *r) {
    struct dl_surface *s = wl_resource_get_user_data(r);
    if (!s) return;
    if (g_comp.focused_surface == s) g_comp.focused_surface = NULL;
    wl_list_remove(&s->link);
    free(s);
}

static void region_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void region_add(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {}
static void region_sub(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {}
static const struct wl_region_interface g_region_impl = {
    .destroy = region_destroy, .add = region_add, .subtract = region_sub,
};

static void comp_create_surface(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *sr = wl_resource_create(c, &wl_surface_interface, wl_resource_get_version(r), id);
    struct dl_surface *s = calloc(1, sizeof(*s));
    if (!s || !sr) { free(s); return; }
    s->resource = sr;
    wl_list_insert(&g_comp.surfaces, &s->link);
    wl_resource_set_implementation(sr, &g_surface_impl, s, surface_destructor);
}
static void comp_create_region(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *rr = wl_resource_create(c, &wl_region_interface, 1, id);
    if (rr) wl_resource_set_implementation(rr, &g_region_impl, NULL, NULL);
}
static const struct wl_compositor_interface g_compositor_impl = {
    .create_surface = comp_create_surface,
    .create_region = comp_create_region,
};
static void bind_compositor(struct wl_client *c, void *data, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_compositor_interface, v < 5 ? v : 5, id);
    if (r) wl_resource_set_implementation(r, &g_compositor_impl, NULL, NULL);
}

/* ---- wl_subcompositor ---- */
static void subsurface_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void subsurface_pos(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y) {}
static void subsurface_above(struct wl_client *c, struct wl_resource *r, struct wl_resource *s) {}
static void subsurface_below(struct wl_client *c, struct wl_resource *r, struct wl_resource *s) {}
static void subsurface_sync(struct wl_client *c, struct wl_resource *r) {}
static void subsurface_desync(struct wl_client *c, struct wl_resource *r) {}
static const struct wl_subsurface_interface g_subsurface_impl = {
    .destroy = subsurface_destroy, .set_position = subsurface_pos,
    .place_above = subsurface_above, .place_below = subsurface_below,
    .set_sync = subsurface_sync, .set_desync = subsurface_desync,
};
static void subcomp_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void subcomp_get(struct wl_client *c, struct wl_resource *r, uint32_t id,
                        struct wl_resource *s, struct wl_resource *parent) {
    struct wl_resource *sr = wl_resource_create(c, &wl_subsurface_interface, 1, id);
    if (sr) wl_resource_set_implementation(sr, &g_subsurface_impl, NULL, NULL);
}
static const struct wl_subcompositor_interface g_subcomp_impl = {
    .destroy = subcomp_destroy, .get_subsurface = subcomp_get,
};
static void bind_subcompositor(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_subcompositor_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_subcomp_impl, NULL, NULL);
}

/* ---- wl_output ---- */
static void output_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_output_interface g_output_impl = { .release = output_release };

static void send_output_geometry(struct wl_resource *r) {
    uint32_t ver = wl_resource_get_version(r);
    wl_output_send_geometry(r, 0, 0, 150, 90, WL_OUTPUT_SUBPIXEL_UNKNOWN,
                            "DroidLinux", "AndroidDisplay", WL_OUTPUT_TRANSFORM_NORMAL);
    wl_output_send_mode(r, WL_OUTPUT_MODE_CURRENT | WL_OUTPUT_MODE_PREFERRED,
                        g_comp.output_w, g_comp.output_h, 60000);
    if (ver >= WL_OUTPUT_SCALE_SINCE_VERSION) wl_output_send_scale(r, g_comp.output_scale);
    if (ver >= WL_OUTPUT_NAME_SINCE_VERSION) wl_output_send_name(r, "ANDROID-1");
    if (ver >= WL_OUTPUT_DONE_SINCE_VERSION) wl_output_send_done(r);
}

static void bind_output(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_output_interface, v < 4 ? v : 4, id);
    if (!r) return;
    wl_resource_set_implementation(r, &g_output_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.outputs, r);
    send_output_geometry(r);
}

/* ---- xdg_wm_base / xdg_toplevel ---- */
static void send_toplevel_configure(struct dl_xdg_toplevel *tl) {
    if (!tl || !tl->resource || !tl->xdg_surface) return;
    struct wl_array states;
    wl_array_init(&states);
    uint32_t *s1 = wl_array_add(&states, sizeof(uint32_t));
    if (s1) *s1 = XDG_TOPLEVEL_STATE_MAXIMIZED;
    uint32_t *s2 = wl_array_add(&states, sizeof(uint32_t));
    if (s2) *s2 = XDG_TOPLEVEL_STATE_ACTIVATED;
    xdg_toplevel_send_configure(tl->resource, g_comp.output_w, g_comp.output_h, &states);
    wl_array_release(&states);
    xdg_surface_send_configure(tl->xdg_surface, wl_display_next_serial(g_comp.display));
}

static void xdg_tl_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void xdg_tl_noop_res(struct wl_client *c, struct wl_resource *r, struct wl_resource *o) {}
static void xdg_tl_noop_str(struct wl_client *c, struct wl_resource *r, const char *s) {}
static void xdg_tl_noop_menu(struct wl_client *c, struct wl_resource *r, struct wl_resource *s, uint32_t ser, int32_t x, int32_t y) {}
static void xdg_tl_noop_move(struct wl_client *c, struct wl_resource *r, struct wl_resource *s, uint32_t ser) {}
static void xdg_tl_noop_resize(struct wl_client *c, struct wl_resource *r, struct wl_resource *s, uint32_t ser, uint32_t e) {}
static void xdg_tl_noop_size(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {}
static void xdg_tl_noop(struct wl_client *c, struct wl_resource *r) {}
static const struct xdg_toplevel_interface g_xdg_tl_impl = {
    .destroy = xdg_tl_destroy, .set_parent = xdg_tl_noop_res,
    .set_title = xdg_tl_noop_str, .set_app_id = xdg_tl_noop_str,
    .show_window_menu = xdg_tl_noop_menu, .move = xdg_tl_noop_move,
    .resize = xdg_tl_noop_resize, .set_max_size = xdg_tl_noop_size,
    .set_min_size = xdg_tl_noop_size, .set_maximized = xdg_tl_noop,
    .unset_maximized = xdg_tl_noop, .set_fullscreen = xdg_tl_noop_res,
    .unset_fullscreen = xdg_tl_noop, .set_minimized = xdg_tl_noop,
};

static void xdg_tl_destructor(struct wl_resource *r) {
    struct dl_xdg_toplevel *tl = wl_resource_get_user_data(r);
    if (tl) {
        wl_list_remove(&tl->link);
        free(tl);
    }
}

static void xdg_surf_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void xdg_surf_get_toplevel(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct dl_surface *s = wl_resource_get_user_data(r);
    struct wl_resource *tr = wl_resource_create(c, &xdg_toplevel_interface, wl_resource_get_version(r), id);
    struct dl_xdg_toplevel *tl = calloc(1, sizeof(*tl));
    if (!tr || !tl) { free(tl); return; }
    tl->resource = tr;
    tl->xdg_surface = r;
    tl->surface = s;
    wl_list_insert(&g_comp.toplevels, &tl->link);
    wl_resource_set_implementation(tr, &g_xdg_tl_impl, tl, xdg_tl_destructor);
    send_toplevel_configure(tl);
}
static void xdg_surf_get_popup(struct wl_client *c, struct wl_resource *r, uint32_t id,
                               struct wl_resource *parent, struct wl_resource *pos) {
    struct wl_resource *pr = wl_resource_create(c, &xdg_popup_interface, wl_resource_get_version(r), id);
    if (pr) {
        xdg_popup_send_configure(pr, 0, 0, 320, 240);
        xdg_surface_send_configure(r, wl_display_next_serial(g_comp.display));
    }
}
static void xdg_surf_set_geom(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {}
static void xdg_surf_ack(struct wl_client *c, struct wl_resource *r, uint32_t serial) {}
static const struct xdg_surface_interface g_xdg_surf_impl = {
    .destroy = xdg_surf_destroy, .get_toplevel = xdg_surf_get_toplevel,
    .get_popup = xdg_surf_get_popup, .set_window_geometry = xdg_surf_set_geom,
    .ack_configure = xdg_surf_ack,
};

static void xdg_pos_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void xdg_pos_2i(struct wl_client *c, struct wl_resource *r, int32_t a, int32_t b) {}
static void xdg_pos_4i(struct wl_client *c, struct wl_resource *r, int32_t a, int32_t b, int32_t d, int32_t e) {}
static void xdg_pos_1u(struct wl_client *c, struct wl_resource *r, uint32_t u) {}
static void xdg_pos_0(struct wl_client *c, struct wl_resource *r) {}
static const struct xdg_positioner_interface g_xdg_pos_impl = {
    .destroy = xdg_pos_destroy, .set_size = xdg_pos_2i, .set_anchor_rect = xdg_pos_4i,
    .set_anchor = xdg_pos_1u, .set_gravity = xdg_pos_1u, .set_constraint_adjustment = xdg_pos_1u,
    .set_offset = xdg_pos_2i, .set_reactive = xdg_pos_0, .set_parent_size = xdg_pos_2i,
    .set_parent_configure = xdg_pos_1u,
};

static void xdg_wm_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void xdg_wm_create_pos(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *pr = wl_resource_create(c, &xdg_positioner_interface, wl_resource_get_version(r), id);
    if (pr) wl_resource_set_implementation(pr, &g_xdg_pos_impl, NULL, NULL);
}
static void xdg_wm_get_surf(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *surf) {
    struct wl_resource *sr = wl_resource_create(c, &xdg_surface_interface, wl_resource_get_version(r), id);
    if (sr) wl_resource_set_implementation(sr, &g_xdg_surf_impl, wl_resource_get_user_data(surf), NULL);
}
static void xdg_wm_pong(struct wl_client *c, struct wl_resource *r, uint32_t serial) {}
static const struct xdg_wm_base_interface g_xdg_wm_impl = {
    .destroy = xdg_wm_destroy, .create_positioner = xdg_wm_create_pos,
    .get_xdg_surface = xdg_wm_get_surf, .pong = xdg_wm_pong,
};
static void bind_xdg_wm(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &xdg_wm_base_interface, v < 5 ? v : 5, id);
    if (r) wl_resource_set_implementation(r, &g_xdg_wm_impl, NULL, NULL);
}

/* ---- wl_seat (keyboard, pointer, touch) ---- */
static void kbd_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_keyboard_interface g_kbd_impl = { .release = kbd_release };

static void ptr_set_cursor(struct wl_client *c, struct wl_resource *r, uint32_t ser,
                           struct wl_resource *surf, int32_t hx, int32_t hy) {}
static void ptr_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_pointer_interface g_ptr_impl = { .set_cursor = ptr_set_cursor, .release = ptr_release };

static void touch_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_touch_interface g_touch_impl = { .release = touch_release };

static int make_keymap_fd(const char *keymap, size_t *len_out) {
    const char *src = (keymap && keymap[0]) ? keymap : DEFAULT_XKB_KEYMAP;
    size_t len = strlen(src) + 1;
    int fd = (int)syscall(SYS_memfd_create, "droidlinux-keymap", MFD_CLOEXEC);
    if (fd < 0) return -1;
    if (ftruncate(fd, (off_t)len) != 0 || write(fd, src, len) != (ssize_t)len) {
        close(fd);
        return -1;
    }
    lseek(fd, 0, SEEK_SET);
    *len_out = len;
    return fd;
}

static void seat_get_pointer(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *pr = wl_resource_create(c, &wl_pointer_interface, wl_resource_get_version(r), id);
    if (!pr) return;
    wl_resource_set_implementation(pr, &g_ptr_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.pointers, pr);
}
static void seat_get_keyboard(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *kr = wl_resource_create(c, &wl_keyboard_interface, wl_resource_get_version(r), id);
    if (!kr) return;
    wl_resource_set_implementation(kr, &g_kbd_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.keyboards, kr);
    size_t klen = 0;
    int fd = make_keymap_fd(g_comp.keymap_str, &klen);
    if (fd >= 0) {
        wl_keyboard_send_keymap(kr, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, (uint32_t)klen);
        close(fd);
    }
    if (wl_resource_get_version(kr) >= WL_KEYBOARD_REPEAT_INFO_SINCE_VERSION) {
        wl_keyboard_send_repeat_info(kr, 25, 400);
    }
}
static void seat_get_touch(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *tr = wl_resource_create(c, &wl_touch_interface, wl_resource_get_version(r), id);
    if (!tr) return;
    wl_resource_set_implementation(tr, &g_touch_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.touches, tr);
}
static void seat_release(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static const struct wl_seat_interface g_seat_impl = {
    .get_pointer = seat_get_pointer, .get_keyboard = seat_get_keyboard,
    .get_touch = seat_get_touch, .release = seat_release,
};
static void bind_seat(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wl_seat_interface, v < 7 ? v : 7, id);
    if (!r) return;
    wl_resource_set_implementation(r, &g_seat_impl, NULL, NULL);
    wl_seat_send_capabilities(r, WL_SEAT_CAPABILITY_POINTER | WL_SEAT_CAPABILITY_KEYBOARD | WL_SEAT_CAPABILITY_TOUCH);
    if (wl_resource_get_version(r) >= WL_SEAT_NAME_SINCE_VERSION) wl_seat_send_name(r, "seat0");
}

/* ---- zwp_linux_dmabuf_v1 ---- */
static void dmabuf_params_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void dmabuf_params_add(struct wl_client *c, struct wl_resource *r, int32_t fd, uint32_t plane_idx,
                              uint32_t offset, uint32_t stride, uint32_t mod_hi, uint32_t mod_lo) {
    struct dl_dmabuf_params *p = wl_resource_get_user_data(r);
    if (p && plane_idx == 0) {
        if (p->fd >= 0) close(p->fd);
        p->fd = fd;
        p->offset = offset;
        p->stride = (int)stride;
    } else {
        close(fd);
    }
}
static struct wl_resource *create_dmabuf_res(struct wl_client *c, struct dl_dmabuf_params *p,
                                             uint32_t id, int32_t w, int32_t h, uint32_t fmt) {
    struct dl_dmabuf_buffer *b = calloc(1, sizeof(*b));
    if (!b) return NULL;
    b->magic = DL_BUF_MAGIC_DMABUF;
    b->fd = p ? p->fd : -1;
    if (p) p->fd = -1;
    b->width = w;
    b->height = h;
    b->stride = p && p->stride > 0 ? p->stride : w * 4;
    b->offset = p ? p->offset : 0;
    b->format = fmt;
    struct wl_resource *br = wl_resource_create(c, &wl_buffer_interface, 1, id);
    if (!br) {
        if (b->fd >= 0) close(b->fd);
        free(b);
        return NULL;
    }
    b->resource = br;
    wl_resource_set_implementation(br, &g_buffer_impl, b, dmabuf_buffer_destroy);
    return br;
}
static void dmabuf_params_create(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h, uint32_t fmt, uint32_t flags) {
    struct dl_dmabuf_params *p = wl_resource_get_user_data(r);
    struct wl_resource *br = create_dmabuf_res(c, p, 0, w, h, fmt);
    if (br) zwp_linux_buffer_params_v1_send_created(r, br);
    else zwp_linux_buffer_params_v1_send_failed(r);
}
static void dmabuf_params_create_immed(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                       int32_t w, int32_t h, uint32_t fmt, uint32_t flags) {
    struct dl_dmabuf_params *p = wl_resource_get_user_data(r);
    create_dmabuf_res(c, p, id, w, h, fmt);
}
static const struct zwp_linux_buffer_params_v1_interface g_dmabuf_params_impl = {
    .destroy = dmabuf_params_destroy, .add = dmabuf_params_add,
    .create = dmabuf_params_create, .create_immed = dmabuf_params_create_immed,
};
static void dmabuf_params_destructor(struct wl_resource *r) {
    struct dl_dmabuf_params *p = wl_resource_get_user_data(r);
    if (p) {
        if (p->fd >= 0) close(p->fd);
        free(p);
    }
}
static void dmabuf_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void dmabuf_create_params(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *pr = wl_resource_create(c, &zwp_linux_buffer_params_v1_interface, wl_resource_get_version(r), id);
    struct dl_dmabuf_params *p = calloc(1, sizeof(*p));
    if (!pr || !p) { free(p); return; }
    p->fd = -1;
    wl_resource_set_implementation(pr, &g_dmabuf_params_impl, p, dmabuf_params_destructor);
}
static void dmabuf_get_default_feedback(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *fr = wl_resource_create(c, &zwp_linux_dmabuf_feedback_v1_interface, wl_resource_get_version(r), id);
    if (fr) zwp_linux_dmabuf_feedback_v1_send_done(fr);
}
static void dmabuf_get_surface_feedback(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *s) {
    dmabuf_get_default_feedback(c, r, id);
}
static const struct zwp_linux_dmabuf_v1_interface g_dmabuf_impl = {
    .destroy = dmabuf_destroy, .create_params = dmabuf_create_params,
    .get_default_feedback = dmabuf_get_default_feedback, .get_surface_feedback = dmabuf_get_surface_feedback,
};
static void bind_dmabuf(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_linux_dmabuf_v1_interface, v < 4 ? v : 4, id);
    if (!r) return;
    wl_resource_set_implementation(r, &g_dmabuf_impl, NULL, NULL);
    if (v < 4) {
        static const uint32_t fmts[] = { DRM_FORMAT_ARGB8888, DRM_FORMAT_XRGB8888, DRM_FORMAT_ABGR8888, DRM_FORMAT_XBGR8888 };
        for (size_t i = 0; i < 4; i++) {
            zwp_linux_dmabuf_v1_send_format(r, fmts[i]);
            if (v >= 3) zwp_linux_dmabuf_v1_send_modifier(r, fmts[i], 0, 0);
        }
    }
}

/* ---- wp_single_pixel_buffer_manager_v1 ---- */
static void sp_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void sp_create(struct wl_client *c, struct wl_resource *r, uint32_t id,
                      uint32_t red, uint32_t green, uint32_t blue, uint32_t alpha) {
    struct dl_single_pixel_buffer *sp = calloc(1, sizeof(*sp));
    struct wl_resource *br = wl_resource_create(c, &wl_buffer_interface, 1, id);
    if (!sp || !br) { free(sp); return; }
    sp->magic = DL_BUF_MAGIC_SINGLE;
    sp->rgba = (red >> 24) | ((green >> 24) << 8) | ((blue >> 24) << 16) | ((alpha >> 24) << 24);
    sp->resource = br;
    wl_resource_set_implementation(br, &g_buffer_impl, sp, single_pixel_buffer_destroy);
}
static const struct wp_single_pixel_buffer_manager_v1_interface g_sp_impl = {
    .destroy = sp_destroy, .create_u32_rgba_buffer = sp_create,
};
static void bind_single_pixel(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wp_single_pixel_buffer_manager_v1_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_sp_impl, NULL, NULL);
}

/* ---- wp_viewporter, wp_presentation, relative_pointer, pointer_constraints, xdg_toplevel_icon, wayland_android ---- */
static void generic_destroy(struct wl_client *c, struct wl_resource *r) { wl_resource_destroy(r); }
static void vp_set_src(struct wl_client *c, struct wl_resource *r, wl_fixed_t x, wl_fixed_t y, wl_fixed_t w, wl_fixed_t h) {}
static void vp_set_dst(struct wl_client *c, struct wl_resource *r, int32_t w, int32_t h) {}
static const struct wp_viewport_interface g_vp_impl = {
    .destroy = generic_destroy, .set_source = vp_set_src, .set_destination = vp_set_dst,
};
static void viewporter_get(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *s) {
    struct wl_resource *vr = wl_resource_create(c, &wp_viewport_interface, 1, id);
    if (vr) wl_resource_set_implementation(vr, &g_vp_impl, NULL, NULL);
}
static const struct wp_viewporter_interface g_viewporter_impl = {
    .destroy = generic_destroy, .get_viewport = viewporter_get,
};
static void bind_viewporter(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wp_viewporter_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_viewporter_impl, NULL, NULL);
}

static void pres_feedback(struct wl_client *c, struct wl_resource *r, struct wl_resource *surf, uint32_t cb_id) {
    struct dl_surface *s = wl_resource_get_user_data(surf);
    struct wl_resource *fb = wl_resource_create(c, &wp_presentation_feedback_interface, 1, cb_id);
    if (s && fb) s->presentation_cb = fb;
}
static const struct wp_presentation_interface g_pres_impl = {
    .destroy = generic_destroy, .feedback = pres_feedback,
};
static void bind_presentation(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &wp_presentation_interface, 1, id);
    if (!r) return;
    wl_resource_set_implementation(r, &g_pres_impl, NULL, NULL);
    wp_presentation_send_clock_id(r, CLOCK_MONOTONIC);
}

static const struct zwp_relative_pointer_v1_interface g_rel_ptr_impl = { .destroy = generic_destroy };
static void rel_ptr_mgr_get(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *ptr) {
    struct wl_resource *rr = wl_resource_create(c, &zwp_relative_pointer_v1_interface, 1, id);
    if (!rr) return;
    wl_resource_set_implementation(rr, &g_rel_ptr_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.rel_pointers, rr);
}
static const struct zwp_relative_pointer_manager_v1_interface g_rel_ptr_mgr_impl = {
    .destroy = generic_destroy, .get_relative_pointer = rel_ptr_mgr_get,
};
static void bind_relative_pointer(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_relative_pointer_manager_v1_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_rel_ptr_mgr_impl, NULL, NULL);
}

static void lock_ptr_hint(struct wl_client *c, struct wl_resource *r, wl_fixed_t x, wl_fixed_t y) {}
static void lock_ptr_reg(struct wl_client *c, struct wl_resource *r, struct wl_resource *reg) {}
static const struct zwp_locked_pointer_v1_interface g_locked_ptr_impl = {
    .destroy = generic_destroy, .set_cursor_position_hint = lock_ptr_hint, .set_region = lock_ptr_reg,
};
static const struct zwp_confined_pointer_v1_interface g_confined_ptr_impl = {
    .destroy = generic_destroy, .set_region = lock_ptr_reg,
};
static void ptr_constr_lock(struct wl_client *c, struct wl_resource *r, uint32_t id,
                            struct wl_resource *s, struct wl_resource *p, struct wl_resource *reg, uint32_t lt) {
    struct wl_resource *lr = wl_resource_create(c, &zwp_locked_pointer_v1_interface, 1, id);
    if (lr) {
        wl_resource_set_implementation(lr, &g_locked_ptr_impl, NULL, NULL);
        zwp_locked_pointer_v1_send_locked(lr);
        if (g_comp.cb.on_pointer_lock) g_comp.cb.on_pointer_lock(true, g_comp.output_w / 2, g_comp.output_h / 2);
    }
}
static void ptr_constr_confine(struct wl_client *c, struct wl_resource *r, uint32_t id,
                               struct wl_resource *s, struct wl_resource *p, struct wl_resource *reg, uint32_t lt) {
    struct wl_resource *cr = wl_resource_create(c, &zwp_confined_pointer_v1_interface, 1, id);
    if (cr) {
        wl_resource_set_implementation(cr, &g_confined_ptr_impl, NULL, NULL);
        zwp_confined_pointer_v1_send_confined(cr);
    }
}
static const struct zwp_pointer_constraints_v1_interface g_ptr_constr_impl = {
    .destroy = generic_destroy, .lock_pointer = ptr_constr_lock, .confine_pointer = ptr_constr_confine,
};
static void bind_pointer_constraints(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_pointer_constraints_v1_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_ptr_constr_impl, NULL, NULL);
}

static void icon_set_name(struct wl_client *c, struct wl_resource *r, const char *n) {}
static void icon_add_buf(struct wl_client *c, struct wl_resource *r, struct wl_resource *b, int32_t scale) {}
static const struct xdg_toplevel_icon_v1_interface g_icon_impl = {
    .destroy = generic_destroy, .set_name = icon_set_name, .add_buffer = icon_add_buf,
};
static void icon_mgr_create(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *ir = wl_resource_create(c, &xdg_toplevel_icon_v1_interface, 1, id);
    if (ir) wl_resource_set_implementation(ir, &g_icon_impl, NULL, NULL);
}
static void icon_mgr_set(struct wl_client *c, struct wl_resource *r, struct wl_resource *tl, struct wl_resource *icon) {}
static const struct xdg_toplevel_icon_manager_v1_interface g_icon_mgr_impl = {
    .destroy = generic_destroy, .create_icon = icon_mgr_create, .set_icon = icon_mgr_set,
};
static void bind_toplevel_icon(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &xdg_toplevel_icon_manager_v1_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_icon_mgr_impl, NULL, NULL);
}

/* ---- wayland-android (android_wlegl) ---- */
static void wlegl_handle_add_fd(struct wl_client *c, struct wl_resource *r, int32_t fd) { close(fd); }
static const struct android_wlegl_handle_interface g_wlegl_handle_impl = {
    .add_fd = wlegl_handle_add_fd, .destroy = generic_destroy,
};
static void wlegl_create_handle(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                int32_t num_fds, struct wl_array *ints) {
    struct wl_resource *hr = wl_resource_create(c, &android_wlegl_handle_interface, 1, id);
    if (hr) wl_resource_set_implementation(hr, &g_wlegl_handle_impl, NULL, NULL);
}
static void wlegl_create_buffer(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                int32_t w, int32_t h, int32_t stride, int32_t format,
                                int32_t usage, struct wl_resource *native_handle) {
    create_dmabuf_res(c, NULL, id, w, h, (uint32_t)format);
}
static void wlegl_get_server_buffer(struct wl_client *c, struct wl_resource *r, uint32_t id,
                                    int32_t w, int32_t h, int32_t format, int32_t usage) {
    wl_resource_create(c, &android_wlegl_server_buffer_handle_interface, 1, id);
}
static const struct android_wlegl_interface g_wlegl_impl = {
    .create_handle = wlegl_create_handle, .create_buffer = wlegl_create_buffer,
    .get_server_buffer_handle = wlegl_get_server_buffer,
};
static void bind_android_wlegl(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &android_wlegl_interface, v < 2 ? v : 2, id);
    if (r) wl_resource_set_implementation(r, &g_wlegl_impl, NULL, NULL);
}

/* ---- zwlr_data_control_manager_v1 (Bidirectional Android <-> Linux Clipboard) ---- */
static void dc_offer_receive(struct wl_client *c, struct wl_resource *r, const char *mime, int32_t fd) {
    if (g_comp.clipboard_utf8 && g_comp.clipboard_len > 0) {
        ssize_t ignored = write(fd, g_comp.clipboard_utf8, g_comp.clipboard_len);
        (void)ignored;
    }
    close(fd);
}
static const struct zwlr_data_control_offer_v1_interface g_dc_offer_impl = {
    .receive = dc_offer_receive, .destroy = generic_destroy,
};

static void dc_source_offer(struct wl_client *c, struct wl_resource *r, const char *mime) {}
static const struct zwlr_data_control_source_v1_interface g_dc_source_impl = {
    .offer = dc_source_offer, .destroy = generic_destroy,
};

static void dc_dev_set_selection(struct wl_client *c, struct wl_resource *r, struct wl_resource *src) {
    if (!src) return;
    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) return;
    zwlr_data_control_source_v1_send_send(src, "text/plain;charset=utf-8", pfd[1]);
    close(pfd[1]);
    wl_client_flush(c);
    uint8_t buf[65536];
    ssize_t n = read(pfd[0], buf, sizeof(buf));
    close(pfd[0]);
    if (n > 0 && g_comp.cb.on_clipboard_text) {
        g_comp.cb.on_clipboard_text(buf, (size_t)n);
    }
}
static void dc_dev_set_primary(struct wl_client *c, struct wl_resource *r, struct wl_resource *src) {}
static const struct zwlr_data_control_device_v1_interface g_dc_dev_impl = {
    .set_selection = dc_dev_set_selection, .destroy = generic_destroy,
    .set_primary_selection = dc_dev_set_primary,
};
static void dc_mgr_create_source(struct wl_client *c, struct wl_resource *r, uint32_t id) {
    struct wl_resource *sr = wl_resource_create(c, &zwlr_data_control_source_v1_interface, 1, id);
    if (sr) wl_resource_set_implementation(sr, &g_dc_source_impl, NULL, NULL);
}
static void dc_mgr_get_device(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *seat) {
    struct wl_resource *dr = wl_resource_create(c, &zwlr_data_control_device_v1_interface, wl_resource_get_version(r), id);
    if (!dr) return;
    wl_resource_set_implementation(dr, &g_dc_dev_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.data_devices, dr);
}
static const struct zwlr_data_control_manager_v1_interface g_dc_mgr_impl = {
    .create_data_source = dc_mgr_create_source, .get_data_device = dc_mgr_get_device,
    .destroy = generic_destroy,
};
static void bind_data_control(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwlr_data_control_manager_v1_interface, v < 2 ? v : 2, id);
    if (r) wl_resource_set_implementation(r, &g_dc_mgr_impl, NULL, NULL);
}

/* ---- zwp_text_input_manager_v3 (Android IME Bridge) ---- */
static void ti_enable(struct wl_client *c, struct wl_resource *r) {
    if (g_comp.cb.on_text_input) g_comp.cb.on_text_input(true, 0, 0);
}
static void ti_disable(struct wl_client *c, struct wl_resource *r) {
    if (g_comp.cb.on_text_input) g_comp.cb.on_text_input(false, 0, 0);
}
static void ti_surrounding(struct wl_client *c, struct wl_resource *r, const char *t, int32_t cur, int32_t anc) {}
static void ti_cause(struct wl_client *c, struct wl_resource *r, uint32_t cause) {}
static void ti_content_type(struct wl_client *c, struct wl_resource *r, uint32_t hint, uint32_t purpose) {
    if (g_comp.cb.on_text_input) g_comp.cb.on_text_input(true, (int)hint, (int)purpose);
}
static void ti_cursor_rect(struct wl_client *c, struct wl_resource *r, int32_t x, int32_t y, int32_t w, int32_t h) {}
static void ti_commit(struct wl_client *c, struct wl_resource *r) {}
static const struct zwp_text_input_v3_interface g_ti_impl = {
    .destroy = generic_destroy, .enable = ti_enable, .disable = ti_disable,
    .set_surrounding_text = ti_surrounding, .set_text_change_cause = ti_cause,
    .set_content_type = ti_content_type, .set_cursor_rectangle = ti_cursor_rect,
    .commit = ti_commit,
};
static void ti_mgr_get(struct wl_client *c, struct wl_resource *r, uint32_t id, struct wl_resource *seat) {
    struct wl_resource *tr = wl_resource_create(c, &zwp_text_input_v3_interface, 1, id);
    if (!tr) return;
    wl_resource_set_implementation(tr, &g_ti_impl, NULL, res_node_destroy);
    add_res_node(&g_comp.text_inputs, tr);
}
static const struct zwp_text_input_manager_v3_interface g_ti_mgr_impl = {
    .destroy = generic_destroy, .get_text_input = ti_mgr_get,
};
static void bind_text_input(struct wl_client *c, void *d, uint32_t v, uint32_t id) {
    struct wl_resource *r = wl_resource_create(c, &zwp_text_input_manager_v3_interface, 1, id);
    if (r) wl_resource_set_implementation(r, &g_ti_mgr_impl, NULL, NULL);
}

/* ---- Event dispatch on Wayland loop thread ---- */
static void broadcast_clipboard(const uint8_t *utf8, size_t len) {
    free(g_comp.clipboard_utf8);
    g_comp.clipboard_utf8 = len > 0 ? malloc(len) : NULL;
    if (g_comp.clipboard_utf8 && len > 0) memcpy(g_comp.clipboard_utf8, utf8, len);
    g_comp.clipboard_len = g_comp.clipboard_utf8 ? len : 0;

    struct dl_res_node *n;
    wl_list_for_each(n, &g_comp.data_devices, link) {
        struct wl_client *cl = wl_resource_get_client(n->resource);
        struct wl_resource *offer = wl_resource_create(cl, &zwlr_data_control_offer_v1_interface, 1, 0);
        if (!offer) continue;
        wl_resource_set_implementation(offer, &g_dc_offer_impl, NULL, NULL);
        zwlr_data_control_device_v1_send_data_offer(n->resource, offer);
        zwlr_data_control_offer_v1_send_offer(offer, "text/plain;charset=utf-8");
        zwlr_data_control_offer_v1_send_offer(offer, "text/plain");
        zwlr_data_control_device_v1_send_selection(n->resource, offer);
    }
}

static void dispatch_single_event(struct dl_evt *e) {
    uint32_t msec = now_msec();
    struct dl_res_node *n;
    switch (e->kind) {
    case EVT_RESIZE: {
        g_comp.output_w = e->a;
        g_comp.output_h = e->b;
        if (e->c > 0) g_comp.output_scale = e->c;
        if (g_comp.presenter) dl_vk_presenter_resize(g_comp.presenter, g_comp.output_w, g_comp.output_h);
        wl_list_for_each(n, &g_comp.outputs, link) { send_output_geometry(n->resource); }
        struct dl_xdg_toplevel *tl;
        wl_list_for_each(tl, &g_comp.toplevels, link) { send_toplevel_configure(tl); }
        break;
    }
    case EVT_KEY: {
        uint32_t ser = wl_display_next_serial(g_comp.display);
        wl_list_for_each(n, &g_comp.keyboards, link) {
            wl_keyboard_send_key(n->resource, ser, msec, (uint32_t)e->a,
                                 e->b ? WL_KEYBOARD_KEY_STATE_PRESSED : WL_KEYBOARD_KEY_STATE_RELEASED);
            wl_keyboard_send_modifiers(n->resource, ser, e->u1, 0, 0, 0);
        }
        break;
    }
    case EVT_POINTER: {
        uint32_t ser = wl_display_next_serial(g_comp.display);
        if (e->a == DL_PTR_MOTION) {
            wl_list_for_each(n, &g_comp.pointers, link) {
                wl_pointer_send_motion(n->resource, msec, wl_fixed_from_int(e->b), wl_fixed_from_int(e->c));
                if (wl_resource_get_version(n->resource) >= WL_POINTER_FRAME_SINCE_VERSION)
                    wl_pointer_send_frame(n->resource);
            }
        } else if (e->a == DL_PTR_REL_MOTION) {
            uint64_t utime = (uint64_t)msec * 1000ULL;
            wl_list_for_each(n, &g_comp.rel_pointers, link) {
                zwp_relative_pointer_v1_send_relative_motion(
                    n->resource, (uint32_t)(utime >> 32), (uint32_t)utime,
                    wl_fixed_from_double(e->dx), wl_fixed_from_double(e->dy),
                    wl_fixed_from_double(e->dx), wl_fixed_from_double(e->dy));
            }
        } else if (e->a == DL_PTR_BUTTON_DOWN || e->a == DL_PTR_BUTTON_UP) {
            wl_list_for_each(n, &g_comp.pointers, link) {
                wl_pointer_send_button(n->resource, ser, msec, e->u1,
                                       e->a == DL_PTR_BUTTON_DOWN ? WL_POINTER_BUTTON_STATE_PRESSED
                                                                  : WL_POINTER_BUTTON_STATE_RELEASED);
                if (wl_resource_get_version(n->resource) >= WL_POINTER_FRAME_SINCE_VERSION)
                    wl_pointer_send_frame(n->resource);
            }
        }
        break;
    }
    case EVT_SCROLL: {
        wl_list_for_each(n, &g_comp.pointers, link) {
            if (e->dy != 0.0) wl_pointer_send_axis(n->resource, msec, WL_POINTER_AXIS_VERTICAL_SCROLL, wl_fixed_from_double(e->dy));
            if (e->dx != 0.0) wl_pointer_send_axis(n->resource, msec, WL_POINTER_AXIS_HORIZONTAL_SCROLL, wl_fixed_from_double(e->dx));
            if (wl_resource_get_version(n->resource) >= WL_POINTER_FRAME_SINCE_VERSION)
                wl_pointer_send_frame(n->resource);
        }
        break;
    }
    case EVT_TOUCH: {
        uint32_t ser = wl_display_next_serial(g_comp.display);
        wl_list_for_each(n, &g_comp.touches, link) {
            if (e->a == DL_TOUCH_DOWN && g_comp.focused_surface) {
                wl_touch_send_down(n->resource, ser, msec, g_comp.focused_surface->resource,
                                   e->b, wl_fixed_from_double(e->dx), wl_fixed_from_double(e->dy));
            } else if (e->a == DL_TOUCH_UP) {
                wl_touch_send_up(n->resource, ser, msec, e->b);
            } else if (e->a == DL_TOUCH_MOTION) {
                wl_touch_send_motion(n->resource, msec, e->b, wl_fixed_from_double(e->dx), wl_fixed_from_double(e->dy));
            } else if (e->a == DL_TOUCH_CANCEL) {
                wl_touch_send_cancel(n->resource);
            }
            wl_touch_send_frame(n->resource);
        }
        break;
    }
    case EVT_PEN: {
        uint32_t ser = wl_display_next_serial(g_comp.display);
        wl_list_for_each(n, &g_comp.pointers, link) {
            wl_pointer_send_motion(n->resource, msec, wl_fixed_from_double(e->dx), wl_fixed_from_double(e->dy));
            if (e->a == DL_PEN_DOWN || e->a == DL_PEN_UP) {
                wl_pointer_send_button(n->resource, ser, msec, e->u1 ? e->u1 : 0x110u,
                                       e->a == DL_PEN_DOWN ? WL_POINTER_BUTTON_STATE_PRESSED
                                                           : WL_POINTER_BUTTON_STATE_RELEASED);
            }
            if (wl_resource_get_version(n->resource) >= WL_POINTER_FRAME_SINCE_VERSION)
                wl_pointer_send_frame(n->resource);
        }
        break;
    }
    case EVT_VSYNC: {
        g_comp.last_vsync_ns = e->ts;
        struct dl_surface *s;
        wl_list_for_each(s, &g_comp.surfaces, link) {
            if (s->frame_cb) {
                wl_callback_send_done(s->frame_cb, msec);
                wl_resource_destroy(s->frame_cb);
                s->frame_cb = NULL;
            }
            if (s->presentation_cb) {
                uint64_t sec = (uint64_t)(e->ts / 1000000000LL);
                uint32_t nsec = (uint32_t)(e->ts % 1000000000LL);
                uint32_t refresh = g_comp.timeline_period_ns > 0 ? (uint32_t)g_comp.timeline_period_ns : 16666666u;
                wp_presentation_feedback_send_presented(s->presentation_cb,
                                                        (uint32_t)(sec >> 32), (uint32_t)sec, nsec,
                                                        refresh, 0, 0,
                                                        WP_PRESENTATION_FEEDBACK_KIND_VSYNC);
                wl_resource_destroy(s->presentation_cb);
                s->presentation_cb = NULL;
            }
        }
        break;
    }
    case EVT_CLIPBOARD:
        broadcast_clipboard(e->bytes, e->len);
        break;
    case EVT_COMMIT_TEXT:
        if (e->bytes) {
            wl_list_for_each(n, &g_comp.text_inputs, link) {
                zwp_text_input_v3_send_commit_string(n->resource, (const char *)e->bytes);
                zwp_text_input_v3_send_done(n->resource, wl_display_next_serial(g_comp.display));
            }
        }
        break;
    case EVT_DELETE_TEXT:
        wl_list_for_each(n, &g_comp.text_inputs, link) {
            zwp_text_input_v3_send_delete_surrounding_text(n->resource, e->u1, e->u2);
            zwp_text_input_v3_send_done(n->resource, wl_display_next_serial(g_comp.display));
        }
        break;
    case EVT_STOP:
        wl_display_terminate(g_comp.display);
        break;
    }
    if (e->bytes) free(e->bytes);
}

static int on_wake_fd(int fd, uint32_t mask, void *data) {
    uint64_t val = 0;
    ssize_t ignored = read(fd, &val, sizeof(val));
    (void)ignored;
    for (;;) {
        struct dl_evt e;
        pthread_mutex_lock(&g_comp.queue_lock);
        if (g_comp.q_head == g_comp.q_tail) {
            pthread_mutex_unlock(&g_comp.queue_lock);
            break;
        }
        e = g_comp.queue[g_comp.q_head];
        g_comp.q_head = (g_comp.q_head + 1) % MAX_EVENTS;
        pthread_mutex_unlock(&g_comp.queue_lock);
        dispatch_single_event(&e);
    }
    wl_display_flush_clients(g_comp.display);
    return 0;
}

static void *compositor_thread(void *arg) {
    (void)arg;
    wl_display_run(g_comp.display);
    atomic_store(&g_comp.running, false);
    return NULL;
}

int dl_compositor_start(ANativeWindow *window,
                        const char *xdg_runtime_dir,
                        const char *driver_so_path,
                        const char *keymap_utf8,
                        int width,
                        int height,
                        int scale,
                        const dl_compositor_callbacks_t *callbacks) {
    pthread_mutex_lock(&g_life_lock);
    if (atomic_load(&g_comp.running)) {
        if (window) dl_vk_presenter_set_window(g_comp.presenter, window, width, height);
        pthread_mutex_unlock(&g_life_lock);
        return 0;
    }

    memset(&g_comp, 0, sizeof(g_comp));
    pthread_mutex_init(&g_comp.queue_lock, NULL);
    g_comp.wake_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    g_comp.output_w = width > 0 ? width : 1280;
    g_comp.output_h = height > 0 ? height : 720;
    g_comp.output_scale = scale > 0 ? scale : 1;
    if (callbacks) g_comp.cb = *callbacks;
    if (xdg_runtime_dir) snprintf(g_comp.runtime_dir, sizeof(g_comp.runtime_dir), "%s", xdg_runtime_dir);
    if (driver_so_path) snprintf(g_comp.driver_path, sizeof(g_comp.driver_path), "%s", driver_so_path);
    if (keymap_utf8 && keymap_utf8[0]) g_comp.keymap_str = strdup(keymap_utf8);

    wl_list_init(&g_comp.outputs);
    wl_list_init(&g_comp.keyboards);
    wl_list_init(&g_comp.pointers);
    wl_list_init(&g_comp.rel_pointers);
    wl_list_init(&g_comp.touches);
    wl_list_init(&g_comp.text_inputs);
    wl_list_init(&g_comp.data_devices);
    wl_list_init(&g_comp.surfaces);
    wl_list_init(&g_comp.toplevels);

    g_comp.presenter = dl_vk_presenter_create(g_comp.driver_path, g_comp.fault_msg, sizeof(g_comp.fault_msg));
    if (g_comp.presenter && window) {
        dl_vk_presenter_set_window(g_comp.presenter, window, g_comp.output_w, g_comp.output_h);
    }

    if (g_comp.runtime_dir[0]) {
        mkdir(g_comp.runtime_dir, 0700);
        setenv("XDG_RUNTIME_DIR", g_comp.runtime_dir, 1);
    }

    g_comp.display = wl_display_create();
    if (!g_comp.display) {
        snprintf(g_comp.fault_msg, sizeof(g_comp.fault_msg), "wl_display_create failed");
        pthread_mutex_unlock(&g_life_lock);
        return -1;
    }

    if (wl_display_add_socket(g_comp.display, "wayland-0") != 0) {
        snprintf(g_comp.fault_msg, sizeof(g_comp.fault_msg), "Failed to bind wayland-0 in %s", g_comp.runtime_dir);
        wl_display_destroy(g_comp.display);
        g_comp.display = NULL;
        pthread_mutex_unlock(&g_life_lock);
        return -1;
    }

    wl_display_init_shm(g_comp.display);
    wl_display_add_shm_format(g_comp.display, WL_SHM_FORMAT_ABGR8888);
    wl_display_add_shm_format(g_comp.display, WL_SHM_FORMAT_XBGR8888);

    wl_global_create(g_comp.display, &wl_compositor_interface, 5, NULL, bind_compositor);
    wl_global_create(g_comp.display, &wl_subcompositor_interface, 1, NULL, bind_subcompositor);
    wl_global_create(g_comp.display, &wl_output_interface, 4, NULL, bind_output);
    wl_global_create(g_comp.display, &wl_seat_interface, 7, NULL, bind_seat);
    wl_global_create(g_comp.display, &xdg_wm_base_interface, 5, NULL, bind_xdg_wm);
    wl_global_create(g_comp.display, &zwp_linux_dmabuf_v1_interface, 4, NULL, bind_dmabuf);
    wl_global_create(g_comp.display, &android_wlegl_interface, 2, NULL, bind_android_wlegl);
    wl_global_create(g_comp.display, &wp_viewporter_interface, 1, NULL, bind_viewporter);
    wl_global_create(g_comp.display, &wp_presentation_interface, 1, NULL, bind_presentation);
    wl_global_create(g_comp.display, &zwp_relative_pointer_manager_v1_interface, 1, NULL, bind_relative_pointer);
    wl_global_create(g_comp.display, &zwp_pointer_constraints_v1_interface, 1, NULL, bind_pointer_constraints);
    wl_global_create(g_comp.display, &zwlr_data_control_manager_v1_interface, 2, NULL, bind_data_control);
    wl_global_create(g_comp.display, &zwp_text_input_manager_v3_interface, 1, NULL, bind_text_input);
    wl_global_create(g_comp.display, &wp_single_pixel_buffer_manager_v1_interface, 1, NULL, bind_single_pixel);
    wl_global_create(g_comp.display, &xdg_toplevel_icon_manager_v1_interface, 1, NULL, bind_toplevel_icon);

    g_comp.loop = wl_display_get_event_loop(g_comp.display);
    wl_event_loop_add_fd(g_comp.loop, g_comp.wake_fd, WL_EVENT_READABLE, on_wake_fd, NULL);

    atomic_store(&g_comp.running, true);
    pthread_create(&g_comp.thread, NULL, compositor_thread, NULL);
    __android_log_print(ANDROID_LOG_INFO, TAG, "DroidLinux Wayland compositor started (%dx%d@%dx) on %s/wayland-0",
                        g_comp.output_w, g_comp.output_h, g_comp.output_scale, g_comp.runtime_dir);
    pthread_mutex_unlock(&g_life_lock);
    return 0;
}

void dl_compositor_stop(void) {
    pthread_mutex_lock(&g_life_lock);
    if (!atomic_load(&g_comp.running)) {
        pthread_mutex_unlock(&g_life_lock);
        return;
    }
    struct dl_evt stop = { .kind = EVT_STOP };
    enqueue_evt(&stop);
    pthread_join(g_comp.thread, NULL);
    if (g_comp.display) {
        wl_display_destroy(g_comp.display);
        g_comp.display = NULL;
    }
    if (g_comp.presenter) {
        dl_vk_presenter_destroy(g_comp.presenter);
        g_comp.presenter = NULL;
    }
    if (g_comp.wake_fd >= 0) {
        close(g_comp.wake_fd);
        g_comp.wake_fd = -1;
    }
    free(g_comp.keymap_str);
    g_comp.keymap_str = NULL;
    free(g_comp.clipboard_utf8);
    g_comp.clipboard_utf8 = NULL;
    pthread_mutex_destroy(&g_comp.queue_lock);
    pthread_mutex_unlock(&g_life_lock);
}

bool dl_compositor_is_running(void) { return atomic_load(&g_comp.running); }

void dl_compositor_set_window(ANativeWindow *window, int width, int height) {
    pthread_mutex_lock(&g_life_lock);
    if (g_comp.presenter) dl_vk_presenter_set_window(g_comp.presenter, window, width, height);
    pthread_mutex_unlock(&g_life_lock);
    if (width > 0 && height > 0) dl_compositor_resize_output(width, height, 0);
}

void dl_compositor_resize_output(int width, int height, int scale) {
    if (width <= 0 || height <= 0) return;
    struct dl_evt e = { .kind = EVT_RESIZE, .a = width, .b = height, .c = scale };
    enqueue_evt(&e);
}

void dl_compositor_vsync(int64_t frame_time_ns) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_VSYNC, .ts = frame_time_ns };
    enqueue_evt(&e);
}

void dl_compositor_frame_timeline(int64_t present_ns, int64_t deadline_ns, int64_t period_ns) {
    (void)present_ns;
    (void)deadline_ns;
    if (period_ns > 0) g_comp.timeline_period_ns = period_ns;
}

void dl_compositor_send_key(int evdev_code, bool pressed, uint32_t modifiers) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_KEY, .a = evdev_code, .b = pressed ? 1 : 0, .u1 = modifiers };
    enqueue_evt(&e);
}

void dl_compositor_send_pointer(int action, int x, int y, int button) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_POINTER, .a = action, .b = x, .c = y, .dx = (double)x, .dy = (double)y, .u1 = (uint32_t)button };
    enqueue_evt(&e);
}

void dl_compositor_send_scroll(double dx, double dy, int discrete_x, int discrete_y) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_SCROLL, .a = discrete_x, .b = discrete_y, .dx = dx, .dy = dy };
    enqueue_evt(&e);
}

void dl_compositor_send_touch(int action, int pointer_id, double x, double y) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_TOUCH, .a = action, .b = pointer_id, .dx = x, .dy = y };
    enqueue_evt(&e);
}

void dl_compositor_send_pen(int action, double x, double y, float pressure, int buttons) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_PEN, .a = action, .dx = x, .dy = y, .pressure = pressure, .u1 = (uint32_t)buttons };
    enqueue_evt(&e);
}

void dl_compositor_set_clipboard(const uint8_t *utf8, size_t len) {
    if (!atomic_load(&g_comp.running)) return;
    uint8_t *copy = len > 0 ? malloc(len) : NULL;
    if (copy && len > 0) memcpy(copy, utf8, len);
    struct dl_evt e = { .kind = EVT_CLIPBOARD, .bytes = copy, .len = copy ? len : 0 };
    enqueue_evt(&e);
}

void dl_compositor_commit_text(const char *utf8) {
    if (!atomic_load(&g_comp.running) || !utf8 || !utf8[0]) return;
    size_t len = strlen(utf8) + 1;
    uint8_t *copy = malloc(len);
    if (!copy) return;
    memcpy(copy, utf8, len);
    struct dl_evt e = { .kind = EVT_COMMIT_TEXT, .bytes = copy, .len = len };
    enqueue_evt(&e);
}

void dl_compositor_delete_surrounding_text(uint32_t before_bytes, uint32_t after_bytes) {
    if (!atomic_load(&g_comp.running)) return;
    struct dl_evt e = { .kind = EVT_DELETE_TEXT, .u1 = before_bytes, .u2 = after_bytes };
    enqueue_evt(&e);
}

void dl_compositor_get_output_size(int *w_out, int *h_out) {
    if (w_out) *w_out = g_comp.output_w;
    if (h_out) *h_out = g_comp.output_h;
}

const char *dl_compositor_display_driver(void) {
    return dl_vk_presenter_gpu_name(g_comp.presenter);
}

const char *dl_compositor_fault(void) {
    return g_comp.fault_msg;
}

const char *dl_compositor_protocol_summary(void) {
    return "xdg-shell,linux-dmabuf-v1,wayland-android,viewporter,presentation-time,"
           "relative-pointer-v1,pointer-constraints-v1,wlr-data-control-v1,"
           "text-input-v3,single-pixel-buffer-v1,xdg-toplevel-icon-v1";
}
