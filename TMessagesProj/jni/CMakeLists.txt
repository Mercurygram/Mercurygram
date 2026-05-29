cmake_minimum_required(VERSION 3.16)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(CMAKE_CXX_FLAGS "-DANDROID -Wno-register")
set(CMAKE_C_FLAGS "-w -std=c11 -DANDROID -D_LARGEFILE_SOURCE=1")
set(CMAKE_ASM_FLAGS "${CFLAGS} -x assembler-with-cpp")
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -ffunction-sections -fdata-sections")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -ffunction-sections -fdata-sections")
# Reproducible builds: override __FILE__ with __FILE_NAME__ (filename only, no path)
# so absolute build paths are not embedded in .rodata. Works with clang 9+ (NDK r21e).
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -Wno-builtin-macro-redefined -D__FILE__=__FILE_NAME__")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wno-builtin-macro-redefined -D__FILE__=__FILE_NAME__")
# Upstream hides non-JNI symbols with jni/exports.map (--version-script), so no
# --exclude-libs list is needed here. --build-id=none and --hash-style=gnu keep
# the link output independent of the build host; --icf=safe and -flto=full are
# dropped because both reorder sections in a way that is not byte-stable across
# builds of identical sources.
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,--build-id=none -Wl,--hash-style=gnu -Wl,-Bsymbolic -Wl,--gc-sections")

if (${ANDROID_ABI} STREQUAL "armeabi-v7a" OR ${ANDROID_ABI} STREQUAL "arm64-v8a")
    enable_language(ASM)
else()
    enable_language(ASM_NASM)
endif()

set(CAN_COMPILE_SME FALSE CACHE INTERNAL "Disable libyuv SME" FORCE)
add_subdirectory(
        third_party/libyuv
        ${CMAKE_CURRENT_BINARY_DIR}/libyuv
        EXCLUDE_FROM_ALL)

# Abseil (WebRTC M159 needs C++20; absl picks its std:: aliases by the language level, so it is built as C++20 too)
set(CMAKE_CXX_STANDARD 20)
set(ABSL_PROPAGATE_CXX_STD ON)
set(ABSL_BUILD_TESTING OFF)
set(ABSL_ENABLE_INSTALL OFF)
# NDEBUG in every build type, as WebRTC and tgcalls are compiled (voip/CMakeLists.txt): absl's containers change their
# behaviour by NDEBUG (raw_hash_set's kIsDebug), so its compiled part must agree with the inline code in WebRTC, or a
# Debug build corrupts hash tables (a crash in WebRtcVoiceEngine::RegisterSendChannel when a call starts)
get_directory_property(ABSL_SAVED_COMPILE_DEFINITIONS COMPILE_DEFINITIONS)
add_compile_definitions(NDEBUG)
add_subdirectory(
        third_party/absl
        ${CMAKE_CURRENT_BINARY_DIR}/absl
        EXCLUDE_FROM_ALL)
set_directory_properties(PROPERTIES COMPILE_DEFINITIONS "${ABSL_SAVED_COMPILE_DEFINITIONS}")

set(CMAKE_CXX_STANDARD 17)

add_library(webrtc_absl INTERFACE)
target_link_libraries(webrtc_absl INTERFACE
        absl::base
        absl::strings
        absl::str_format
        absl::cord
        absl::synchronization
        absl::time
        absl::status
        absl::statusor
        absl::hash
        absl::flat_hash_map
        absl::flat_hash_set
        absl::flags
        absl::flags_parse
        absl::random_random
        absl::random_distributions
        absl::crc32c
        absl::log
        absl::check
)

add_library(avutil STATIC IMPORTED)
set_target_properties(avutil PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libavutil.a)

add_library(avformat STATIC IMPORTED)
set_target_properties(avformat PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libavformat.a)

add_library(avcodec STATIC IMPORTED)
set_target_properties(avcodec PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libavcodec.a)

add_library(swresample STATIC IMPORTED)
set_target_properties(swresample PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libswresample.a)

add_library(swscale STATIC IMPORTED)
set_target_properties(swscale PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libswscale.a)

add_library(crypto STATIC IMPORTED)
set_target_properties(crypto PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libcrypto.a)

