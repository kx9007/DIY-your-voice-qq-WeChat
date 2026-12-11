cmake_minimum_required(VERSION 3.22.1)
project(silk_codec C)

# 把 kn007/silk-v3-decoder 的 silk/ 目录放到 src/main/cpp/silk
# 结构参考：silk/interface/SKP_Silk_SDK_API.h、silk/src/*.c
set(SILK_DIR "${CMAKE_CURRENT_SOURCE_DIR}/silk")

add_library(silk_codec SHARED silk_jni.c)

target_include_directories(silk_codec PRIVATE
        "${SILK_DIR}"
        "${SILK_DIR}/interface"
        "${SILK_DIR}/src")

file(GLOB SILK_SOURCES
        "${SILK_DIR}/src/*.c"
        "${SILK_DIR}/src/*/*.c"
        "${SILK_DIR}/src/*/*/*.c")
if (SILK_SOURCES)
    target_sources(silk_codec PRIVATE ${SILK_SOURCES})
endif ()

target_compile_options(silk_codec PRIVATE -O2 -ffast-math -fvisibility=hidden
        # SDK 的 .S 汇编只适合老 ndk-build 工程手动管理；关掉后全部走等价的 C 内联
        # （AsmPreproc.h 里 #ifndef NO_ASM 会把 EMBEDDED_ARM 定义成 6，引用未编译的汇编符号）
        -DNO_ASM)
target_link_libraries(silk_codec log)
