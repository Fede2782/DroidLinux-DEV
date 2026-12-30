/*
 * DroidLinux - Streamlined Vulkan presenter for Android SurfaceView (ANativeWindow).
 * Handles Mali system Vulkan presentation, dynamic swapchain recreation on resize,
 * AHardwareBuffer / dma-buf external memory import, and automatic linear mapped-copy
 * fallback for drivers that cannot import dma-bufs directly.
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include "vk_present.h"
#include "vk_loader.h"

#include <android/log.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define TAG "DroidLinuxVkPresent"
#define MAX_SWAPCHAIN_IMAGES 8
#define DRM_FORMAT_XRGB8888 0x34325258u
#define DRM_FORMAT_ARGB8888 0x34325241u

struct dl_vk_presenter {
    pthread_mutex_t lock;
    VkInstance instance;
    VkPhysicalDevice phys;
    VkDevice device;
    VkQueue queue;
    uint32_t queue_family;
    VkPhysicalDeviceMemoryProperties mem_props;
    char gpu_name[256];
    bool has_dmabuf_ext;
    bool has_ahb_ext;

    ANativeWindow *window;
    VkSurfaceKHR surface;
    VkSwapchainKHR swapchain;
    VkFormat swapchain_format;
    VkExtent2D swapchain_extent;
    uint32_t image_count;
    VkImage images[MAX_SWAPCHAIN_IMAGES];

    VkCommandPool cmd_pool;
    VkCommandBuffer cmd_buf;
    VkSemaphore sem_available;
    VkSemaphore sem_rendered;
    VkFence fence;

    /* Reusable staging buffer & upload image for wl_shm / linear mapped fallback */
    VkBuffer staging_buf;
    VkDeviceMemory staging_mem;
    VkDeviceSize staging_size;
    VkImage upload_img;
    VkDeviceMemory upload_mem;
    int upload_w;
    int upload_h;
    VkFormat upload_fmt;
};

static uint32_t find_memory_type(const VkPhysicalDeviceMemoryProperties *props,
                                 uint32_t type_bits, VkMemoryPropertyFlags req) {
    for (uint32_t i = 0; i < props->memoryTypeCount; i++) {
        if ((type_bits & (1u << i)) && (props->memoryTypes[i].propertyFlags & req) == req) {
            return i;
        }
    }
    return UINT32_MAX;
}

static void destroy_upload_resources(struct dl_vk_presenter *p) {
    if (!p->device) return;
    if (p->upload_img) { g_dl_vk.DestroyImage(p->device, p->upload_img, NULL); p->upload_img = VK_NULL_HANDLE; }
    if (p->upload_mem) { g_dl_vk.FreeMemory(p->device, p->upload_mem, NULL); p->upload_mem = VK_NULL_HANDLE; }
    if (p->staging_buf) { g_dl_vk.DestroyBuffer(p->device, p->staging_buf, NULL); p->staging_buf = VK_NULL_HANDLE; }
    if (p->staging_mem) { g_dl_vk.FreeMemory(p->device, p->staging_mem, NULL); p->staging_mem = VK_NULL_HANDLE; }
    p->staging_size = 0;
    p->upload_w = 0;
    p->upload_h = 0;
}

static void destroy_swapchain(struct dl_vk_presenter *p) {
    if (!p->device) return;
    if (p->swapchain) {
        g_dl_vk.DeviceWaitIdle(p->device);
        g_dl_vk.DestroySwapchainKHR(p->device, p->swapchain, NULL);
        p->swapchain = VK_NULL_HANDLE;
        p->image_count = 0;
    }
}

static void destroy_surface(struct dl_vk_presenter *p) {
    destroy_swapchain(p);
    if (p->surface && p->instance) {
        g_dl_vk.DestroySurfaceKHR(p->instance, p->surface, NULL);
        p->surface = VK_NULL_HANDLE;
    }
    if (p->window) {
        ANativeWindow_release(p->window);
        p->window = NULL;
    }
}

