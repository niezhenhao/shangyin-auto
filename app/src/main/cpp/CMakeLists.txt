cmake_minimum_required(VERSION 3.22.1)
project(syg CXX)

add_library(syg SHARED guard.cpp)

target_compile_options(syg PRIVATE
        -O2
        -fvisibility=hidden
        -fvisibility-inlines-hidden
        -ffunction-sections
        -fdata-sections
        -fno-exceptions
        -fno-rtti
        -fno-asynchronous-unwind-tables
        -Wall)

target_link_options(syg PRIVATE
        -Wl,--gc-sections
        -Wl,-s
        -Wl,-z,noexecstack
        -Wl,-z,relro
        -Wl,-z,now)

set_target_properties(syg PROPERTIES
        CXX_STANDARD 17
        CXX_STANDARD_REQUIRED ON)