add_library(ssl STATIC IMPORTED)
set_target_properties(ssl PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libssl.a)


#aesige
#add_library(aesige STATIC openssl/aes_ige.c)
#target_compile_options(aesige PUBLIC -Wall -frtti -finline-functions -ffast-math -Oz)
#target_include_directories(aesige PUBLIC third_party/boringssl/include openssl/include)
#target_link_libraries(aesige crypto)


add_library(libvpx STATIC IMPORTED)
set_target_properties(libvpx PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libvpx.a)

add_library(libdav1d STATIC IMPORTED)
set_target_properties(libdav1d PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libdav1d.a)

add_library(libopus STATIC IMPORTED)
set_target_properties(libopus PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libopus.a)

add_library(tde2e STATIC IMPORTED)
set_target_properties(tde2e PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libtde2e.a)

add_library(tdutils STATIC IMPORTED)
set_target_properties(tdutils PROPERTIES IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libtdutils.a)

add_subdirectory(
        prisma
        ${CMAKE_CURRENT_BINARY_DIR}/prisma
        EXCLUDE_FROM_ALL)

#tgnet
add_library(tgnet STATIC
        openssl/aes_ige.c
        tgnet/ApiScheme.cpp
        tgnet/BuffersStorage.cpp
        tgnet/ByteArray.cpp
        tgnet/ByteStream.cpp
        tgnet/Connection.cpp
        tgnet/ConnectionSession.cpp
        tgnet/ConnectionsManager.cpp
        tgnet/TLSHello.cpp
        tgnet/ConnectionSocket.cpp
        tgnet/Datacenter.cpp
        tgnet/EventObject.cpp
        tgnet/FileLog.cpp
        tgnet/MTProtoScheme.cpp
        tgnet/NativeByteBuffer.cpp
        tgnet/Request.cpp
        tgnet/Timer.cpp
        tgnet/TLObject.cpp
        tgnet/ProxyCheckInfo.cpp
        tgnet/Handshake.cpp
        tgnet/Config.cpp
        tgnet/EngineHost.cpp
        tgnet/ConnectionsManagerEngine.cpp)
target_compile_options(tgnet PUBLIC
        -Wall -frtti -finline-functions -ffast-math -Oz)
set_target_properties(tgnet PROPERTIES
        ANDROID_ARM_MODE arm)
target_compile_definitions(tgnet PUBLIC
        HAVE_PTHREAD)
target_include_directories(tgnet PUBLIC
        third_party/boringssl/include
        openssl/include
        prebuild/include)
# Every Rust library as one prebuilt static archive (prebuild/build_rust_bundle.sh): tlottie, tinyasr, tinylid,
# Wallet Engine (gram-wallet) and the MTProto engine over a single copy of the Rust standard library. The engine runs
# tgnet's sessions in engine mode (tgnet/EngineHost.h), chosen by the debug switch SharedConfig.mtprotoRustEngine.
add_library(tgrust STATIC IMPORTED)
set_target_properties(tgrust PROPERTIES
        IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libtgrust.a)
target_link_libraries(tgnet
        crypto
        tgrust)

# Wallet Engine: the generated UniFFI C++20 wrapper over its scaffolding in tgrust.
set(WALLET_ENGINE_INCLUDE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/prebuild/include/wallet-engine)

add_library(wallet_engine_cpp STATIC
        ${WALLET_ENGINE_INCLUDE_DIR}/wallet_engine.cpp
        ${WALLET_ENGINE_INCLUDE_DIR}/gram_wallet.cpp)
# Keep C++20 local: existing JNI sources include Breakpad's C++17-only headers.
# Any new source that includes wallet_engine.hpp must also opt into C++20.
target_compile_features(wallet_engine_cpp PRIVATE cxx_std_20)
# Keep unused bindings discardable even when voip resets CMAKE_CXX_FLAGS below.
target_compile_options(wallet_engine_cpp PRIVATE -ffunction-sections -fdata-sections)
target_include_directories(wallet_engine_cpp PUBLIC ${WALLET_ENGINE_INCLUDE_DIR})
target_link_libraries(wallet_engine_cpp PUBLIC tgrust dl m)

