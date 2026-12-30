/*
 * DroidLinux - Dynamic Vulkan loader for the in-process Wayland compositor.
 * Adapted from DroidDeck app/src/main/cpp/waylandcomp/src/vk_loader.h (GPL-3.0),
 * streamlined for ARM Mali system drivers without Adreno/adrenotools coupling.
 *
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#ifndef DROIDLINUX_VK_LOADER_H
#define DROIDLINUX_VK_LOADER_H

#define VK_NO_PROTOTYPES
#define VK_USE_PLATFORM_ANDROID_KHR
#include <vulkan/vulkan.h>

#define DL_VK_GLOBAL_FUNCS(X) \
    X(CreateInstance) \
    X(EnumerateInstanceExtensionProperties)

#define DL_VK_INSTANCE_FUNCS(X) \
    X(DestroyInstance) \
    X(EnumeratePhysicalDevices) \
    X(GetPhysicalDeviceProperties) \
    X(GetPhysicalDeviceQueueFamilyProperties) \
    X(GetPhysicalDeviceSurfaceSupportKHR) \
    X(GetPhysicalDeviceSurfaceCapabilitiesKHR) \
    X(GetPhysicalDeviceSurfaceFormatsKHR) \
    X(CreateAndroidSurfaceKHR) \
    X(DestroySurfaceKHR) \
    X(CreateDevice) \
    X(GetDeviceProcAddr) \
    X(EnumerateDeviceExtensionProperties) \
    X(GetPhysicalDeviceMemoryProperties)

#define DL_VK_DEVICE_FUNCS(X) \
    X(DestroyDevice) \
    X(GetDeviceQueue) \
    X(CreateSwapchainKHR) \
    X(DestroySwapchainKHR) \
    X(GetSwapchainImagesKHR) \
    X(CreateCommandPool) \
    X(DestroyCommandPool) \
    X(AllocateCommandBuffers) \
    X(CreateSemaphore) \
    X(DestroySemaphore) \
    X(CreateFence) \
    X(DestroyFence) \
    X(WaitForFences) \
    X(ResetFences) \
    X(DeviceWaitIdle) \
    X(AcquireNextImageKHR) \
    X(ResetCommandBuffer) \
    X(BeginCommandBuffer) \
    X(EndCommandBuffer) \
    X(CmdPipelineBarrier) \
    X(CmdBlitImage) \
    X(CmdClearColorImage) \
    X(CmdCopyBufferToImage) \
    X(QueueSubmit) \
    X(QueuePresentKHR) \
    X(CreateImage) \
    X(DestroyImage) \
    X(GetImageMemoryRequirements) \
    X(AllocateMemory) \
    X(FreeMemory) \
    X(BindImageMemory) \
    X(CreateBuffer) \
    X(DestroyBuffer) \
    X(GetBufferMemoryRequirements) \
    X(BindBufferMemory) \
    X(MapMemory) \
    X(UnmapMemory) \
    X(GetMemoryFdPropertiesKHR) \
    X(GetAndroidHardwareBufferPropertiesANDROID)

struct dl_vk_api {
#define X(n) PFN_vk##n n;
    DL_VK_GLOBAL_FUNCS(X)
    DL_VK_INSTANCE_FUNCS(X)
    DL_VK_DEVICE_FUNCS(X)
#undef X
};

extern struct dl_vk_api g_dl_vk;

int dl_vk_loader_open(const char *driver_so_path);
void dl_vk_loader_close(void);
void dl_vk_loader_load_instance(VkInstance instance);
void dl_vk_loader_load_device(VkDevice device);
const char *dl_vk_loader_name(void);

#endif
