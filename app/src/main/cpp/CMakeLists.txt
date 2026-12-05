cmake_minimum_required(VERSION 3.22.1)
project(upscaler CXX)
# Unzip the ncnn "android-vulkan" release into this folder and rename it to "ncnn"
set(ncnn_DIR ${CMAKE_SOURCE_DIR}/ncnn/${ANDROID_ABI}/lib/cmake/ncnn)
find_package(ncnn REQUIRED)
add_library(upscaler SHARED upscaler.cpp)
target_link_libraries(upscaler ncnn android jnigraphics log)
