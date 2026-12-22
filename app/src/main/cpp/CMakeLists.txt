cmake_minimum_required(VERSION 3.22.1)
project(motocam_dsp C)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)

set(RNNOISE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/rnnoise")

add_library(rnnoise STATIC
    "${RNNOISE_DIR}/src/celt_lpc.c"
    "${RNNOISE_DIR}/src/denoise.c"
    "${RNNOISE_DIR}/src/kiss_fft.c"
    "${RNNOISE_DIR}/src/pitch.c"
    "${RNNOISE_DIR}/src/rnn.c"
    "${RNNOISE_DIR}/src/rnn_data.c"
    "${RNNOISE_DIR}/src/rnn_reader.c"
)

target_include_directories(rnnoise PUBLIC
    "${RNNOISE_DIR}/include"
    "${RNNOISE_DIR}/src"
)

target_compile_options(rnnoise PRIVATE
    -O3
    -Wno-unused-function
    -Wno-unused-variable
    -Wno-sign-compare
    -Wno-null-dereference
)

add_library(motocam_dsp SHARED
    audio_dsp_jni.c
)

target_include_directories(motocam_dsp PRIVATE
    "${RNNOISE_DIR}/include"
)

target_compile_options(motocam_dsp PRIVATE
    -O3
    -Wall
)

target_link_options(motocam_dsp PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

target_link_libraries(motocam_dsp
    rnnoise
    m
    log
)