# Compile the JNI bridge as C++20 without changing the legacy JNI sources.
# An object library keeps its JNI entry points in the existing tmessages .so.
add_library(wallet_engine_jni OBJECT wallet/WalletEngineBridge.cpp wallet/GramWalletAdapter.cpp)
target_compile_features(wallet_engine_jni PRIVATE cxx_std_20)
set_target_properties(wallet_engine_jni PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(wallet_engine_jni PRIVATE wallet_engine_cpp)

# sqlite (prebuilt from the third_party/sqlite submodule, prebuild/build_sqlite.sh)
add_library(sqlite STATIC IMPORTED)
set_target_properties(sqlite PROPERTIES
        IMPORTED_LOCATION ${CMAKE_HOME_DIRECTORY}/prebuild/lib/${ANDROID_ABI}/libsqlite.a)
# The in-tree sqlite target published these as PUBLIC, so every target linking it
# (tmessages) is compiled with them. Kept as they were so that code builds unchanged.
set_property(TARGET sqlite PROPERTY INTERFACE_COMPILE_OPTIONS
        -fno-strict-aliasing -Oz)
set_property(TARGET sqlite PROPERTY INTERFACE_COMPILE_DEFINITIONS
        NULL=0 SOCKLEN_T=socklen_t LOCALE_NOT_USED ANDROID_NDK DISABLE_IMPORTGL AVOID_TABLES ANDROID_TILE_BASED_DECODE HAVE_STRCHRNUL=0 ANDROID_ARMV6_IDCT)

#breakpad
add_library(breakpad STATIC
        third_party/breakpad/src/client/linux/crash_generation/crash_generation_client.cc
        third_party/breakpad/src/client/linux/handler/exception_handler.cc
        third_party/breakpad/src/client/linux/handler/minidump_descriptor.cc
        third_party/breakpad/src/client/linux/log/log.cc
        third_party/breakpad/src/client/linux/dump_writer_common/thread_info.cc
        third_party/breakpad/src/client/linux/dump_writer_common/seccomp_unwinder.cc
        third_party/breakpad/src/client/linux/dump_writer_common/ucontext_reader.cc
        third_party/breakpad/src/client/linux/microdump_writer/microdump_writer.cc
        third_party/breakpad/src/client/linux/minidump_writer/linux_dumper.cc
        third_party/breakpad/src/client/linux/minidump_writer/linux_ptrace_dumper.cc
        third_party/breakpad/src/client/linux/minidump_writer/minidump_writer.cc
        third_party/breakpad/src/client/minidump_file_writer.cc
        third_party/breakpad/src/common/android/breakpad_getcontext.S
        third_party/breakpad/src/common/convert_UTF.c
        third_party/breakpad/src/common/md5.cc
        third_party/breakpad/src/common/string_conversion.cc
        third_party/breakpad/src/common/linux/elfutils.cc
        third_party/breakpad/src/common/linux/file_id.cc
        third_party/breakpad/src/common/linux/guid_creator.cc
        third_party/breakpad/src/common/linux/linux_libc_support.cc
        third_party/breakpad/src/common/linux/memory_mapped_file.cc
        third_party/breakpad/src/common/linux/safe_readlink.cc)
set_target_properties(breakpad PROPERTIES ANDROID_ARM_MODE arm)
set_property(SOURCE third_party/breakpad/src/common/android/breakpad_getcontext.S PROPERTY LANGUAGE C)
target_include_directories(breakpad PUBLIC
        third_party/breakpad/src/common/android/include
        third_party/breakpad/src)


#voip
set(_cxx_flags_before_voip "${CMAKE_CXX_FLAGS}")
include(${CMAKE_HOME_DIRECTORY}/voip/CMakeLists.txt)
set(CMAKE_CXX_FLAGS "${_cxx_flags_before_voip}")
unset(_cxx_flags_before_voip)

option(QUIET_BUILD "Suppress compiler warnings for CI log reduction" OFF)

# [MG] whisper.cpp — on-device voice transcription engine.
# Vendored as the jni/whisper submodule and built as a static lib that links
# into libtmessages. add_subdirectory() makes it inherit this file's
# reproducible-build flags (-D__FILE__=__FILE_NAME__, --build-id=none, ...).
# Disable everything we don't ship; CPU-only inference.
# Reproducibility: ggml/CMakeLists.txt runs `git rev-parse --short HEAD` in the
# submodule and compiles the result into libggml as GGML_COMMIT (read back by
# ggml.c:519). Git auto-scales the abbreviation with the clone's object count,
# so a shallow submodule checkout yields 7 chars and a full one 8, and a dirty
# tree appends "-dirty". Either changes one string, which reorders the merged
# SHF_STRINGS pool and makes libtmessages.49.so differ between builds of
# byte-identical sources. ggml offers no override for the value, so point its
# git probe at a non-git binary: the command fails under ERROR_QUIET and ggml
# falls back to its own "unknown" constant. find_program skips the search
# because the cache entry is already set to a non-NOTFOUND path.
set(GIT_EXE "${CMAKE_COMMAND}" CACHE FILEPATH "" FORCE)
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP            OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS      OFF CACHE BOOL "" FORCE)
# On Android we cross-compile, so ggml sets GGML_NATIVE=OFF and emits no
# -march flag → the NDK baseline (armv8-a) is used, which lacks the int8
# dot-product instruction. whisper's q8_0 GEMM then falls back to a slow
# widening-NEON path (~5-10x slower than `sdot`). Pin an arch that enables
# dotprod + fp16 on arm64. This compiles ARMv8.2 instructions that SIGILL on
# older cores (pre-Cortex-A55/A75), so MgWhisperTranscriber.isUsable() gates
# the feature on a runtime /proc/cpuinfo "asimddp" check — devices without it
# never reach this code and fall back to Telegram's server transcription.
# Deterministic fixed string → no reproducibility impact.
if (${ANDROID_ABI} STREQUAL "arm64-v8a")
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()
add_subdirectory(whisper)

