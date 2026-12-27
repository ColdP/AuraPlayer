cmake_minimum_required(VERSION 3.22.1)
project("aura_audio" CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(aura_usb_audio SHARED
    usb-audio-output.cpp
)

add_library(aura_audio_engine SHARED
    aura_dsp_native.cpp
    aura_resampler.cpp
    aura_time_stretch.cpp
    aura_audio_engine.cpp
)

target_compile_options(aura_audio_engine PRIVATE
    -O3
    -fno-math-errno
    -Wall
    -Wextra
    -Wno-unused-parameter
)

find_library(log-lib log)
find_library(aaudio-lib aaudio)

target_link_libraries(aura_usb_audio
    ${log-lib}
)

target_link_libraries(aura_audio_engine
    ${log-lib}
    ${aaudio-lib}
)
