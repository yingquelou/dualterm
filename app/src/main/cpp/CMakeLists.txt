cmake_minimum_required(VERSION 3.22.1)
project(ptyterm C)

add_library(ptyterm SHARED pty.c)

# JNI 头由 javac -h 从 NativePty.java 生成，目录由 app/build.gradle 透传
# （JavaCompile.options.headerOutputDirectory，见 gradle/lifecycle.gradle）。
# 直接跑 cmake 时按仓库布局兜底：app/src/main/cpp → app/build/generated/jni。
if(NOT DT_JNI_HEADERS)
    set(DT_JNI_HEADERS "${CMAKE_CURRENT_SOURCE_DIR}/../../../build/generated/jni")
endif()
target_include_directories(ptyterm PRIVATE ${DT_JNI_HEADERS})

# -Wmissing-prototypes 不在 -Wall/-Wextra 里，但正是它把"符号名写错"变成编译错误：
# 头里声明 Java_dev_..._forkExec，而 pty.c 定义成 ..._forkExe，该定义就"没有原型"。
# 签名（类型、顺序）本身由 include 的头比对，不靠这条。
target_compile_options(ptyterm PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter
        -Wmissing-prototypes -Werror=missing-prototypes)

# Android 15+ 有 16KB 内存页设备：ELF 的 PT_LOAD 必须按 16KB 对齐，否则
# 加载 libptyterm.so 会直接失败。NDK r28 默认已按 16KB 链接，这里再显式钉死，
# 保证换回旧 NDK / 换工具链时也不退化（外部 proot 运行时已是 16KB 对齐）。
target_link_options(ptyterm PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384)

find_library(log-lib log)
target_link_libraries(ptyterm PRIVATE ${log-lib})
