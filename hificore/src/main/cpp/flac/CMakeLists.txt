include(FetchContent)
FetchContent_Declare(xiph_flac
    URL https://downloads.xiph.org/releases/flac/flac-1.5.0.tar.xz
    URL_HASH SHA256=f2c1c76592a82ffff8413ba3c4a1299b6c7ab06c734dee03fd88630485c2b920
    TLS_VERIFY ON)

set(BUILD_SHARED_LIBS OFF)
set(BUILD_CXXLIBS OFF)
set(BUILD_PROGRAMS OFF)
set(BUILD_EXAMPLES OFF)
set(BUILD_TESTING OFF)
set(BUILD_DOCS OFF)
set(INSTALL_MANPAGES OFF)
set(WITH_OGG OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
FetchContent_MakeAvailable(xiph_flac)

set(bridge "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../media3/libraries/decoder_flac/src/main/jni")
add_library(flacJNI SHARED "${bridge}/flac_jni.cc" "${bridge}/flac_parser.cc")
target_include_directories(flacJNI PRIVATE "${xiph_flac_SOURCE_DIR}/include")
target_link_libraries(flacJNI PRIVATE FLAC android log)
