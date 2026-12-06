cmake_minimum_required(VERSION 3.22.1)
project(upscaler CXX)
# Android debug builds are unoptimized by default; our own code should run fast.
set(CMAKE_CXX_FLAGS_DEBUG "-O3")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -ffast-math")
# Unzip the ncnn "android-vulkan" release into this folder and rename it to "ncnn"
set(ncnn_DIR ${CMAKE_SOURCE_DIR}/ncnn/${ANDROID_ABI}/lib/cmake/ncnn)
find_package(ncnn REQUIRED)
add_library(upscaler SHARED upscaler.cpp)
target_link_libraries(upscaler ncnn android jnigraphics log)
