cmake_minimum_required(VERSION 3.22.1)
project("hasper")

# LVGL configuration
set(LV_CONF_PATH ${CMAKE_CURRENT_SOURCE_DIR}/lv_conf.h)
add_definitions(-DLV_CONF_INCLUDE_SIMPLE)
add_definitions(-DLV_LVGL_H_INCLUDE_SIMPLE)

# Collect LVGL sources
file(GLOB_RECURSE LVGL_SOURCES
    ${CMAKE_CURRENT_SOURCE_DIR}/lvgl/src/*.c
)

# Custom font sources
file(GLOB FONT_SOURCES CONFIGURE_DEPENDS
    ${CMAKE_CURRENT_SOURCE_DIR}/fonts/*.c
)

# Our sources
set(HASPER_SOURCES
    jni_bridge.cpp
    lv_android_disp.c
    lv_android_indev.c
)

add_library(hasper SHARED
    ${HASPER_SOURCES}
    ${LVGL_SOURCES}
    ${FONT_SOURCES}
)

target_include_directories(hasper PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/lvgl
    ${CMAKE_CURRENT_SOURCE_DIR}/lvgl/src
    ${CMAKE_CURRENT_SOURCE_DIR}/fonts
)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)
find_library(android-lib android)

target_link_libraries(hasper
    ${log-lib}
    ${jnigraphics-lib}
    ${android-lib}
)

# Google Play requires native libraries to be built with 16KB memory page
# size alignment (Pixel 8 and newer ship with 16KB pages). NDK 27+ does
# this by default for arm64 but being explicit is defensive against
# toolchain quirks. Without this flag, Play rejects the upload with
# "Your app does not support 16 KB memory page sizes."
target_link_options(hasper PRIVATE "-Wl,-z,max-page-size=16384")
