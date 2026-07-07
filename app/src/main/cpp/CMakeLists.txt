# 重建的 native 解码器 — 对应反编译自腾讯 START 云游戏 TV 解码测试 APK 的 libnative-lib.so
cmake_minimum_required(VERSION 3.18.1)
project("native-lib")

add_library(native-lib SHARED
        native-lib.cpp
        live_decoder.cpp)

find_library(log-lib log)
find_library(android-lib android)
find_library(media-lib mediandk)

target_link_libraries(native-lib
        ${log-lib}
        ${android-lib}
        ${media-lib})
