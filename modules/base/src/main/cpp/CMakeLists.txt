cmake_minimum_required(VERSION 3.18.1)

project(rive-android VERSION 1.0.0 LANGUAGES CXX)

# Compile detail will be in rive-android/modules/base/.cxx/Debug/<hash>/<ABI>/compile_commands.json
#   e.g: modules/base/.cxx/Debug/4o1b5h48/arm64-v8a/compile_commands.json
set(CMAKE_EXPORT_COMPILE_COMMANDS ON CACHE INTERNAL "")
set(CMAKE_VERBOSE_MAKEFILE ON)

# Find all source files
file(GLOB SOURCES CONFIGURE_DEPENDS
        src/*.cpp
        src/bindings/*.cpp
        src/helpers/*.cpp
        src/models/*.cpp
)

# Create the rive-android library target with the given sources
add_library(rive-android SHARED ${SOURCES})

# JNI discovers these entry points by name, and Rive Runtime Extension libraries
# link against the rive_ffi_* C ABI, but the rest of the native implementation
# is private to librive-android. Limiting the dynamic symbol
# table reduces binary size and prevents unrelated C++ symbols from colliding
# with symbols exported by other libraries in the application.
set(RIVE_ANDROID_VERSION_SCRIPT
        "${CMAKE_CURRENT_SOURCE_DIR}/rive-android.map.txt")
target_link_options(rive-android PRIVATE
        "-Wl,--version-script=${RIVE_ANDROID_VERSION_SCRIPT}"
        -Wl,--no-undefined-version
        # Rive Runtime Extension libraries link against the AnimaScript FFI C ABI
        # exported here. Force the librive.a members that define it (wasm_ffi.cpp
        # or, without the WASM VM, wasm_ffi_stub.cpp, plus wasm_ffi_common.cpp)
        # into the shared library.
        -Wl,--undefined=rive_ffi_register_extension
        -Wl,--undefined=rive_ffi_status_message)
# Relink when only the version script changes.
set_property(TARGET rive-android APPEND PROPERTY
        LINK_DEPENDS "${RIVE_ANDROID_VERSION_SCRIPT}")

# List of static libraries
set(static_libs
        rive
        rive_harfbuzz
        rive_sheenbidi
        rive_yoga
        rive_pls_renderer
)

# Enable C++17
target_compile_features(rive-android PUBLIC cxx_std_17)
target_compile_options(rive-android PRIVATE
        -Wall # Enable all warnings
        -g # Retain debug information for extraction before AGP strips the packaged copy.
        -fno-exceptions # Disable C++ exceptions
        -fno-rtti # Disable C++ RTTI
        $<$<CONFIG:Release>:-Oz>) # Optimize for size with -Oz in release
target_compile_definitions(rive-android PRIVATE
        RIVE_ANDROID=
        YOGA_EXPORT=
        $<$<CONFIG:Debug>:DEBUG>)

# Gradle supplies the Android project root. Also support standalone CMake invocations.
if (NOT DEFINED RIVE_ANDROID_ROOT)
    get_filename_component(RIVE_ANDROID_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
endif ()
# Configure for monorepo vs. rive-android repo
if (EXISTS "${RIVE_ANDROID_ROOT}/submodules/rive-runtime")
    set(RIVE_RUNTIME_DIR "${RIVE_ANDROID_ROOT}/submodules/rive-runtime")
    set(RIVE_SOURCE_ROOT "${RIVE_ANDROID_ROOT}")
else ()
    set(RIVE_RUNTIME_DIR "${RIVE_ANDROID_ROOT}/../runtime")
    set(RIVE_SOURCE_ROOT "${RIVE_ANDROID_ROOT}/../..")
endif ()
get_filename_component(RIVE_SOURCE_ROOT "${RIVE_SOURCE_ROOT}" REALPATH)
# Use repository-relative source paths in published debug information and __FILE__.
target_compile_options(rive-android PRIVATE
        "-ffile-prefix-map=${RIVE_SOURCE_ROOT}=.")
set(ENV{RIVE_SOURCE_ROOT} "${RIVE_SOURCE_ROOT}")
# Pass the resolved runtime directory to the environment for Premake
set(ENV{RIVE_RUNTIME_DIR} "${RIVE_RUNTIME_DIR}")

# These dependency directories are populated by the runtime dependency
# fetch/Premake flow. Resolve by dependency identity so version bumps remain
# centralized in the runtime dependency declarations.
function(find_single_dependency_dir out_var glob_pattern description)
    file(GLOB dependency_dirs CONFIGURE_DEPENDS "${glob_pattern}")
    list(LENGTH dependency_dirs dependency_dir_count)
    if (NOT dependency_dir_count EQUAL 1)
        message(FATAL_ERROR
                "Expected exactly one ${description} dependency directory matching "
                "'${glob_pattern}', but found ${dependency_dir_count}: ${dependency_dirs}")
    endif ()
    list(GET dependency_dirs 0 dependency_dir)
    set(${out_var} "${dependency_dir}" PARENT_SCOPE)
endfunction()

# Add an option to remove miniaudio
# Passed from Gradle with -DWITH_RIVE_AUDIO=ON|OFF
option(WITH_RIVE_AUDIO "Enable Rive audio support" ON)
if (WITH_RIVE_AUDIO)
    # Compile flag picked up by JNI C++
    target_compile_definitions(rive-android PRIVATE
            WITH_RIVE_AUDIO
            MA_NO_RESOURCE_MANAGER)
    # Value for Premake --with_rive_audio
    set(RIVE_AUDIO_ARG "system")
    set(RIVE_OPUS_ARG "--with_rive_opus")
    # Add to the list of static libraries
    list(APPEND static_libs miniaudio rive_opus)
else ()
    # Value for Premake --with_rive_audio
    set(RIVE_AUDIO_ARG "disabled")
endif ()

# Add an option to remove scripting
# Passed from Gradle with -DWITH_SCRIPTING=ON|OFF
option(WITH_SCRIPTING "Enable Rive scripting support" ON)
if (WITH_SCRIPTING)
    # Flag for Premake
    set(RIVE_SCRIPTING_ARG "--with_rive_scripting")
    # Keep JNI translation units ABI-compatible with the static runtime.
    target_compile_definitions(rive-android PRIVATE WITH_RIVE_SCRIPTING
                               WITH_RIVE_SCRIPTING_LUAU)
    # Add to the list of static libraries
    list(APPEND static_libs luau_vm)
endif ()

# Add an option to enable ASAN
# Passed from Gradle with -DENABLE_ASAN=ON|OFF
option(ENABLE_ASAN "Enable Address Sanitizer" OFF)
if (ENABLE_ASAN)
    # Pass to Premake to enable ASAN on librive and its dependencies
    set(RIVE_ASAN_FLAG "--with-asan")

    # Add ASAN flags to rive-android as well
    target_compile_options(rive-android PRIVATE
            -fsanitize=address
            -fno-omit-frame-pointer)
    target_link_options(rive-android PRIVATE
            -fsanitize=address
            -Wl,--export-dynamic
            -Wl,--no-undefined)
endif ()

# Debug/release configuration
message("librive-android build type: ${CMAKE_BUILD_TYPE}")
#[[ CMake adds these flags depending on CMAKE_BUILD_TYPE
    1. Debug: `-O0 -g`
    2. Release: `-O3 -DNDEBUG`
    3. RelWithDebInfo: `-O2 -g -DNDEBUG`
    4. MinSizeRel: `-Os -DNDEBUG`
]]
if (CMAKE_BUILD_TYPE STREQUAL "Debug")
    set(CONFIG "debug")
elseif (CMAKE_BUILD_TYPE STREQUAL "Release" OR
        CMAKE_BUILD_TYPE STREQUAL "RelWithDebInfo" OR
        CMAKE_BUILD_TYPE STREQUAL "MinSizeRel")
    set(CONFIG "release")
endif ()

# Translate Android ABI to Rive architecture
if (CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a")
    set(RIVE_ARCH "arm64")
elseif (CMAKE_ANDROID_ARCH_ABI STREQUAL "armeabi-v7a")
    set(RIVE_ARCH "arm")
elseif (CMAKE_ANDROID_ARCH_ABI STREQUAL "x86_64")
    set(RIVE_ARCH "x64")
elseif (CMAKE_ANDROID_ARCH_ABI STREQUAL "x86")
    set(RIVE_ARCH "x86")
else ()
    message(FATAL_ERROR "Unsupported ABI: ${CMAKE_ANDROID_ARCH_ABI}")
endif ()

# Pass the NDK selected by AGP to Premake.
set(ENV{NDK_PATH} "${ANDROID_NDK}")

# Declare Android's required default features explicitly. Scoping this environment variable to the
# child process prevents build_rive.sh from prepending the same defaults a second time.
set(RIVE_ANDROID_PREMAKE_ARGS "--with_rive_text --with_rive_layout --with_rive_canvas")

# Build the Rive C++ runtime and its dependencies as static .a libs
# Reconfigure when Premake's release debug-information settings change.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
        "${CMAKE_CURRENT_SOURCE_DIR}/premake5_cpp_runtime.lua")
execute_process(
        COMMAND ${CMAKE_COMMAND} -E env "RIVE_PREMAKE_ARGS=${RIVE_ANDROID_PREMAKE_ARGS}" bash ${RIVE_RUNTIME_DIR}/build/build_rive.sh --file=premake5_cpp_runtime.lua android ninja ${CONFIG} ${RIVE_ARCH} --with_vulkan --no-rive-decoders --with_rive_audio=${RIVE_AUDIO_ARG} ${RIVE_OPUS_ARG} ${RIVE_SCRIPTING_ARG} ${RIVE_ASAN_FLAG} -- rive_cpp_runtime
        WORKING_DIRECTORY ${CMAKE_SOURCE_DIR}
        RESULT_VARIABLE SCRIPT_RESULT
        OUTPUT_VARIABLE SCRIPT_OUTPUT
        ECHO_OUTPUT_VARIABLE
)
if (NOT SCRIPT_RESULT EQUAL "0")
    message(FATAL_ERROR "Script returned with error: '${SCRIPT_OUTPUT}' - '${SCRIPT_RESULT}'")
endif ()

find_single_dependency_dir(
        VULKAN_HEADERS_DIR
        "${CMAKE_CURRENT_SOURCE_DIR}/dependencies/KhronosGroup_Vulkan-Headers_*"
        "Vulkan Headers")
find_single_dependency_dir(
        VULKAN_MEMORY_ALLOCATOR_DIR
        "${CMAKE_CURRENT_SOURCE_DIR}/dependencies/GPUOpen-LibrariesAndSDKs_VulkanMemoryAllocator_*"
        "Vulkan Memory Allocator")

# Add header files
target_include_directories(rive-android PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
        ${RIVE_RUNTIME_DIR}/include
        ${RIVE_RUNTIME_DIR}/renderer/include
        ${RIVE_RUNTIME_DIR}/decoders/include
        ${RIVE_RUNTIME_DIR}/renderer/src
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/include
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src
        ${VULKAN_HEADERS_DIR}/include
        ${VULKAN_MEMORY_ALLOCATOR_DIR}/include)

target_compile_definitions(rive-android PRIVATE
        RIVE_VULKAN
        VK_NO_PROTOTYPES
        VMA_STATIC_VULKAN_FUNCTIONS=0
        VMA_DYNAMIC_VULKAN_FUNCTIONS=1)

# Must match what --with_rive_canvas and --with_vulkan set in the renderer
# Premake for android, or the shared deferred host headers change layout
# between the static libs and these JNI translation units.
target_compile_definitions(rive-android PRIVATE
        RIVE_CANVAS
        RIVE_ORE
        ORE_BACKEND_GL
        ORE_BACKEND_VK)

target_sources(rive-android PRIVATE
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_debug_callbacks.cpp
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_device.cpp
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_frame_synchronizer.cpp
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_headless_frame_synchronizer.cpp
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_instance.cpp
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_library.cpp
        ${RIVE_RUNTIME_DIR}/renderer/rive_vk_bootstrap/src/vulkan_swapchain.cpp)

# Link each static library
foreach (X IN LISTS static_libs)
    set(LIB_TARGET "${X}-lib")
    add_library(${LIB_TARGET} STATIC IMPORTED)
    # Find the .a outputs from Premake
    set_target_properties(${LIB_TARGET}
            PROPERTIES IMPORTED_LOCATION
            ${CMAKE_CURRENT_SOURCE_DIR}/out/android_${RIVE_ARCH}_${CONFIG}/lib${X}.a
    )
    # Link
    target_link_libraries(rive-android ${LIB_TARGET})
endforeach ()
# Android below API 29 cannot load ELF TLS, and LTO code generation here does
# not inherit the emulated TLS default the static libs were built with.
target_link_options(rive-android PRIVATE -Wl,--plugin-opt=-emulated-tls)

# Find additional libraries
find_library(log-lib log)
find_library(android-lib android)
find_library(dl-lib dl)
find_library(egl-lib EGL)
find_library(gles-lib GLESv3)

# Link additional libraries
target_link_libraries(rive-android
        ${log-lib}
        ${android-lib}
        ${dl-lib}
        ${egl-lib}
        ${gles-lib}
        jnigraphics
)
