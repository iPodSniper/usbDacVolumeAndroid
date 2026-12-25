cmake_minimum_required(VERSION 3.22.1)

project("libusbAndroidTest")

# Pure Linux usbfs ioctl implementation (no libusb dependency)
add_library(
        libusbAndroidTest
        SHARED
        native-lib.cpp)

find_library(log-lib log)

# Enforce 16 KB ELF LOAD segment alignment for Android 15/16 devices (e.g., Motorola Razr Fold)
target_link_options(libusbAndroidTest PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(
        libusbAndroidTest
        ${log-lib})