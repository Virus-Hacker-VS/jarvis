cmake_minimum_required(VERSION 3.22.1)
project("jarvis_oboe")

add_library(jarvis_oboe SHARED
    jarvis_oboe.cpp
)

find_package(oboe REQUIRED CONFIG)

target_link_libraries(jarvis_oboe
    oboe::oboe
    log
    android
)
