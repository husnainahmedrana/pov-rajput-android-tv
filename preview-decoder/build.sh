#!/usr/bin/env bash
# Builds Nabrio's seek-preview decoder for both Android ABIs into app/src/main/jniLibs (needs the Android NDK).
# FFMPEG_LIBS: a folder with <abi>/libavcodec.so and libavutil.so to link against: the lib/ folder of any Nabrio APK, unzipped.
set -euo pipefail
cd "$(dirname "$0")"
NDK_BIN="${NDK_BIN:-C:/src/_tools/ndk/toolchains/llvm/prebuilt/windows-x86_64/bin}"
for spec in "arm64-v8a:aarch64-linux-android26" "armeabi-v7a:armv7a-linux-androideabi26"; do
  IFS=: read -r ABI TRIPLE <<< "$spec"
  "$NDK_BIN/clang.exe" --target="$TRIPLE" -O3 -ffast-math -fPIC -shared -Wall -Wno-misleading-indentation -Wl,-z,max-page-size=16384 -Wl,-soname,libnabriothumbs.so -s \
    -o "../app/src/main/jniLibs/$ABI/libnabriothumbs.so" thumbs.c "$FFMPEG_LIBS/$ABI/libavcodec.so" "$FFMPEG_LIBS/$ABI/libavutil.so" -Wl,--allow-shlib-undefined -lm
done
