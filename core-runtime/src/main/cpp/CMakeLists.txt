cmake_minimum_required(VERSION 3.22)
project(hukori_method_lookup C CXX)
set(CMAKE_CXX_STANDARD 17)
add_library(hukori_method_lookup SHARED method_lookup.c sensor_uid.cpp)
target_link_options(hukori_method_lookup PRIVATE -Wl,-z,max-page-size=16384)

target_link_libraries(hukori_method_lookup PRIVATE dl)
target_compile_options(hukori_method_lookup PRIVATE -fvisibility=hidden)