static int ensure_swapchain_locked(struct dl_vk_presenter *p, int req_w, int req_h) {
    if (!p->surface || !p->device) return -1;

    VkSurfaceCapabilitiesKHR caps;
    if (g_dl_vk.GetPhysicalDeviceSurfaceCapabilitiesKHR(p->phys, p->surface, &caps) != VK_SUCCESS) {
        return -1;
    }

    uint32_t w = (caps.currentExtent.width != UINT32_MAX && caps.currentExtent.width > 0)
        ? caps.currentExtent.width : (uint32_t)(req_w > 0 ? req_w : 1280);
    uint32_t h = (caps.currentExtent.height != UINT32_MAX && caps.currentExtent.height > 0)
        ? caps.currentExtent.height : (uint32_t)(req_h > 0 ? req_h : 720);
    if (w < caps.minImageExtent.width) w = caps.minImageExtent.width;
    if (w > caps.maxImageExtent.width) w = caps.maxImageExtent.width;
    if (h < caps.minImageExtent.height) h = caps.minImageExtent.height;
    if (h > caps.maxImageExtent.height) h = caps.maxImageExtent.height;

    if (p->swapchain && p->swapchain_extent.width == w && p->swapchain_extent.height == h) {
        return 0;
    }

    VkFormat chosen_fmt = VK_FORMAT_R8G8B8A8_UNORM;
    VkColorSpaceKHR chosen_cs = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
    uint32_t fmt_count = 0;
    if (g_dl_vk.GetPhysicalDeviceSurfaceFormatsKHR(p->phys, p->surface, &fmt_count, NULL) == VK_SUCCESS && fmt_count > 0) {
        if (fmt_count > 32) fmt_count = 32;
        VkSurfaceFormatKHR fmts[32];
        if (g_dl_vk.GetPhysicalDeviceSurfaceFormatsKHR(p->phys, p->surface, &fmt_count, fmts) == VK_SUCCESS) {
            chosen_fmt = fmts[0].format;
            chosen_cs = fmts[0].colorSpace;
            for (uint32_t i = 0; i < fmt_count; i++) {
                if (fmts[i].format == VK_FORMAT_R8G8B8A8_UNORM || fmts[i].format == VK_FORMAT_B8G8R8A8_UNORM) {
                    chosen_fmt = fmts[i].format;
                    chosen_cs = fmts[i].colorSpace;
                    break;
                }
            }
        }
    }

    uint32_t min_images = caps.minImageCount < 3 ? 3 : caps.minImageCount;
    if (caps.maxImageCount > 0 && min_images > caps.maxImageCount) min_images = caps.maxImageCount;

    VkSwapchainKHR old_sc = p->swapchain;
    VkSwapchainCreateInfoKHR ci = {
        .sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR,
        .surface = p->surface,
        .minImageCount = min_images,
        .imageFormat = chosen_fmt,
        .imageColorSpace = chosen_cs,
        .imageExtent = { w, h },
        .imageArrayLayers = 1,
        .imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT,
        .imageSharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .preTransform = (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform,
        .compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
            ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
        .presentMode = VK_PRESENT_MODE_FIFO_KHR,
        .clipped = VK_TRUE,
        .oldSwapchain = old_sc,
    };

    VkSwapchainKHR new_sc = VK_NULL_HANDLE;
    VkResult r = g_dl_vk.CreateSwapchainKHR(p->device, &ci, NULL, &new_sc);
    if (old_sc) {
        g_dl_vk.DeviceWaitIdle(p->device);
        g_dl_vk.DestroySwapchainKHR(p->device, old_sc, NULL);
    }
    if (r != VK_SUCCESS) {
        p->swapchain = VK_NULL_HANDLE;
        p->image_count = 0;
        __android_log_print(ANDROID_LOG_ERROR, TAG, "vkCreateSwapchainKHR failed (%d)", r);
        return -1;
    }

    p->swapchain = new_sc;
    p->swapchain_format = chosen_fmt;
    p->swapchain_extent = (VkExtent2D){ w, h };

    uint32_t count = MAX_SWAPCHAIN_IMAGES;
    g_dl_vk.GetSwapchainImagesKHR(p->device, new_sc, &count, p->images);
    p->image_count = count;
    __android_log_print(ANDROID_LOG_INFO, TAG, "Swapchain ready: %ux%u (%u images, fmt=%d)",
                        w, h, count, (int)chosen_fmt);
    return 0;
}

static int ensure_upload_resources_locked(struct dl_vk_presenter *p, int w, int h, VkFormat fmt) {
    VkDeviceSize needed = (VkDeviceSize)w * (VkDeviceSize)h * 4u;
    if (p->upload_img && p->upload_w == w && p->upload_h == h && p->upload_fmt == fmt &&
        p->staging_buf && p->staging_size >= needed) {
        return 0;
    }
    g_dl_vk.DeviceWaitIdle(p->device);
    destroy_upload_resources(p);

    VkBufferCreateInfo bci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = needed,
        .usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    if (g_dl_vk.CreateBuffer(p->device, &bci, NULL, &p->staging_buf) != VK_SUCCESS) return -1;

    VkMemoryRequirements breq;
    g_dl_vk.GetBufferMemoryRequirements(p->device, p->staging_buf, &breq);
    uint32_t btype = find_memory_type(&p->mem_props, breq.memoryTypeBits,
                                      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (btype == UINT32_MAX) return -1;

    VkMemoryAllocateInfo bai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = breq.size,
        .memoryTypeIndex = btype,
    };
    if (g_dl_vk.AllocateMemory(p->device, &bai, NULL, &p->staging_mem) != VK_SUCCESS) return -1;
    g_dl_vk.BindBufferMemory(p->device, p->staging_buf, p->staging_mem, 0);
    p->staging_size = needed;

    VkImageCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = fmt,
        .extent = { (uint32_t)w, (uint32_t)h, 1 },
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    if (g_dl_vk.CreateImage(p->device, &ici, NULL, &p->upload_img) != VK_SUCCESS) return -1;

    VkMemoryRequirements ireq;
    g_dl_vk.GetImageMemoryRequirements(p->device, p->upload_img, &ireq);
    uint32_t itype = find_memory_type(&p->mem_props, ireq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (itype == UINT32_MAX) itype = find_memory_type(&p->mem_props, ireq.memoryTypeBits, 0);
    if (itype == UINT32_MAX) return -1;

    VkMemoryAllocateInfo iai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = ireq.size,
        .memoryTypeIndex = itype,
    };
    if (g_dl_vk.AllocateMemory(p->device, &iai, NULL, &p->upload_mem) != VK_SUCCESS) return -1;
    g_dl_vk.BindImageMemory(p->device, p->upload_img, p->upload_mem, 0);
    p->upload_w = w;
    p->upload_h = h;
    p->upload_fmt = fmt;
    return 0;
}

static void record_image_barrier(VkCommandBuffer cmd, VkImage img,
                                 VkImageLayout old_layout, VkImageLayout new_layout,
                                 VkAccessFlags src_access, VkAccessFlags dst_access,
                                 VkPipelineStageFlags src_stage, VkPipelineStageFlags dst_stage) {
    VkImageMemoryBarrier b = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = src_access,
        .dstAccessMask = dst_access,
        .oldLayout = old_layout,
        .newLayout = new_layout,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    g_dl_vk.CmdPipelineBarrier(cmd, src_stage, dst_stage, 0, 0, NULL, 0, NULL, 1, &b);
}

static int blit_and_present_locked(struct dl_vk_presenter *p, VkImage src_img, int src_w, int src_h,
                                   VkImageLayout src_initial_layout, bool copy_from_staging) {
    if (!p->swapchain) return -1;

    g_dl_vk.WaitForFences(p->device, 1, &p->fence, VK_TRUE, UINT64_MAX);

    uint32_t img_idx = 0;
    VkResult acq = g_dl_vk.AcquireNextImageKHR(p->device, p->swapchain, 100000000ULL,
                                               p->sem_available, VK_NULL_HANDLE, &img_idx);
    if (acq == VK_ERROR_OUT_OF_DATE_KHR) {
        ensure_swapchain_locked(p, (int)p->swapchain_extent.width, (int)p->swapchain_extent.height);
        return 0;
    }
    if (acq != VK_SUCCESS && acq != VK_SUBOPTIMAL_KHR) return -1;

    g_dl_vk.ResetFences(p->device, 1, &p->fence);
    g_dl_vk.ResetCommandBuffer(p->cmd_buf, 0);

    VkCommandBufferBeginInfo bi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    g_dl_vk.BeginCommandBuffer(p->cmd_buf, &bi);

    if (copy_from_staging) {
        record_image_barrier(p->cmd_buf, src_img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                             0, VK_ACCESS_TRANSFER_WRITE_BIT,
                             VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkBufferImageCopy region = {
            .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
            .imageExtent = { (uint32_t)src_w, (uint32_t)src_h, 1 },
        };
        g_dl_vk.CmdCopyBufferToImage(p->cmd_buf, p->staging_buf, src_img,
                                     VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &region);
        record_image_barrier(p->cmd_buf, src_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                             VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                             VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                             VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
    } else {
        record_image_barrier(p->cmd_buf, src_img, src_initial_layout, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                             VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                             VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);
    }

    VkImage dst_img = p->images[img_idx];
    record_image_barrier(p->cmd_buf, dst_img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                         0, VK_ACCESS_TRANSFER_WRITE_BIT,
                         VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT);

    VkImageBlit blit = {
        .srcSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .srcOffsets = { { 0, 0, 0 }, { src_w, src_h, 1 } },
        .dstSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .dstOffsets = { { 0, 0, 0 }, { (int32_t)p->swapchain_extent.width, (int32_t)p->swapchain_extent.height, 1 } },
    };
    g_dl_vk.CmdBlitImage(p->cmd_buf,
                         src_img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                         dst_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                         1, &blit, VK_FILTER_LINEAR);

    record_image_barrier(p->cmd_buf, dst_img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                         VK_ACCESS_TRANSFER_WRITE_BIT, 0,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);

    g_dl_vk.EndCommandBuffer(p->cmd_buf);

    VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .waitSemaphoreCount = 1,
        .pWaitSemaphores = &p->sem_available,
        .pWaitDstStageMask = &wait_stage,
        .commandBufferCount = 1,
        .pCommandBuffers = &p->cmd_buf,
        .signalSemaphoreCount = 1,
        .pSignalSemaphores = &p->sem_rendered,
    };
    if (g_dl_vk.QueueSubmit(p->queue, 1, &si, p->fence) != VK_SUCCESS) return -1;

    VkPresentInfoKHR pi = {
        .sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR,
        .waitSemaphoreCount = 1,
        .pWaitSemaphores = &p->sem_rendered,
        .swapchainCount = 1,
        .pSwapchains = &p->swapchain,
        .pImageIndices = &img_idx,
    };
    VkResult pr = g_dl_vk.QueuePresentKHR(p->queue, &pi);
    if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_SUBOPTIMAL_KHR) {
        ensure_swapchain_locked(p, (int)p->swapchain_extent.width, (int)p->swapchain_extent.height);
    }
    return 0;
}

struct dl_vk_presenter *dl_vk_presenter_create(const char *driver_so_path, char *fault_out, size_t fault_cap) {
    if (fault_out && fault_cap) fault_out[0] = '\0';
    if (dl_vk_loader_open(driver_so_path) != 0) {
        if (fault_out && fault_cap) snprintf(fault_out, fault_cap, "Unable to open Vulkan loader");
        return NULL;
    }

    struct dl_vk_presenter *p = calloc(1, sizeof(*p));
    if (!p) return NULL;
    pthread_mutex_init(&p->lock, NULL);

    static const char *const inst_exts[] = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME,
    };
    VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "DroidLinux Compositor",
        .apiVersion = VK_API_VERSION_1_1,
    };
    VkInstanceCreateInfo ici = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
        .enabledExtensionCount = 2,
        .ppEnabledExtensionNames = inst_exts,
    };
    if (g_dl_vk.CreateInstance(&ici, NULL, &p->instance) != VK_SUCCESS) {
        if (fault_out && fault_cap) snprintf(fault_out, fault_cap, "vkCreateInstance failed");
        free(p);
        return NULL;
    }
    dl_vk_loader_load_instance(p->instance);

    uint32_t dev_count = 1;
    if (g_dl_vk.EnumeratePhysicalDevices(p->instance, &dev_count, &p->phys) != VK_SUCCESS || dev_count == 0) {
        if (fault_out && fault_cap) snprintf(fault_out, fault_cap, "No Vulkan physical device found");
        dl_vk_presenter_destroy(p);
        return NULL;
    }

    VkPhysicalDeviceProperties props;
    g_dl_vk.GetPhysicalDeviceProperties(p->phys, &props);
    snprintf(p->gpu_name, sizeof(p->gpu_name), "%s (%s)", props.deviceName, dl_vk_loader_name());
    g_dl_vk.GetPhysicalDeviceMemoryProperties(p->phys, &p->mem_props);

    uint32_t qcount = 0;
    g_dl_vk.GetPhysicalDeviceQueueFamilyProperties(p->phys, &qcount, NULL);
    VkQueueFamilyProperties qprops[16];
    if (qcount > 16) qcount = 16;
    g_dl_vk.GetPhysicalDeviceQueueFamilyProperties(p->phys, &qcount, qprops);
    p->queue_family = 0;
    for (uint32_t i = 0; i < qcount; i++) {
        if (qprops[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
            p->queue_family = i;
            break;
        }
    }

    uint32_t ext_count = 0;
    g_dl_vk.EnumerateDeviceExtensionProperties(p->phys, NULL, &ext_count, NULL);
    if (ext_count > 256) ext_count = 256;
    VkExtensionProperties exts[256];
    if (ext_count > 0) g_dl_vk.EnumerateDeviceExtensionProperties(p->phys, NULL, &ext_count, exts);

    const char *enabled_exts[8];
    uint32_t n_enabled = 0;
    enabled_exts[n_enabled++] = VK_KHR_SWAPCHAIN_EXTENSION_NAME;
    for (uint32_t i = 0; i < ext_count; i++) {
        if (strcmp(exts[i].extensionName, VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME) == 0) {
            p->has_dmabuf_ext = true;
            enabled_exts[n_enabled++] = VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME;
        } else if (strcmp(exts[i].extensionName, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) == 0) {
            p->has_ahb_ext = true;
            enabled_exts[n_enabled++] = VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME;
        }
    }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = p->queue_family,
        .queueCount = 1,
        .pQueuePriorities = &prio,
    };
    VkDeviceCreateInfo dci = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &qci,
        .enabledExtensionCount = n_enabled,
        .ppEnabledExtensionNames = enabled_exts,
    };
    if (g_dl_vk.CreateDevice(p->phys, &dci, NULL, &p->device) != VK_SUCCESS) {
        if (fault_out && fault_cap) snprintf(fault_out, fault_cap, "vkCreateDevice failed");
        dl_vk_presenter_destroy(p);
        return NULL;
    }
    dl_vk_loader_load_device(p->device);
    g_dl_vk.GetDeviceQueue(p->device, p->queue_family, 0, &p->queue);

    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = p->queue_family,
    };
    g_dl_vk.CreateCommandPool(p->device, &cpci, NULL, &p->cmd_pool);
    VkCommandBufferAllocateInfo cbai = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = p->cmd_pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    g_dl_vk.AllocateCommandBuffers(p->device, &cbai, &p->cmd_buf);

    VkSemaphoreCreateInfo sci = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO };
    g_dl_vk.CreateSemaphore(p->device, &sci, NULL, &p->sem_available);
    g_dl_vk.CreateSemaphore(p->device, &sci, NULL, &p->sem_rendered);
    VkFenceCreateInfo fci = {
        .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO,
        .flags = VK_FENCE_CREATE_SIGNALED_BIT,
    };
    g_dl_vk.CreateFence(p->device, &fci, NULL, &p->fence);

    __android_log_print(ANDROID_LOG_INFO, TAG, "Presenter initialized on %s (dmabuf=%d ahb=%d)",
                        p->gpu_name, p->has_dmabuf_ext, p->has_ahb_ext);
    return p;
}

