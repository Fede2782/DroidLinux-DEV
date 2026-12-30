/*
 * DroidLinux - Streamlined in-process Wayland compositor core header.
 * Copyright (C) 2026 DroidLinux Contributors
 * Inspired by DroidDeck (https://gitlab.com/droiddeck/DroidDeck, GPL-3.0).
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#ifndef DROIDLINUX_COMPOSITOR_H
#define DROIDLINUX_COMPOSITOR_H

#include <android/native_window.h>
#include <stdbool.h>
#include <stdint.h>

/* Pointer actions */
#define DL_PTR_MOTION       0
#define DL_PTR_BUTTON_DOWN  1
#define DL_PTR_BUTTON_UP    2
#define DL_PTR_REL_MOTION   3

/* Touch actions */
#define DL_TOUCH_DOWN       0
#define DL_TOUCH_UP         1
#define DL_TOUCH_MOTION     2
#define DL_TOUCH_CANCEL     3

/* Pen / Stylus flags */
#define DL_PEN_HOVER        0
#define DL_PEN_DOWN         1
#define DL_PEN_MOVE         2
#define DL_PEN_UP           3

typedef struct dl_compositor_callbacks {
    void (*on_first_frame)(void);
    void (*on_clipboard_text)(const uint8_t *utf8, size_t len);
    void (*on_text_input)(bool active, int hint, int purpose);
    void (*on_pointer_lock)(bool locked, int x, int y);
} dl_compositor_callbacks_t;

int dl_compositor_start(ANativeWindow *window,
                        const char *xdg_runtime_dir,
                        const char *driver_so_path,
                        const char *keymap_utf8,
                        int width,
                        int height,
                        int scale,
                        const dl_compositor_callbacks_t *callbacks);

void dl_compositor_stop(void);
bool dl_compositor_is_running(void);

void dl_compositor_set_window(ANativeWindow *window, int width, int height);
void dl_compositor_resize_output(int width, int height, int scale);

void dl_compositor_vsync(int64_t frame_time_ns);
void dl_compositor_frame_timeline(int64_t present_ns, int64_t deadline_ns, int64_t period_ns);

void dl_compositor_send_key(int evdev_code, bool pressed, uint32_t modifiers);
void dl_compositor_send_pointer(int action, int x, int y, int button);
void dl_compositor_send_scroll(double dx, double dy, int discrete_x, int discrete_y);
void dl_compositor_send_touch(int action, int pointer_id, double x, double y);
void dl_compositor_send_pen(int action, double x, double y, float pressure, int buttons);

void dl_compositor_set_clipboard(const uint8_t *utf8, size_t len);
void dl_compositor_commit_text(const char *utf8);
void dl_compositor_delete_surrounding_text(uint32_t before_bytes, uint32_t after_bytes);

void dl_compositor_get_output_size(int *w_out, int *h_out);
const char *dl_compositor_display_driver(void);
const char *dl_compositor_fault(void);
const char *dl_compositor_protocol_summary(void);

#endif
