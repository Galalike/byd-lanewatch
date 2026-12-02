cmake_minimum_required(VERSION 3.22.1)
project("qcarcam_lanewatch")

set(CMAKE_CXX_STANDARD 17)

add_library(qcarcam_lanewatch SHARED
    qcarcam_lanewatch.cpp
)

find_library(log-lib log)
find_library(android-lib android)

target_link_libraries(qcarcam_lanewatch
    ${log-lib}
    ${android-lib}
    dl
)
