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
    PACKAGE_VERSION="2022.10.3"
    _FILE_OFFSET_BITS=64
    HAVE_ENDIAN_H=1
    HAVE_SYS_TYPES_H=1
    HAVE_SYS_STAT_H=1
    HAVE_STDLIB_H=1
    HAVE_STDIO_H=1
    HAVE_STRING_H=1
    HAVE_UNISTD_H=1
    HAVE_FCNTL_H=1
    HAVE_ERRNO_H=1
    HAVE_TIME_H=1
    HAVE_LIMITS_H=1
    HAVE_STDINT_H=1
    HAVE_STDBOOL_H=1
    HAVE_WCHAR_H=1
    HAVE_SYS_IOCTL_H=1
)

target_link_libraries(ntfsbridge log)