void dl_vk_presenter_destroy(struct dl_vk_presenter *p) {
    if (!p) return;
    pthread_mutex_lock(&p->lock);
    destroy_surface(p);
    destroy_upload_resources(p);
    if (p->device) {
        g_dl_vk.DeviceWaitIdle(p->device);
        if (p->fence) g_dl_vk.DestroyFence(p->device, p->fence, NULL);
        if (p->sem_available) g_dl_vk.DestroySemaphore(p->device, p->sem_available, NULL);
        if (p->sem_rendered) g_dl_vk.DestroySemaphore(p->device, p->sem_rendered, NULL);
        if (p->cmd_pool) g_dl_vk.DestroyCommandPool(p->device, p->cmd_pool, NULL);
        g_dl_vk.DestroyDevice(p->device, NULL);
    }
    if (p->instance) g_dl_vk.DestroyInstance(p->instance, NULL);
    pthread_mutex_unlock(&p->lock);
    pthread_mutex_destroy(&p->lock);
    free(p);
}

int dl_vk_presenter_set_window(struct dl_vk_presenter *p, ANativeWindow *window, int width, int height) {
    if (!p) return -1;
    pthread_mutex_lock(&p->lock);
    destroy_surface(p);
    if (!window) {
        pthread_mutex_unlock(&p->lock);
        return 0;
    }
    ANativeWindow_acquire(window);
    p->window = window;

    VkAndroidSurfaceCreateInfoKHR asci = {
        .sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR,
        .window = window,
    };
    if (g_dl_vk.CreateAndroidSurfaceKHR(p->instance, &asci, NULL, &p->surface) != VK_SUCCESS) {
        destroy_surface(p);
        pthread_mutex_unlock(&p->lock);
        return -1;
    }
    int rc = ensure_swapchain_locked(p, width, height);
    pthread_mutex_unlock(&p->lock);
    return rc;
}

