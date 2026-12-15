#!/bin/sh
# Сборка нативного агента для macOS (Apple Silicon): native/out/libmtga_ru.dylib
# Подключается десктопным MTGA RU через DYLD_INSERT_LIBRARIES (игра IL2CPP, GameAssembly.dylib).
set -e
cd "$(dirname "$0")"
mkdir -p out
clang++ -arch arm64 -mmacosx-version-min=11.0 -std=c++17 -O2 -fPIC -dynamiclib \
  -fvisibility=hidden -fvisibility-inlines-hidden -Wall -Wno-unused-function \
  -install_name @rpath/libmtga_ru.dylib -Wl,-dead_strip \
  -o out/libmtga_ru.dylib src/main.cpp src/core.cpp third_party/and64inlinehook/And64InlineHook.cpp
strip -x out/libmtga_ru.dylib
codesign --force --sign - out/libmtga_ru.dylib
ls -l out/libmtga_ru.dylib
