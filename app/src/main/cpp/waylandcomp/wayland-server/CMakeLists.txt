# Build libffi (static) and wayland-server (shared, 16 KiB aligned) from pinned upstream sources.
# Adapted from DroidDeck app/src/main/cpp/waylandcomp/wayland-server/CMakeLists.txt (GPL-3.0 / MIT).
include(FetchContent)

FetchContent_Declare(wayland
    GIT_REPOSITORY https://gitlab.freedesktop.org/wayland/wayland.git
    GIT_TAG 87cc8a8728a923fc57938faa81ba0e74f34ecdc7
    GIT_PROGRESS TRUE
)
FetchContent_Declare(libffi
    GIT_REPOSITORY https://github.com/libffi/libffi.git
    GIT_TAG e2eda0cf72a0598b44278cc91860ea402273fa29
    GIT_PROGRESS TRUE
)
FetchContent_MakeAvailable(wayland libffi)

set(VERSION 3.5.2)
set(TARGET AARCH64)
set(HAVE_LONG_DOUBLE 1)
set(FFI_EXEC_TRAMPOLINE_TABLE 0)
set(FFI_VERSION_STRING 3.5.2)
set(FFI_VERSION_NUMBER 30502)

configure_file(${libffi_SOURCE_DIR}/include/ffi.h.in ${CMAKE_CURRENT_BINARY_DIR}/ffi/ffi.h @ONLY)
configure_file(${libffi_SOURCE_DIR}/src/aarch64/ffitarget.h ${CMAKE_CURRENT_BINARY_DIR}/ffi/ffitarget.h COPYONLY)
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/ffi/fficonfig.h
"#define HAVE_ALLOCA_H 1
#define HAVE_AS_CFI_PSEUDO_OP 1
#define HAVE_HIDDEN_VISIBILITY_ATTRIBUTE 1
#define HAVE_MEMCPY 1
#define HAVE_MMAP 1
#define HAVE_MMAP_ANON 1
#define HAVE_MMAP_DEV_ZERO 1
#define STDC_HEADERS 1
#define SIZEOF_DOUBLE 8
#define SIZEOF_LONG_DOUBLE 16
#define SIZEOF_SIZE_T 8
#define EH_FRAME_FLAGS \"a\"
#ifdef LIBFFI_ASM
#define FFI_HIDDEN(name) .hidden name
#else
#define FFI_HIDDEN __attribute__((visibility(\"hidden\")))
#endif
")
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/config/config.h "")
file(MAKE_DIRECTORY ${CMAKE_CURRENT_BINARY_DIR}/config/src)

enable_language(ASM)

add_library(ffi_static STATIC
    ${libffi_SOURCE_DIR}/src/prep_cif.c
    ${libffi_SOURCE_DIR}/src/types.c
    ${libffi_SOURCE_DIR}/src/raw_api.c
    ${libffi_SOURCE_DIR}/src/java_raw_api.c
    ${libffi_SOURCE_DIR}/src/closures.c
    ${libffi_SOURCE_DIR}/src/tramp.c
    ${libffi_SOURCE_DIR}/src/aarch64/ffi.c
    ${libffi_SOURCE_DIR}/src/aarch64/sysv.S
)
target_compile_definitions(ffi_static PRIVATE HAVE_CONFIG_H)
target_compile_options(ffi_static PRIVATE -fPIC -Wno-unused-parameter -Wno-sign-compare)
target_include_directories(ffi_static PUBLIC
    ${CMAKE_CURRENT_BINARY_DIR}/ffi
    ${libffi_SOURCE_DIR}/include
    ${libffi_SOURCE_DIR}/src/aarch64
)

add_library(wayland-server SHARED
    ../generated/wayland-protocol.c
    ${wayland_SOURCE_DIR}/src/connection.c
    ${wayland_SOURCE_DIR}/src/event-loop.c
    ${wayland_SOURCE_DIR}/src/wayland-os.c
    ${wayland_SOURCE_DIR}/src/wayland-server.c
    ${wayland_SOURCE_DIR}/src/wayland-shm.c
    ${wayland_SOURCE_DIR}/src/wayland-util.c
)
target_compile_definitions(wayland-server PRIVATE
    _POSIX_C_SOURCE=200809L
    HAVE_ACCEPT4
    HAVE_GETTID
    HAVE_XUCRED_CR_PID=0
    HAVE_BROKEN_MSG_CMSG_CLOEXEC=0
)
target_compile_options(wayland-server PRIVATE -std=gnu99 -fvisibility=hidden -Wno-unused-parameter)
target_include_directories(wayland-server PRIVATE
    ${CMAKE_CURRENT_BINARY_DIR}/config
    ${CMAKE_CURRENT_BINARY_DIR}/config/src
    ${CMAKE_CURRENT_BINARY_DIR}/ffi
    ../prebuilt/include
    ${wayland_SOURCE_DIR}
    ${wayland_SOURCE_DIR}/src
)
target_link_options(wayland-server PRIVATE -Wl,-z,max-page-size=16384 -Wl,--pack-dyn-relocs=none)
target_link_libraries(wayland-server PRIVATE ffi_static)