set(NATIVE_LIB "tmessages.49")

#tmessages
add_library(${NATIVE_LIB} SHARED
        jni.c
        audio.c
        webm_encoder.c
        image.cpp
        intro/IntroRenderer.c
        SqliteWrapper.cpp
        utilities.cpp
        gifvideo.cpp
        lottie.cpp
        TgNetWrapper.cpp
        ffmpeg_jni.cc
        fast-edge.cpp
        genann.c
        secureid_ocr.cpp
        tde2e/bridge.cpp
        tests.cpp
        whisper_jni.cpp
)

# HTML widgets are libtwidget.so, apart from the client library: the isolated engine process loads only it
# (WidgetEngineService), the client never does. What the client needs of the same code (the gesture policy, the CPU
# filter pass; no widget code reaches either) is compiled into the client library (twidget_client_sources).
include(twidget/twidget.cmake)
add_library(twidget SHARED twidget/twidget-onload.cpp twidget/twidget-seccomp.cpp)
twidget_target_sources(twidget)
twidget_client_sources(${NATIVE_LIB})
target_link_options(twidget PRIVATE "-Wl,-z,max-page-size=16384")
target_link_options(twidget PRIVATE "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/twidget/exports.map")

# [DICTATION] tinylid: spoken language identification (Rust, C API) — JNI bridge; the library is in the prebuilt tgrust
target_sources(${NATIVE_LIB} PRIVATE tinylid_jni.c)
# [DICTATION] tinyasr: speech recognition for en / ru / uk (Rust, C API) — JNI bridge; the library is in the prebuilt tgrust
target_sources(${NATIVE_LIB} PRIVATE tinyasr_jni.c)

# Compile JNI directly into the shared library so archive extraction cannot drop its exports.
set(PRISMA_BRIDGE_SOURCES
        "${CMAKE_CURRENT_SOURCE_DIR}/prisma/bridge/PrismaEngine.cpp"
        "${CMAKE_CURRENT_SOURCE_DIR}/prisma/bridge/PrismaJni.cpp")
target_sources(${NATIVE_LIB} PRIVATE ${PRISMA_BRIDGE_SOURCES})
target_include_directories(${NATIVE_LIB} PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}/prisma/bridge")
set_property(SOURCE ${PRISMA_BRIDGE_SOURCES} APPEND PROPERTY
        COMPILE_OPTIONS -fexceptions -frtti)
