/*
 * DroidLinux - Dynamic Vulkan loader implementation (system Mali libvulkan.so or override).
 * Adapted from DroidDeck app/src/main/cpp/waylandcomp/src/vk_loader.c (GPL-3.0).
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 */

#define _GNU_SOURCE
#include "vk_loader.h"
#include <android/log.h>
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>

#define TAG "DroidLinuxWayland"

struct dl_vk_api g_dl_vk;
static void *g_vk_handle = NULL;
static PFN_vkGetInstanceProcAddr g_vk_gipa = NULL;
static char g_vk_driver_name[256] = "system:libvulkan.so";

int dl_vk_loader_open(const char *driver_so_path) {
    if (g_vk_handle) return 0;

    if (driver_so_path && driver_so_path[0] != '\0') {
        g_vk_handle = dlopen(driver_so_path, RTLD_LOCAL | RTLD_NOW);
        if (g_vk_handle) {
            snprintf(g_vk_driver_name, sizeof(g_vk_driver_name), "custom:%s", driver_so_path);
        } else {
            __android_log_print(ANDROID_LOG_WARN, TAG,
                                "Custom Vulkan driver %s failed (%s); falling back to system libvulkan.so",
                                driver_so_path, dlerror());
        }
    }

    if (!g_vk_handle) {
        g_vk_handle = dlopen("libvulkan.so", RTLD_LOCAL | RTLD_NOW);
        snprintf(g_vk_driver_name, sizeof(g_vk_driver_name), "system:libvulkan.so");
    }

    if (!g_vk_handle) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "Failed to dlopen libvulkan.so: %s", dlerror());
        return -1;
    }

    g_vk_gipa = (PFN_vkGetInstanceProcAddr)dlsym(g_vk_handle, "vkGetInstanceProcAddr");
    if (!g_vk_gipa) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "Missing vkGetInstanceProcAddr");
        dl_vk_loader_close();
        return -1;
    }

#define X(n) g_dl_vk.n = (PFN_vk##n)g_vk_gipa(NULL, "vk" #n);
    DL_VK_GLOBAL_FUNCS(X)
#undef X

    return g_dl_vk.CreateInstance ? 0 : -1;
}

void dl_vk_loader_close(void) {
    if (g_vk_handle) dlclose(g_vk_handle);
    g_vk_handle = NULL;
    g_vk_gipa = NULL;
    memset(&g_dl_vk, 0, sizeof(g_dl_vk));
}

void dl_vk_loader_load_instance(VkInstance instance) {
    if (!g_vk_gipa) return;
#define X(n) g_dl_vk.n = (PFN_vk##n)g_vk_gipa(instance, "vk" #n);
    DL_VK_INSTANCE_FUNCS(X)
#undef X
}

void dl_vk_loader_load_device(VkDevice device) {
    if (!g_dl_vk.GetDeviceProcAddr) return;
#define X(n) g_dl_vk.n = (PFN_vk##n)g_dl_vk.GetDeviceProcAddr(device, "vk" #n);
    DL_VK_DEVICE_FUNCS(X)
#undef X
}

const char *dl_vk_loader_name(void) {
    return g_vk_driver_name;
}
