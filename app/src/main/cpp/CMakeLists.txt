cmake_minimum_required(VERSION 3.22.1)
project(droidlinux C CXX)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -Wno-unused-function -Wimplicit-function-declaration")

# 16 KiB ELF page alignment is mandatory for all arm64-v8a binaries on Android 15+/17.
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")
set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

# Host Vulkan/GPU/DDK hardware probe library (adapted from DroidDeck deviceinfo/vkinfo.c).
add_library(deviceinfo SHARED deviceinfo/vkinfo.c)
target_link_libraries(deviceinfo dl)

# Thread signal/affinity JNI helper for GuestWorkers (signal 36 SIG_IGN, CPU affinity).
add_library(sighelper SHARED sighelper/sighelper.c)
target_link_libraries(sighelper log)

# Freestanding static PIE ELF loader packaged as a library to bypass Android targetSdk >= 29 noexec.
# Adapted from DroidDeck app/src/main/cpp/ddexec/ddexec.c (GPL-3.0).
add_library(ddexec SHARED ddexec/ddexec.c)
target_compile_options(ddexec PRIVATE
    -O2 -ffreestanding -fno-builtin -fno-stack-protector -fno-asynchronous-unwind-tables)
target_link_options(ddexec PRIVATE
    -nostdlib -Wl,-e,_start -Wl,-z,noexecstack -Wl,--no-undefined -Wl,-Bsymbolic
    -Wl,-z,max-page-size=16384)

# Orphan guest-process watchdog packaged as an executable library in jniLibs.
# Adapted from DroidDeck app/src/main/cpp/watchdog/ddwatchdog.c (GPL-3.0).
add_executable(ddwatchdog watchdog/ddwatchdog.c)
set_target_properties(ddwatchdog PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "ddwatchdog"
    PREFIX "lib"
    SUFFIX ".so"
)
target_compile_options(ddwatchdog PRIVATE -O2 -Wall -Wextra)
target_link_options(ddwatchdog PRIVATE -Wl,-z,noexecstack -Wl,-z,max-page-size=16384)

# Streamlined in-process Wayland compositor + Vulkan presenter (libdroidlinuxwayland.so).
add_subdirectory(waylandcomp)

# Internal camera bridge (memfd triple-buffered ring, SCM_RIGHTS Unix socket, YUV_420_888 converter).
add_subdirectory(camera)
