/*
 * DroidLinux - Streamlined Vulkan presenter targeting Android SurfaceView (ANativeWindow).
 * Supports AHardwareBuffer / dma-buf import with automatic linear mapped-copy and wl_shm
 * staging upload fallback for ARM Mali GPUs.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#ifndef DROIDLINUX_VK_PRESENT_H
#define DROIDLINUX_VK_PRESENT_H

#include <android/hardware_buffer.h>
#include <android/native_window.h>
#include <stdbool.h>
#include <stdint.h>

struct dl_vk_presenter;

struct dl_vk_presenter *dl_vk_presenter_create(const char *driver_so_path, char *fault_out, size_t fault_cap);
void dl_vk_presenter_destroy(struct dl_vk_presenter *p);

int dl_vk_presenter_set_window(struct dl_vk_presenter *p, ANativeWindow *window, int width, int height);
int dl_vk_presenter_resize(struct dl_vk_presenter *p, int width, int height);

/* Present RGBA/BGRA pixel buffer (wl_shm or linear mapped-copy dma-buf fallback). */
int dl_vk_presenter_present_pixels(struct dl_vk_presenter *p, const void *pixels,
                                   int width, int height, int stride, bool bgra);

/* Present an Android HardwareBuffer (zero-copy VK_ANDROID_external_memory_android_hardware_buffer
 * when supported, else AHardwareBuffer_lock linear copy fallback). */
int dl_vk_presenter_present_ahb(struct dl_vk_presenter *p, AHardwareBuffer *ahb);

/* Present a Linux dma-buf FD (external memory import when supported, else mmap linear copy fallback). */
int dl_vk_presenter_present_dmabuf(struct dl_vk_presenter *p, int fd, int width, int height,
                                   int stride, uint32_t offset, uint32_t drm_format);

const char *dl_vk_presenter_gpu_name(const struct dl_vk_presenter *p);
bool dl_vk_presenter_supports_dmabuf_import(const struct dl_vk_presenter *p);
bool dl_vk_presenter_supports_ahb_import(const struct dl_vk_presenter *p);

#endif
