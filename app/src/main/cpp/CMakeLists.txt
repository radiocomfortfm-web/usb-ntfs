cmake_minimum_required(VERSION 3.22.1)
project(ntfsbridge C CXX)

include(FetchContent)
FetchContent_Declare(
    ntfs3g
    GIT_REPOSITORY https://github.com/tuxera/ntfs-3g.git
    GIT_TAG 2022.10.3
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(ntfs3g)

file(GLOB NTFS3G_SRCS "${ntfs3g_SOURCE_DIR}/libntfs-3g/*.c")
list(FILTER NTFS3G_SRCS EXCLUDE REGEX ".*(win32_io|unix_io)\\.c$")

add_library(ntfsbridge SHARED
    ntfs_jni.cpp
    ${NTFS3G_SRCS}
)

target_include_directories(ntfsbridge PRIVATE
    "${ntfs3g_SOURCE_DIR}/include/ntfs-3g"
)

target_compile_definitions(ntfsbridge PRIVATE
    HAVE_CONFIG_H=0
    PACKAGE_VERSION="2022.10.3"
    _FILE_OFFSET_BITS=64
)

target_link_libraries(ntfsbridge log)
