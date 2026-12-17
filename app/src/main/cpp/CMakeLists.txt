cmake_minimum_required(VERSION 3.22.1)
project("intercom_dsp" LANGUAGES C CXX)

set(DSP_SOURCES intercom_dsp.cpp)

if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/rnnoise/sources.cmake")
    include("${CMAKE_CURRENT_SOURCE_DIR}/rnnoise/sources.cmake")
    list(APPEND DSP_SOURCES ${RNNOISE_C_SOURCES})
    add_library(intercom_dsp SHARED ${DSP_SOURCES})
    target_include_directories(intercom_dsp PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/rnnoise")
    target_compile_definitions(intercom_dsp PRIVATE HAS_RNNOISE=1 RNNOISE_BUILD=1)
    set_source_files_properties(${RNNOISE_C_SOURCES} PROPERTIES
        LANGUAGE C
        COMPILE_OPTIONS "-O3;-Wno-unused-parameter;-Wno-sign-compare;-Wno-unused-function"
    )
    message(STATUS "Intercom DSP: Compiling with Xiph RNNoise Neural Voice Isolator")
else()
    add_library(intercom_dsp SHARED ${DSP_SOURCES})
    message(STATUS "Intercom DSP: Compiling with Built-in Native C++ Spectral Wiener AI")
endif()

find_library(log-lib log)
target_link_libraries(intercom_dsp ${log-lib} m)