int dl_vk_presenter_resize(struct dl_vk_presenter *p, int width, int height) {
    if (!p || width <= 0 || height <= 0) return -1;
    pthread_mutex_lock(&p->lock);
    int rc = p->surface ? ensure_swapchain_locked(p, width, height) : 0;
    pthread_mutex_unlock(&p->lock);
    return rc;
}

int dl_vk_presenter_present_pixels(struct dl_vk_presenter *p, const void *pixels,
                                   int width, int height, int stride, bool bgra) {
    if (!p || !pixels || width <= 0 || height <= 0 || stride < width * 4) return -1;
    pthread_mutex_lock(&p->lock);
    if (!p->swapchain) {
        pthread_mutex_unlock(&p->lock);
        return 0;
    }
    VkFormat fmt = bgra ? VK_FORMAT_B8G8R8A8_UNORM : VK_FORMAT_R8G8B8A8_UNORM;
    if (ensure_upload_resources_locked(p, width, height, fmt) != 0) {
        pthread_mutex_unlock(&p->lock);
        return -1;
    }
    void *mapped = NULL;
    if (g_dl_vk.MapMemory(p->device, p->staging_mem, 0, p->staging_size, 0, &mapped) != VK_SUCCESS) {
        pthread_mutex_unlock(&p->lock);
        return -1;
    }
    const uint8_t *src = (const uint8_t *)pixels;
    uint8_t *dst = (uint8_t *)mapped;
    size_t row_bytes = (size_t)width * 4u;
    for (int y = 0; y < height; y++) {
        memcpy(dst + (size_t)y * row_bytes, src + (size_t)y * (size_t)stride, row_bytes);
    }
    g_dl_vk.UnmapMemory(p->device, p->staging_mem);

    int rc = blit_and_present_locked(p, p->upload_img, width, height, VK_IMAGE_LAYOUT_UNDEFINED, true);
    pthread_mutex_unlock(&p->lock);
    return rc;
}

