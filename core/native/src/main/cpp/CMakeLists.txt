cmake_minimum_required(VERSION 3.22.1)

project(yieyu_native LANGUAGES C CXX)

# 密钥半边生成头（混淆漂移 B，Gradle generateNativeKeyShare 产出）
if(NOT DEFINED YIEYU_GENERATED_DIR OR NOT EXISTS "${YIEYU_GENERATED_DIR}/key_share.h")
    message(FATAL_ERROR "缺生成密钥头 key_share.h：先跑 Gradle generateNativeKeyShare")
endif()
if(NOT DEFINED YIEYU_JNI_GEN_DIR OR NOT EXISTS "${YIEYU_JNI_GEN_DIR}/jni_register.cpp")
    message(FATAL_ERROR "缺生成 JNI 注册表：先跑 Gradle generateJniRegister")
endif()
include_directories(BEFORE ${YIEYU_GENERATED_DIR})

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# C：热路径的增益 / 峰值；C++：FFT 频谱 + JNI 胶水
add_library(yieyu_native SHARED
        pcm_utils.c
        lrc_parser.c
        fft_spectrum.cpp
        audio_session.cpp
        dsp/eq31_abi.cpp
        dsp/vinyl_abi.cpp
        dsp/surround_abi.cpp
        dsp/reverb_abi.cpp
        dsp/conv_abi.cpp
        dsp/hrtf.cpp
        dsp/hrtf_abi.cpp
        dsp/hires_abi.cpp
        dsp/vocal_abi.cpp
        dsp/loudness_abi.cpp
        dsp/lossless_abi.cpp
        dsp/waveform_abi.cpp
        dsp/multiband_abi.cpp
        dsp/expander_abi.cpp
        dsp/air_abi.cpp
        dsp/vocoder_abi.cpp
        dsp/headphone_eq_abi.cpp
        dsp/crossfeed_abi.cpp
        dsp/restore_abi.cpp
        dsp/tempo_key_abi.cpp
        dsp/orbit8d_abi.cpp
        dsp/metronome_abi.cpp


        dsp/vinyl_jni.cpp
        dsp/eq31_jni.cpp
        dsp/vocal_jni.cpp
        dsp/loudness_jni.cpp
        dsp/lossless_jni.cpp
        dsp/multiband_jni.cpp
        dsp/expander_jni.cpp
        dsp/air_jni.cpp
        dsp/vocoder_jni.cpp
        dsp/headphone_eq_jni.cpp
        dsp/crossfeed_jni.cpp
        dsp/restore_jni.cpp
        dsp/tempo_key_jni.cpp
        dsp/pro_tools_jni.cpp
        dsp/stem_jni.cpp

        dsp/phonon_smoke.cpp
        native_bridge.cpp
        lyric_center_jni.cpp
        security_jni.cpp
        jni_bind.cpp
        ${YIEYU_JNI_GEN_DIR}/jni_register.cpp
)

target_include_directories(yieyu_native PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/dsp
        # ONNX Runtime C API 头（vendored，见 third_party/ort/NOTICE.md）；
        # 运行时 dlopen 内置 libonnxruntime.so，不链接其 JNI 胶水库
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/ort
        ${CMAKE_CURRENT_SOURCE_DIR}/include)
# include/ 里放的是构建前取回来的第三方头（phonon.h 等），没取到就是空目录

# 卷积是全链最重的实时内核：Debug 的 -O0 下 4 秒 IR 直接欠载爆音，
# 这一文件任何配置都 -O2（不影响其余文件的调试/覆盖率）。
# 升频同理：192k 输出逐样本 48 抽头点积（NEON 内核在 hires.h 内联），
# -O0 下 intrinsics 的胶水开销同样会欠载。
set_source_files_properties(dsp/conv_abi.cpp dsp/hires_abi.cpp PROPERTIES
        COMPILE_OPTIONS "-O2")

