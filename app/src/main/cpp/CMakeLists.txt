cmake_minimum_required(VERSION 3.22.1)
project(proxitap_audio LANGUAGES C CXX)

# Disable Opus extras before adding subdirectory
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_DISABLE_INTRINSICS OFF CACHE BOOL "" FORCE)
set(OPUS_ENABLE_FLOAT_API ON CACHE BOOL "" FORCE)
set(OPUS_FIXED_POINT OFF CACHE BOOL "" FORCE)

add_subdirectory(opus EXCLUDE_FROM_ALL)

find_package(oboe REQUIRED CONFIG)

add_library(proxitap_audio SHARED
    opus_jni.cpp
    oboe_player.cpp
)

target_include_directories(proxitap_audio PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/opus/include
)

target_compile_features(proxitap_audio PRIVATE cxx_std_17)

target_link_libraries(proxitap_audio PRIVATE
    opus
    oboe::oboe
    log
    android
)

# Enforce 16-KB ELF LOAD segment alignment for Android 16 / Google Play
target_link_options(proxitap_audio PRIVATE "-Wl,-z,max-page-size=16384")
