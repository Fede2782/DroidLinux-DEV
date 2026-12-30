cmake_minimum_required(VERSION 3.22.1)

add_library(droidlinuxcam SHARED
    cam_bridge.c
)

target_include_directories(droidlinuxcam PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_options(droidlinuxcam PRIVATE
    -O2 -Wall -Wextra -Wno-unused-parameter
)

target_link_options(droidlinuxcam PRIVATE
    -Wl,-z,max-page-size=16384
)

target_link_libraries(droidlinuxcam PRIVATE
    log
)
