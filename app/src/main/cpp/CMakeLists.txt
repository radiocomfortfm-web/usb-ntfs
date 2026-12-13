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

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/config.h" "
#pragma once
#define HAVE_FFS 1
#define HAVE_STRINGS_H 1
#define PACKAGE_VERSION \"2022.10.3\"
#define HAVE_ENDIAN_H 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_SYS_STAT_H 1
#define HAVE_STDLIB_H 1
#define HAVE_STDIO_H 1
#define HAVE_STRING_H 1
#define HAVE_UNISTD_H 1
#define HAVE_FCNTL_H 1
#define HAVE_ERRNO_H 1
#define HAVE_TIME_H 1
#define HAVE_LIMITS_H 1
#define HAVE_STDINT_H 1
#define HAVE_STDBOOL_H 1
#define HAVE_WCHAR_H 1
#define HAVE_SYS_IOCTL_H 1
#define HAVE_SYS_SYSMACROS_H 1
#define HAVE_SYS_MOUNT_H 1
struct hd_geometry { unsigned char heads; unsigned char sectors; unsigned short cylinders; unsigned long start; };
")

file(GLOB NTFS3G_SRCS "${ntfs3g_SOURCE_DIR}/libntfs-3g/*.c")
list(FILTER NTFS3G_SRCS EXCLUDE REGEX ".*(win32_io|unix_io|acls|ea|object_id|reparse|secaudit|efs)\\.c$")

add_library(ntfsbridge SHARED
    ntfs_jni.cpp
    ${NTFS3G_SRCS}
)

target_include_directories(ntfsbridge PRIVATE
    "${CMAKE_CURRENT_BINARY_DIR}"
    "${ntfs3g_SOURCE_DIR}/include/ntfs-3g"
)

target_compile_definitions(ntfsbridge PRIVATE
    HAVE_CONFIG_H=1
    _FILE_OFFSET_BITS=64
)

target_compile_options(ntfsbridge PRIVATE -include sys/sysmacros.h -include strings.h)
target_link_libraries(ntfsbridge log)
