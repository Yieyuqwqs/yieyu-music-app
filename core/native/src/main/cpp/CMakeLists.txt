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
        dsp/eq31_jni.cpp
        native_bridge.cpp
)

target_include_directories(yieyu_native PRIVATE ${CMAKE_CURRENT_SOURCE_DIR} ${CMAKE_CURRENT_SOURCE_DIR}/dsp)

target_compile_options(yieyu_native PRIVATE
        $<$<COMPILE_LANGUAGE:CXX>:-fexceptions>
        $<$<COMPILE_LANGUAGE:CXX>:-frtti>
        -Wall
        -Wextra
        -O2
)

find_library(log-lib log)
target_link_libraries(yieyu_native PRIVATE ${log-lib})
