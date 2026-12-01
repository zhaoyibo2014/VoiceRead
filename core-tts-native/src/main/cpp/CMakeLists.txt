cmake_minimum_required(VERSION 3.22.1)
project(qwentts_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

get_filename_component(QWENTTS_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/qwentts.cpp" ABSOLUTE)
get_filename_component(VULKAN_DEPS_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/vulkan-deps" ABSOLUTE)
set(GGML_SOURCE_DIR "${QWENTTS_ROOT}/ggml")

# 自动生成 version.h
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/version.h" "#pragma once\n#define QWEN_VERSION \"voiceread-android-arm64-i8mm-repack-lf\"\n")

# 关闭桌面专用选项与易崩溃的 Adreno Vulkan 路径，启用 ARM64 i8mm + CPU_REPACK + LLAMAFILE (FP16/F32 GEMM) 满血大核加速
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
set(GGML_CPU_REPACK ON CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)

# 配置 NDK 27 内置 glslc / libvulkan.so / SPIRV-Headers 以及 Vulkan-Hpp v1.3.275
if(GGML_VULKAN AND ANDROID)
    set(_HOST_TAG "darwin-x86_64")
    if(CMAKE_HOST_SYSTEM_NAME STREQUAL "Linux")
        set(_HOST_TAG "linux-x86_64")
    endif()
    set(Vulkan_GLSLC_EXECUTABLE "${ANDROID_NDK}/shader-tools/${_HOST_TAG}/glslc" CACHE FILEPATH "" FORCE)
    set(Vulkan_INCLUDE_DIR "${ANDROID_NDK}/toolchains/llvm/prebuilt/${_HOST_TAG}/sysroot/usr/include" CACHE PATH "" FORCE)
    set(Vulkan_LIBRARY "${ANDROID_NDK}/toolchains/llvm/prebuilt/${_HOST_TAG}/sysroot/usr/lib/aarch64-linux-android/29/libvulkan.so" CACHE FILEPATH "" FORCE)
    set(SPIRV-Headers_DIR "${VULKAN_DEPS_ROOT}/cmake/SPIRV-Headers" CACHE PATH "" FORCE)
    include_directories(SYSTEM
        "${VULKAN_DEPS_ROOT}/Vulkan-Hpp"
        "${ANDROID_NDK}/sources/third_party/shaderc/third_party/spirv-tools/external/spirv-headers/include"
    )
endif()

add_compile_definitions(GGML_MAX_NAME=128 QWEN_STATIC)
add_subdirectory("${GGML_SOURCE_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/ggml")

add_library(qwentts_jni SHARED
    qwentts_jni.cpp
    "${QWENTTS_ROOT}/src/qwen.cpp"
    "${QWENTTS_ROOT}/src/pipeline-tts.cpp"
    "${QWENTTS_ROOT}/src/pipeline-codec.cpp"
)

target_include_directories(qwentts_jni PRIVATE
    "${QWENTTS_ROOT}/src"
    "${QWENTTS_ROOT}"
    "${GGML_SOURCE_DIR}/include"
    "${CMAKE_CURRENT_BINARY_DIR}"
)

target_compile_options(qwentts_jni PRIVATE
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wno-unused-parameter
    -Wno-unused-function
    -Wno-sign-conversion
)

target_link_options(qwentts_jni PRIVATE
    -Wl,--gc-sections
    -Wl,--exclude-libs,ALL
)

find_library(LOG_LIB log)

target_link_libraries(qwentts_jni PRIVATE
    ggml
    ${LOG_LIB}
)

if(TARGET ggml-base)
    target_link_libraries(qwentts_jni PRIVATE ggml-base)
endif()
if(TARGET ggml-cpu)
    target_link_libraries(qwentts_jni PRIVATE ggml-cpu)
endif()
if(TARGET ggml-vulkan)
    target_link_libraries(qwentts_jni PRIVATE ggml-vulkan)
endif()