target_compile_options(yieyu_native PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:-fexceptions>
        $<$<COMPILE_LANGUAGE:CXX>:-frtti>
        -Wall
        -Wextra
        # 只在 Release 强制 -O2，不覆盖 Debug 的 -O0（否则调试/覆盖率全被优化掉）
        $<$<CONFIG:Release>:-O2>
        $<$<CONFIG:RelWithDebInfo>:-O2>
)

# 符号默认隐藏：内部 C ABI 不外泄。JNI 入口靠 jni.h 的 JNIEXPORT
# (__attribute__((visibility("default")))) 保持导出，Kotlin 侧照常能找到。
set_target_properties(yieyu_native PROPERTIES
        C_VISIBILITY_PRESET hidden
        CXX_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN ON)

# 内核头 (convolver.h / hires.h / surround.h) 用 M_PI，它不是标准 C/C++ 宏：
# glibc 在严格 -std=c++17 下会藏起来，bionic 则一直有。先探测，缺了才自备定义，
# 避免与系统头里的定义重定义冲突。
include(CheckCXXSourceCompiles)
check_cxx_source_compiles("#include <cmath>\nint main() { return M_PI > 3.0 ? 0 : 1; }"
        YIEYU_HAVE_M_PI)
if(NOT YIEYU_HAVE_M_PI)
    target_compile_definitions(yieyu_native PRIVATE
            "M_PI=3.14159265358979323846")
endif()

# ---- Steam Audio（可选）：当前 ABI 有 .so 就链接，没有就编 stub ----
# 二进制不进仓库（单 ABI 18~21MB），由 scripts/fetch-steamaudio.sh 在构建前取。
set(YIEYU_PHONON_SO "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libphonon.so")
set(YIEYU_PHONON_HEADER "${CMAKE_CURRENT_SOURCE_DIR}/include/phonon.h")
# .so 和头必须同时在才启用：只有 .so 没头时以前会定义 YIEYU_HAVE_PHONON=1
# 然后在 #include "phonon.h" 处构建失败，而不是如约编 stub。
if(EXISTS "${YIEYU_PHONON_SO}" AND EXISTS "${YIEYU_PHONON_HEADER}")
    add_library(yieyu_phonon SHARED IMPORTED)
    set_target_properties(yieyu_phonon PROPERTIES IMPORTED_LOCATION "${YIEYU_PHONON_SO}")
    target_link_libraries(yieyu_native PRIVATE yieyu_phonon)
    target_compile_definitions(yieyu_native PRIVATE YIEYU_HAVE_PHONON=1)
    message(STATUS "[yieyu-dsp] Steam Audio 已链接：${ANDROID_ABI}")
else()
    target_compile_definitions(yieyu_native PRIVATE YIEYU_HAVE_PHONON=0)
    message(STATUS "[yieyu-dsp] Steam Audio 缺失或缺 phonon.h（${ANDROID_ABI}），编 stub")
endif()

find_library(log-lib log)
target_link_libraries(yieyu_native PRIVATE ${log-lib} dl)

# 16KB 页大小（Android 15+ 设备 / Google Play 2025-11 起强制）：
# ELF LOAD 段按 16KB 对齐，4KB 页设备上同样能加载。只对 64 位 ABI
# 加（32 位没有 16KB 页设备，加了只涨体积）。预编译的第三方 .so
# （QuickJS / Steam Audio libphonon）对齐与否取决于上游，CI 里用
# zipalign -P 16 检查并报告，见 .github/workflows/android.yml。
# release strip 符号表（夜雨拍板）：dynsym 的 JNI 入口保留，内部符号全摘。
target_link_options(yieyu_native PRIVATE
        $<$<CONFIG:Release>:LINKER:--strip-all>
        $<$<CONFIG:RelWithDebInfo>:LINKER:--strip-all>)

if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(yieyu_native PRIVATE
            "LINKER:-z,max-page-size=16384"
            "LINKER:-z,common-page-size=16384")
endif()

# 只导出 JNI_OnLoad + 动态绑定入口：Java_ 原始符号全部隐藏，
# 类名/方法名不进 .so dynsym（RegisterNatives 运行时绑定）。
target_link_options(yieyu_native PRIVATE
        -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
