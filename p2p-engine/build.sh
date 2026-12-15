#!/usr/bin/env bash
# Builds Nabrio's P2P engine for both Android ABIs into app/src/main/jniLibs (needs Go and the Android NDK).
# The C++ runtime (go-libutp) is linked in statically: a standalone program gets no libc++_shared.so on Android.
# NDK: a path without spaces (cgo can't take one), e.g. a junction C:\src\_tools\ndk -> the SDK's ndk\<version>.
set -euo pipefail
cd "$(dirname "$0")"
NDK_BIN="${NDK_BIN:-C:/src/_tools/ndk/toolchains/llvm/prebuilt/windows-x86_64/bin}"
for spec in "arm64:arm64-v8a::aarch64-linux-android24" "arm:armeabi-v7a:7:armv7a-linux-androideabi24"; do
  IFS=: read -r GA ABI ARM TRIPLE <<< "$spec"
  mkdir -p "../app/src/main/jniLibs/$ABI"
  CC="$NDK_BIN/$TRIPLE-clang.cmd" CXX="$NDK_BIN/$TRIPLE-clang++.cmd" CGO_LDFLAGS="-static-libstdc++" CGO_ENABLED=1 GOOS=android GOARCH="$GA" GOARM="$ARM" \
    go build -tags nowebtorrent -trimpath -ldflags="-s -w -checklinkname=0" -o "../app/src/main/jniLibs/$ABI/libnabriop2p.so" .
done
