cmake_minimum_required(VERSION 3.22)
project(ysmu_physics LANGUAGES CXX)
if(ANDROID)
    # The NDK sysroot supplies the target jni.h. Never include a desktop JDK's platform-specific jni_md.h.
    if(NOT CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a")
        message(FATAL_ERROR "The Android physics resource targets arm64-v8a")
    endif()
else()
    find_package(JNI REQUIRED)
endif()
set(src "${CMAKE_CURRENT_SOURCE_DIR}/../tmp")
set(mod "${src}/YesSteveModel-Native-dev/modules")
set(ylt "${src}/yalantinglibs-0.6.1/include")
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(MSVC)
    add_compile_options(/utf-8 /bigobj /permissive- /Zc:__cplusplus)
    set(CMAKE_MSVC_RUNTIME_LIBRARY MultiThreaded)
endif()
# Match third-party/jolt/conandata.yml. The isolated DLL uses Jolt's default allocator.
foreach(option JPH_BUILD_SHARED_LIBS DOUBLE_PRECISION DEBUG_RENDERER_IN_DISTRIBUTION PROFILER_IN_DISTRIBUTION
        OVERRIDE_CXX_FLAGS INTERPROCEDURAL_OPTIMIZATION FLOATING_POINT_EXCEPTIONS_ENABLED
        ENABLE_ALL_WARNINGS GENERATE_DEBUG_SYMBOLS USE_SSE4_1 USE_SSE4_2 USE_AVX USE_AVX2 USE_AVX512
        USE_LZCNT USE_TZCNT USE_F16C USE_FMADD DEBUG_RENDERER_IN_DEBUG_AND_RELEASE
        PROFILER_IN_DEBUG_AND_RELEASE ENABLE_OBJECT_STREAM JPH_USE_DX12 JPH_USE_VK JPH_USE_MTL
        JPH_USE_CPU_COMPUTE TARGET_UNIT_TESTS TARGET_HELLO_WORLD TARGET_PERFORMANCE_TEST TARGET_SAMPLES TARGET_VIEWER)
    set(${option} OFF CACHE BOOL "" FORCE)
endforeach()
set(CPP_EXCEPTIONS_ENABLED ON CACHE BOOL "" FORCE)
add_subdirectory("${src}/JoltPhysics-5.7.0/Build" jolt EXCLUDE_FROM_ALL)
add_library(ysmu_physics SHARED bridge.cc compiled_spec.cc
    "${mod}/physics/src/asset.cc" "${mod}/physics/src/parameters.cc" "${mod}/physics/src/debug.cc"
    "${mod}/physics/src/joints.cc" "${mod}/physics/src/world.cc")
set_target_properties(ysmu_physics PROPERTIES CXX_STANDARD 23 CXX_STANDARD_REQUIRED ON
    CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
# modules/lib-jni/CMakeLists.txt:69-76 hides implementation symbols. This bridge exports JNI names
# directly, unlike the upstream RegisterNatives entry point. Keep the static solver private as well.
if(ANDROID OR CMAKE_SYSTEM_NAME STREQUAL "Linux")
    target_link_options(ysmu_physics PRIVATE -Wl,--exclude-libs,ALL -Wl,-z,defs)
elseif(APPLE)
    set_target_properties(Jolt PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
endif()
target_include_directories(ysmu_physics PRIVATE ${JNI_INCLUDE_DIRS} "${mod}/core/src" "${mod}/physics/include"
    "${mod}/proto/include" "${ylt}" "${ylt}/ylt/thirdparty" "${ylt}/ylt/standalone")
target_link_libraries(ysmu_physics PRIVATE Jolt)
