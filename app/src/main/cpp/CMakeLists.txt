cmake_minimum_required(VERSION 3.22.1)

project("fluxer_translator")

find_package(shadowhook REQUIRED CONFIG)

add_library(fluxer_translator SHARED
        native_lib.cpp
        gateway.cpp)

target_include_directories(fluxer_translator PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

target_link_libraries(fluxer_translator
        shadowhook::shadowhook
        android
        log)

target_compile_options(fluxer_translator PRIVATE -Wall -Wextra -fexceptions -frtti)
