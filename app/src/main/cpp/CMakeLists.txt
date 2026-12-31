# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782
# Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck), Copyright (C) 2026 DroidDeck contributors.

cmake_minimum_required(VERSION 3.22.1)
project(droidlinux_m1 C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -Wall -Wextra -Wno-unused-function -Wimplicit-function-declaration")

# Enforce 16 KiB ELF page alignment across every Android 15-17 arm64-v8a binary.
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")
set(CMAKE_EXE_LINKER_FLAGS "${CMAKE_EXE_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

# ---------------------------------------------------------------------------
# 1. libddexec.so — Freestanding static PIE ELF loader (targetSdk >= 29 noexec bypass)
#    Packaged in jniLibs/arm64-v8a/ so Android extracts it to nativeLibraryDir,
#    where execve() is permitted by SELinux.
# ---------------------------------------------------------------------------
add_library(ddexec SHARED ddexec/ddexec.c)
target_compile_options(ddexec PRIVATE
    -O2
    -ffreestanding
    -fno-builtin
    -fno-stack-protector
    -fno-asynchronous-unwind-tables
)
target_link_options(ddexec PRIVATE
    -nostdlib
    -Wl,-e,_start
    -Wl,-z,noexecstack
    -Wl,--no-undefined
    -Wl,-Bsymbolic
    -Wl,-z,max-page-size=16384
)

# ---------------------------------------------------------------------------
# 2. libddwatchdog.so — Orphan guest-worker reaper executable packaged as .so
# ---------------------------------------------------------------------------
add_executable(ddwatchdog watchdog/ddwatchdog.c)
set_target_properties(ddwatchdog PROPERTIES
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
    OUTPUT_NAME "ddwatchdog"
    PREFIX "lib"
    SUFFIX ".so"
)
target_compile_options(ddwatchdog PRIVATE -O2 -Wall -Wextra)
target_link_options(ddwatchdog PRIVATE -Wl,-z,noexecstack -Wl,-z,max-page-size=16384)

# ---------------------------------------------------------------------------
# 3. libtermux.so — 16 KiB-aligned PTY JNI bridge for com.termux.terminal.JNI
#    Replaces the pre-Android-15 4 KiB-aligned .so inside terminal-view AAR.
# ---------------------------------------------------------------------------
add_library(termux SHARED termux/termux.c)
target_link_options(termux PRIVATE -Wl,-z,noexecstack -Wl,-z,max-page-size=16384)

# ---------------------------------------------------------------------------
# 4. libdlthreads.so — Process signal & CPU affinity helper for GuestWorker
# ---------------------------------------------------------------------------
add_library(dlthreads SHARED threads/dlthreads.c)
target_link_options(dlthreads PRIVATE -Wl,-z,noexecstack -Wl,-z,max-page-size=16384)
