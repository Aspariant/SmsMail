cmake_minimum_required(VERSION 3.18)
project(smsmail C)

add_compile_options(-Wall -Wextra -Wno-unused-parameter)
# Android 15+ devices with 16 KB memory pages.
add_link_options(-Wl,-z,max-page-size=16384)

# Linphone's sound card for relayed calls. linphone/ holds the few headers it needs from
# linphone-sdk 5.5.53; its libraries are unpacked from the same AAR the app uses (build.gradle.kts).
add_library(smsmailcard SHARED callcard.c)
target_include_directories(smsmailcard SYSTEM PRIVATE linphone)
target_link_directories(smsmailcard PRIVATE ${LINPHONE_JNI}/${ANDROID_ABI})
# linphone isn't called from here, but has to be loaded together with this library (see fopen in callcard.c).
target_link_options(smsmailcard PRIVATE -Wl,--no-undefined -Wl,--no-as-needed)
target_link_libraries(smsmailcard linphone mediastreamer2 ortp bctoolbox dl)

# Root helper for call audio on Broadcom "capri" phones, which are all 32-bit. A program, but
# named like a library: that is the only kind of native file Android installs with an app.
if (ANDROID_ABI STREQUAL "armeabi-v7a")
    add_executable(callpipe callpipe.c)
    set_target_properties(callpipe PROPERTIES
        OUTPUT_NAME "libcallpipe.so"
        RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
endif ()
