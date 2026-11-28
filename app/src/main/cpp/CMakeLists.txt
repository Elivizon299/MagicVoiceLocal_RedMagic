cmake_minimum_required(VERSION 3.22.1)
project(MagicVoiceAndroid LANGUAGES CXX)

get_filename_component(rb "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/rubberband-4.0.0" ABSOLUTE)
if(NOT EXISTS "${rb}/single/RubberBandSingle.cpp")
    message(FATAL_ERROR "Unpack Rubber Band 4.0.0 into third_party/rubberband-4.0.0")
endif()

add_library(magicvoice_rc1 SHARED rc1/magicvoice_c.cpp rc1/processor.cpp rc1/playout.cpp
    "${rb}/single/RubberBandSingle.cpp")
target_compile_features(magicvoice_rc1 PRIVATE cxx_std_17)
target_include_directories(magicvoice_rc1 PRIVATE "${rb}")
set_target_properties(magicvoice_rc1 PROPERTIES CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN YES SKIP_BUILD_RPATH YES)
target_link_options(magicvoice_rc1 PRIVATE
    "LINKER:--version-script=${CMAKE_CURRENT_SOURCE_DIR}/rc1/exports.map"
    "LINKER:--no-undefined")
set_property(TARGET magicvoice_rc1 APPEND PROPERTY LINK_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/rc1/exports.map")

add_library(magicvoice_jni SHARED jni.cpp)
target_compile_features(magicvoice_jni PRIVATE cxx_std_17)
set_target_properties(magicvoice_jni PROPERTIES CXX_VISIBILITY_PRESET hidden SKIP_BUILD_RPATH YES)
target_link_libraries(magicvoice_jni PRIVATE magicvoice_rc1)
target_link_options(magicvoice_jni PRIVATE "LINKER:--no-undefined")
