cmake_minimum_required(VERSION 3.22.1)

project("fsnative" CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    fsnative
    SHARED
    src/UnicodeTables.cpp
    src/NtfsTables.cpp
    src/FatFormatter.cpp
    src/ExFatFormatter.cpp
    src/Ext4Formatter.cpp
    src/NtfsFormatter.cpp
    src/ExFatVfsEngine.cpp
    src/ExFatNativeBridge.cpp
    src/jni_bridge.cpp
)

target_include_directories(
    fsnative
    PRIVATE
    include
)

target_compile_options(
    fsnative
    PRIVATE
    -Wall
    -Wextra
    -fvisibility=hidden
    $<$<OR:$<CONFIG:Release>,$<CONFIG:RelWithDebInfo>>:-O3>
)

find_library(log-lib log)

target_link_libraries(
    fsnative
    PRIVATE
    ${log-lib}
)

# Android 15 and 16+ requirement: 16 KB ELF page alignment
target_link_options(
    fsnative
    PRIVATE
    "-Wl,-z,max-page-size=16384"
)
