cmake_minimum_required(VERSION 3.22.1)
project(faceid_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(faceid_native SHARED
        yuv_warp.cpp     # the algorithm: pure C++17, no JNI
        jni_bridge.cpp)  # JNI glue only

target_compile_options(faceid_native PRIVATE
        -Wall -Wextra -Werror
        # -O3 even in debug builds: the demo's HUD reports preprocessing time, which should
        # reflect optimised code. Unoptimised debug builds would mislead.
        -O3
        # NOT -ffast-math: it allows the compiler to assume no NaN/Inf (folding the isfinite()
        # input validation in yuv_warp.cpp to `true`) and to reassociate float math, which
        # would make the native output drift from the Kotlin oracle the tests compare against.
        # The pass is far too cheap for those few percent to matter.
        -fno-exceptions -fno-rtti
        # Hide every symbol by default; only JNI_OnLoad is exported (JNIEXPORT). Smaller
        # dynamic symbol table, faster load, and no accidental clashes with a host app's
        # own native libraries.
        -fvisibility=hidden
        -fvisibility-inlines-hidden)

target_link_libraries(faceid_native PRIVATE log)

target_link_options(faceid_native PRIVATE
        # Android 15+ devices may use 16 KB memory pages; a .so whose LOAD segments are only
        # 4 KB aligned fails to load there, and Play requires 16 KB support for new apps
        # targeting Android 15+. NDK r28+ does this by default, r27 needs it explicitly.
        "-Wl,-z,max-page-size=16384"
        # Drop unused sections and strip symbols we do not export.
        "-Wl,--gc-sections"
        "-Wl,--exclude-libs,ALL")
