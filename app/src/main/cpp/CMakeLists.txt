cmake_minimum_required(VERSION 3.22)
project(rlplayer_dsp LANGUAGES CXX)

if(ANDROID)
    add_library(rlplayer_dsp SHARED wav_render.cpp analysis_bridge.cpp jni_bridge.cpp flac_decode.cpp cue_waveform.cpp mp3_float_decode.cpp android_adreno_fir.cpp usb_exclusive.cpp)
    set(AV_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../.tools/ffmpeg")
    if(NOT EXISTS "${AV_ROOT}/libavformat.a")
        message(FATAL_ERROR "Build the pinned local media libraries with tools/build_audio.py first")
    endif()
    set(BUILD_SHARED OFF CACHE BOOL "" FORCE)
    set(BUILD_UTIL OFF CACHE BOOL "" FORCE)
    add_subdirectory(vendor/mac-13.51 EXCLUDE_FROM_ALL)
    set_target_properties(shared objects PROPERTIES POSITION_INDEPENDENT_CODE ON)
    target_include_directories(rlplayer_dsp SYSTEM PRIVATE vendor/mac-13.51/Source/MACLib vendor/mac-13.51/Source/Shared)
    target_link_libraries(rlplayer_dsp PRIVATE MAC)
    target_sources(rlplayer_dsp PRIVATE codec_bridge.cpp)
    target_include_directories(rlplayer_dsp SYSTEM PRIVATE "${AV_ROOT}/include")
    target_link_libraries(rlplayer_dsp PRIVATE "${AV_ROOT}/libavformat.a"
        "${AV_ROOT}/libavcodec.a" "${AV_ROOT}/libswresample.a" "${AV_ROOT}/libavutil.a" z)
    target_link_libraries(rlplayer_dsp PRIVATE ${CMAKE_DL_LIBS})
    target_link_options(rlplayer_dsp PRIVATE
        "-Wl,--exclude-libs,ALL"
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384"
    )
endif()

option(RLPLAYER_BUILD_DSP_PROBE "Build the standalone offline DSP verifier" OFF)
if(NOT ANDROID OR RLPLAYER_BUILD_DSP_PROBE)
    find_package(Threads REQUIRED)
    add_executable(rlplayer_dsp_probe wav_render.cpp wav_probe.cpp android_adreno_fir.cpp)
    target_link_libraries(rlplayer_dsp_probe PRIVATE Threads::Threads ${CMAKE_DL_LIBS})
    add_executable(rlplayer_pcm_coeff_probe EXCLUDE_FROM_ALL ../../../../tools/pcm_coeff_probe.cpp)
    target_link_libraries(rlplayer_pcm_coeff_probe PRIVATE Threads::Threads)
    if(ANDROID)
        add_executable(rlplayer_adreno_fir_probe EXCLUDE_FROM_ALL ../../../../tools/adreno_fixed_fir_probe.cpp android_adreno_fir.cpp)
        target_include_directories(rlplayer_adreno_fir_probe PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}")
        target_link_libraries(rlplayer_adreno_fir_probe PRIVATE ${CMAKE_DL_LIBS})
    endif()
endif()

foreach(dsp_target IN ITEMS rlplayer_dsp rlplayer_dsp_probe rlplayer_pcm_coeff_probe rlplayer_adreno_fir_probe)
    if(TARGET ${dsp_target})
        target_compile_features(${dsp_target} PRIVATE cxx_std_23)
        target_compile_definitions(${dsp_target} PRIVATE RLPLAYER_OFFLINE_PORT=1)
        target_include_directories(${dsp_target} SYSTEM PRIVATE vendor/rlplayer-3.4.0)
        # Use the same optimized arithmetic in the device probe and the APK.
        target_compile_options(${dsp_target} PRIVATE
            -O3 -fno-fast-math -ffp-contract=off -fno-strict-aliasing)
    endif()
endforeach()
