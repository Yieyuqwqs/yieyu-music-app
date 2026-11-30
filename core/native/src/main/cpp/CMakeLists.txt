cmake_minimum_required(VERSION 3.22.1)

project(yieyu_native LANGUAGES C CXX)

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


        dsp/lossless_probe_abi.cpp

        dsp/vinyl_jni.cpp
        dsp/eq31_jni.cpp
        dsp/lossless_probe_jni.cpp

        dsp/phonon_smoke.cpp
        native_bridge.cpp
)

target_include_directories(yieyu_native PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/dsp
        ${CMAKE_CURRENT_SOURCE_DIR}/include)
# include/ 里放的是构建前取回来的第三方头（phonon.h 等），没取到就是空目录

target_compile_options(yieyu_native PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:-fexceptions>
        $<$<COMPILE_LANGUAGE:CXX>:-frtti>
        -Wall
        -Wextra
        -O2
)

# ---- Steam Audio（可选）：当前 ABI 有 .so 就链接，没有就编 stub ----
# 二进制不进仓库（单 ABI 18~21MB），由 scripts/fetch-steamaudio.sh 在构建前取。
set(YIEYU_PHONON_SO "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libphonon.so")
if(EXISTS "${YIEYU_PHONON_SO}")
    add_library(yieyu_phonon SHARED IMPORTED)
    set_target_properties(yieyu_phonon PROPERTIES IMPORTED_LOCATION "${YIEYU_PHONON_SO}")
    target_link_libraries(yieyu_native PRIVATE yieyu_phonon)
    target_compile_definitions(yieyu_native PRIVATE YIEYU_HAVE_PHONON=1)
    message(STATUS "[yieyu-dsp] Steam Audio 已链接：${ANDROID_ABI}")
else()
    target_compile_definitions(yieyu_native PRIVATE YIEYU_HAVE_PHONON=0)
    message(STATUS "[yieyu-dsp] Steam Audio 缺失（${ANDROID_ABI}），编 stub")
endif()

find_library(log-lib log)
target_link_libraries(yieyu_native PRIVATE ${log-lib})
