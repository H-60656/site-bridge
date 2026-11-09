cmake_minimum_required(VERSION 3.22.1)
project(asmr_ech C CXX)
set(ANDROID_STL c++_static)

set(ABI_DIR ${CMAKE_SOURCE_DIR}/libs/${ANDROID_ABI})

add_library(ssl STATIC IMPORTED)
set_target_properties(ssl PROPERTIES IMPORTED_LOCATION ${ABI_DIR}/libssl.a)

add_library(crypto STATIC IMPORTED)
set_target_properties(crypto PROPERTIES IMPORTED_LOCATION ${ABI_DIR}/libcrypto.a)

add_library(asmr_ech SHARED asmr_ech.c)

target_include_directories(asmr_ech PRIVATE ${CMAKE_SOURCE_DIR}/boringssl/include)

set_target_properties(asmr_ech PROPERTIES LINKER_LANGUAGE CXX)

target_link_libraries(asmr_ech ssl crypto c++_static android log)
