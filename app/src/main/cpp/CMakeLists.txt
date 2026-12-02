cmake_minimum_required(VERSION 3.18)
project(rahook C)

add_library(rahook SHARED rahook.c)

find_library(log-lib log)
target_link_libraries(rahook ${log-lib} dl)
