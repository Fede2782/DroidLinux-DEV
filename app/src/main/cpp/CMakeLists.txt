cmake_minimum_required(VERSION 3.22.1)
project(droidlinux C CXX)

set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -Wno-unused-function -Wimplicit-function-declaration")

# 16 KiB ELF page alignment is mandatory for all arm64-v8a binaries on Android 15+/17.
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")
set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

# Host Vulkan/GPU/DDK hardware probe library (adapted from DroidDeck deviceinfo/vkinfo.c).
add_library(deviceinfo SHARED deviceinfo/vkinfo.c)
target_link_libraries(deviceinfo dl)
