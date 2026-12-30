# DroidLinux streamlined in-process C Wayland compositor (libdroidlinuxwayland.so).
# Inspired by DroidDeck app/src/main/cpp/waylandcomp/ (GPL-3.0), stripped of VR/XR/framegen/HDR.

add_subdirectory(wayland-server)

add_library(droidlinuxwayland SHARED
    src/vk_loader.c
    src/vk_present.c
    src/compositor.c
    src/waylandcomp_jni.c
    generated/xdg-shell-protocol.c
    generated/linux-dmabuf-v1-protocol.c
    generated/wayland-android-protocol.c
    generated/viewporter-protocol.c
    generated/presentation-time-protocol.c
    generated/pointer-constraints-unstable-v1-protocol.c
    generated/relative-pointer-unstable-v1-protocol.c
    generated/wlr-data-control-unstable-v1-protocol.c
    generated/text-input-unstable-v3-protocol.c
    generated/xdg-toplevel-icon-v1-protocol.c
    generated/single-pixel-buffer-v1-protocol.c
)

target_compile_options(droidlinuxwayland PRIVATE
    -O2 -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers
)

target_include_directories(droidlinuxwayland PRIVATE
    generated
    prebuilt/include
    src
)

target_link_options(droidlinuxwayland PRIVATE
    -Wl,-z,noexecstack
    -Wl,-z,max-page-size=16384
)

target_link_libraries(droidlinuxwayland PRIVATE
    wayland-server
    dl
    log
    android
    nativewindow
)