set_property(SOURCE ${PRISMA_BRIDGE_SOURCES} APPEND PROPERTY
        COMPILE_DEFINITIONS BOOST_REGEX_STANDALONE)

target_compile_options(${NATIVE_LIB} PUBLIC
        -ffast-math -Oz -funroll-loops -ffast-math -fno-strict-aliasing -fno-math-errno)

target_compile_definitions(${NATIVE_LIB} PUBLIC
        BSD=1 NULL=0 SOCKLEN_T=socklen_t ANDROID_NDK DISABLE_IMPORTGL AVOID_TABLES ANDROID_TILE_BASED_DECODE __STDC_CONSTANT_MACROS ANDROID_ARMV6_IDCT OPUS_BUILD USE_ALLOCA restrict= __EMX__ LOCALE_NOT_USED HAVE_LRINT HAVE_LRINTF)

target_sources(${NATIVE_LIB} PRIVATE

        third_party/xiph/opusfile/src/info.c
        third_party/xiph/opusfile/src/internal.c
        third_party/xiph/opusfile/src/opusfile.c
        third_party/xiph/opusfile/src/stream.c
        third_party/xiph/ogg/src/bitwise.c
        third_party/xiph/ogg/src/framing.c)

target_include_directories(${NATIVE_LIB} PUBLIC
        third_party/xiph/opus/include
        third_party/xiph/opus/silk
        third_party/xiph/opus/silk/float
        third_party/xiph/opus/celt
        third_party/xiph/opus
        third_party/xiph/opusfile/include
        third_party/xiph/ogg/include
        third_party/libyuv/include
        third_party/absl
        third_party/boringssl/include
        openssl/include
        prebuild/include/${ANDROID_ABI}
        third_party/ffmpeg
        third_party/libvpx
        third_party/dav1d/include
        emoji
        exoplayer/include
        intro
        tlottie/include
        tinylid/include
        prebuild/include/tinyasr
        tgcalls/
        webrtc/
        td/tde2e
        td/tde2e/td/e2e
        whisper/include
        whisper/ggml/include
)

target_link_options(${NATIVE_LIB} PRIVATE "-Wl,-z,max-page-size=16384")
target_link_options(${NATIVE_LIB} PRIVATE "-Wl,-z,common-page-size=16384")
target_link_options(${NATIVE_LIB} PRIVATE "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
target_link_libraries(${NATIVE_LIB}
        -Wl,--whole-archive rnnoise openh264 voipandroid -Wl,--no-whole-archive
        webrtc_absl
        tgcalls
        tgcalls_tp
        tgnet
        prisma
        tgrust
        wallet_engine_jni
        wallet_engine_cpp
        sqlite
        swscale
        avformat
        avcodec
        swresample
        libvpx
        libdav1d
        libopus
        tde2e
        tdutils
        yuv
        whisper
        avutil
        ssl
        crypto
        jnigraphics
        log
        z
        GLESv2
        EGL
        android
        OpenSLES
        cpufeatures
        breakpad)

#if (${ANDROID_ABI} STREQUAL "x86" OR ${ANDROID_ABI} STREQUAL "x86_64")
#    target_link_libraries(${NATIVE_LIB}
#            -Wl,--whole-archive vpxasm -Wl,--no-whole-archive
#            c)
#endif()

if(QUIET_BUILD)
    foreach(_tgt tgnet tgvoip openh264 rnnoise tgcalls voipandroid ${NATIVE_LIB})
        if(TARGET ${_tgt})
            # Upstream turns libraries into prebuilt IMPORTED targets from time to
            # time (openh264 in 12.10.1). CMake rejects PRIVATE options on those,
            # and there is nothing to silence anyway since they are not compiled.
            get_target_property(_tgt_imported ${_tgt} IMPORTED)
            if(NOT _tgt_imported)
                target_compile_options(${_tgt} PRIVATE -w)
            endif()
        endif()
    endforeach()
endif()

include(AndroidNdkModules)
android_ndk_import_module_cpufeatures()
