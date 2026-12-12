cmake_minimum_required(VERSION 3.22.1)
project(tinyasr_jni LANGUAGES C CXX)

add_library(tinyasr_rust STATIC IMPORTED)
set_target_properties(tinyasr_rust PROPERTIES
    IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/arm64-v8a/libtinyasr.a"
)

add_library(tinyasr_jni SHARED tinyasr_jni.cpp)
target_include_directories(tinyasr_jni PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../../include)
find_library(log-lib log)
find_library(android-lib android)
find_library(dl-lib dl)
find_library(m-lib m)
target_link_libraries(tinyasr_jni tinyasr_rust ${log-lib} ${android-lib} ${dl-lib} ${m-lib})