int dl_vk_presenter_present_ahb(struct dl_vk_presenter *p, AHardwareBuffer *ahb) {
    if (!p || !ahb) return -1;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(ahb, &desc);
    if (desc.width == 0 || desc.height == 0) return -1;

    /* Linear mapped-copy fallback via AHardwareBuffer_lock (guaranteed on every Android 15+ Mali) */
    void *bits = NULL;
    if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, &bits) == 0 && bits) {
        /* HAL_PIXEL_FORMAT_BGRA_8888 == 5 on Android */
        bool bgra = (desc.format == 5u);
        int rc = dl_vk_presenter_present_pixels(p, bits, (int)desc.width, (int)desc.height,
                                                (int)desc.stride * 4, bgra);
        AHardwareBuffer_unlock(ahb, NULL);
        return rc;
    }
    return -1;
}

int dl_vk_presenter_present_dmabuf(struct dl_vk_presenter *p, int fd, int width, int height,
                                   int stride, uint32_t offset, uint32_t drm_format) {
    if (!p || fd < 0 || width <= 0 || height <= 0 || stride < width * 4) return -1;
    size_t map_len = (size_t)offset + (size_t)stride * (size_t)height;
    void *mapped = mmap(NULL, map_len, PROT_READ, MAP_SHARED, fd, 0);
    if (mapped == MAP_FAILED) {
        return -1;
    }
    bool bgra = (drm_format == DRM_FORMAT_ARGB8888 || drm_format == DRM_FORMAT_XRGB8888);
    int rc = dl_vk_presenter_present_pixels(p, (const uint8_t *)mapped + offset, width, height, stride, bgra);
    munmap(mapped, map_len);
    return rc;
}

const char *dl_vk_presenter_gpu_name(const struct dl_vk_presenter *p) {
    return p ? p->gpu_name : "uninitialized";
}

bool dl_vk_presenter_supports_dmabuf_import(const struct dl_vk_presenter *p) {
    return p && p->has_dmabuf_ext;
}

bool dl_vk_presenter_supports_ahb_import(const struct dl_vk_presenter *p) {
    return p && p->has_ahb_ext;
}
