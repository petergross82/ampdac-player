# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html.
# For more examples on how to use CMake, see https://github.com/android/ndk-samples.

# Sets the minimum CMake version required for this project.
cmake_minimum_required(VERSION 3.22.1)

# Declares the project name. The project name can be accessed via ${ PROJECT_NAME},
# Since this is the top level CMakeLists.txt, the project name is also accessible
# with ${CMAKE_PROJECT_NAME} (both CMake variables are in-sync within the top level
# build script scope).
project("hificore")

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED YES)

# Creates and names a library, sets it as either STATIC
# or SHARED, and provides the relative paths to its source code.
# You can define multiple libraries, and CMake builds them for you.
# Gradle automatically packages shared libraries with your APK.
#
# In this top level CMakeLists.txt, ${CMAKE_PROJECT_NAME} is used to define
# the target library name; in the sub-module's CMakeLists.txt, ${PROJECT_NAME}
# is preferred for the same purpose.
#
# In order to load a library into your app from Java/Kotlin, you must call
# System.loadLibrary() and pass the name of the library defined here;
# for GameActivity/NativeActivity derived applications, the same library name must be
# used in the AndroidManifest.xml file.
add_library(${CMAKE_PROJECT_NAME} SHARED
        # List C/C++ source files with relative paths to this CMakeLists.txt.
        gramophone.cpp
		android_linker_ns.cpp
		NativeTrack.cpp
		compressor/dynamic_range_compression.cpp
		streaming.cpp
		ampdac_jni.cpp
		libampdac/src/ampdac.cpp
		libampdac/src/ampdac_kernel.cpp
		libampdac/native/decoder_to_ring_bridge.cpp
		libampdac/native/dop_formatter.cpp
		libampdac/native/dsd_playback_manager.cpp
		libampdac/native/libusb_event_thread.cpp
		libampdac/native/native_dsd_formatter.cpp
		libampdac/native/pcm_wire_formatter.cpp
		libampdac/native/spsc_ring_buffer.cpp
		libampdac/native/uac2_clock_control.cpp
		libampdac/native/uac2_descriptor_parser.cpp
		libampdac/native/uac2_dsd_detector.cpp
		libampdac/native/uac2_feature_volume.cpp
		libampdac/native/usb_device_controller.cpp
		libampdac/native/usb_iso_transfer_pool.cpp
		libampdac/native/usb_playback_state.cpp
		libampdac/native/usb_producer_coordinator.cpp
		libampdac/native/usb_session_transport.cpp
		libampdac/native/usb_teardown.cpp
		libusb/async_transfer.c
		libusb/async_usb_thread.c
		libusb/libusb_device_descriptor.c
		libusb/libusb_error_enum.c
		libusb/logging.c
		libusb/usb_configuration.c
		libusb/usb_device.c
		libusb/usb_interface.c
		libusb/usb_manager.c)

find_package(dlfunc)
set(LIBUSB_INSTALL_TARGETS OFF)
add_subdirectory(libusb-cmake)

# Media3 ships the Java FLAC decoder and JNI bridge, but doesn't build the
# latter without a separate checkout of libFLAC. Keep media3 unmodified and
# build the bridge against a pinned Xiph release for each app ABI.
if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../../../../media3/libraries/decoder_flac/src/main/jni/libflac")
    add_subdirectory(flac)
endif()

# Specifies libraries CMake should link to your target library. You
# can link libraries from various origins, such as libraries defined in this
# build script, prebuilt third-party libraries, or Android system libraries.
# glibc_baseline.h lives in compat/. The rest of that directory shadows NDK
# headers (jni.h, android/log.h), so only this one header is visible.
set(AMPDAC_GLIBC_INCLUDE ${CMAKE_CURRENT_BINARY_DIR}/ampdac-glibc)
file(MAKE_DIRECTORY ${AMPDAC_GLIBC_INCLUDE})
file(COPY ${CMAKE_CURRENT_SOURCE_DIR}/libampdac/compat/glibc_baseline.h
        DESTINATION ${AMPDAC_GLIBC_INCLUDE})

target_include_directories(${CMAKE_PROJECT_NAME} PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/ampdac_usb
        ${CMAKE_CURRENT_SOURCE_DIR}/libampdac/include
        ${CMAKE_CURRENT_SOURCE_DIR}/libampdac/native
        ${CMAKE_CURRENT_SOURCE_DIR}/libampdac/src
        ${AMPDAC_GLIBC_INCLUDE})

target_link_libraries(${CMAKE_PROJECT_NAME}
        # List libraries link to the target library
        log
        dlfunc::dlfunc
		usb-1.0)

target_compile_options(${CMAKE_PROJECT_NAME} PRIVATE -fvisibility=hidden -fomit-frame-pointer -fno-unroll-loops -Xclang -fmerge-functions)

add_custom_command(TARGET ${CMAKE_PROJECT_NAME}
        POST_BUILD
        COMMAND ${CMAKE_OBJCOPY} --remove-section .comment --remove-section .note.gnu.build-id $<TARGET_FILE:${CMAKE_PROJECT_NAME}>
        VERBATIM
)