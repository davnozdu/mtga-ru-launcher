#!/bin/sh
# Сборка нативного агента (Zygisk-модуль) для arm64: native/out/arm64-v8a.so
# Нужен Android NDK: ANDROID_NDK_HOME / ANDROID_NDK_LATEST_HOME или путь первым аргументом.
set -e
cd "$(dirname "$0")"
NDK=${1:-${ANDROID_NDK_HOME:-$ANDROID_NDK_LATEST_HOME}}
[ -d "$NDK" ] || { echo "нет NDK: $NDK" >&2; exit 1; }
CXX=$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang++ | head -1)
STRIP=$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip | head -1)
mkdir -p out
"$CXX" -std=c++17 -O2 -fPIC -shared -fvisibility=hidden -fvisibility-inlines-hidden \
  -ffunction-sections -fdata-sections -Wall -Wno-unused-function \
  -static-libstdc++ -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 \
  -o out/arm64-v8a.so src/main.cpp src/core.cpp third_party/and64inlinehook/And64InlineHook.cpp -llog
"$STRIP" --strip-unneeded out/arm64-v8a.so
ls -l out/arm64-v8a.so

CC=${CXX%++}
"$CC" -std=c11 -D_POSIX_C_SOURCE=200809L -O2 -Wall -Wextra -Wl,-z,max-page-size=16384 -o out/journal-buffer src/journal_buffer.c
"$STRIP" --strip-unneeded out/journal-buffer
