# SmsMail call bridge: an ESP32 that pairs with the SIM phone as a Bluetooth
# hands-free unit and relays its calls to the receiver phone over Wi-Fi.
cmake_minimum_required(VERSION 3.16)
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
idf_build_set_property(MINIMAL_BUILD ON)
project(smsmail-bridge)
