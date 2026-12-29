cmake_minimum_required(VERSION 3.22)
project(voiceread_director LANGUAGES C CXX)
include(FetchContent)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
foreach(opt LLAMA_BUILD_COMMON LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS LLAMA_BUILD_EXAMPLES
        LLAMA_BUILD_SERVER LLAMA_CURL GGML_NATIVE GGML_OPENMP GGML_METAL GGML_ACCELERATE
        GGML_LLAMAFILE GGML_BLAS GGML_BACKEND_DL GGML_CCACHE)
    set(${opt} OFF CACHE BOOL "" FORCE)
endforeach()
if(MSVC)
    set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
    add_compile_options(/utf-8)
endif()
FetchContent_Declare(llama
    URL https://codeload.github.com/ggml-org/llama.cpp/tar.gz/refs/tags/b6500
    URL_HASH SHA256=f2a188b194f25178460eecda7a7619b34d0b53421588faa2e6f0287a96674f28)
FetchContent_MakeAvailable(llama)
add_library(voiceread_director SHARED director.cpp)
target_compile_features(voiceread_director PRIVATE cxx_std_17)
target_link_libraries(voiceread_director PRIVATE llama)
if(ANDROID)
    # The speech engine has a different ggml revision. Do not export this copy.
    target_link_libraries(voiceread_director PRIVATE log)
    target_link_options(voiceread_director PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
else()
    find_package(JNI REQUIRED)
    target_include_directories(voiceread_director PRIVATE ${JNI_INCLUDE_DIRS})
endif()
