#!/usr/bin/env bash
# Compile the native disk scanner (src/main/jni/scan.c) into a PIE executable
# shipped as app/src/main/jniLibs/<abi>/libscan.so.
#
# Why not externalNativeBuild / ndk-build?
#   The scanner is executed as a standalone binary (and via `su` for root scans of
#   /data). It must therefore be a real PIE executable: an entry point plus a
#   program interpreter (dynamic linker). ndk-build's BUILD_SHARED_LIBRARY yields a
#   .so with entry point 0x0 and no INTERP, which crashes with SIGILL when run.
#   BUILD_EXECUTABLE produces a correct PIE, but its output cannot be named "*.so",
#   and Gradle only packages lib/<abi>/*.so — so ndk-build can't produce a
#   packageable, runnable binary. Compiling directly (below) and dropping the
#   result into jniLibs sidesteps both problems. useLegacyPackaging=true in
#   build.gradle then extracts it to a runnable on-disk path.
#
# Re-run this whenever scan.c changes.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$REPO/app/src/main/jni/scan.c"
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/25.2.9519653}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
API=21

# abi -> clang target triple prefix
declare -a ABIS=("arm64-v8a" "armeabi-v7a" "x86" "x86_64")
declare -a CCS=("aarch64-linux-android" "armv7a-linux-androideabi" "i686-linux-android" "x86_64-linux-android")

for i in "${!ABIS[@]}"; do
  abi="${ABIS[$i]}"
  cc="$TOOLCHAIN/${CCS[$i]}${API}-clang"
  if [ ! -x "$cc" ]; then
    echo "skip $abi (no compiler at $cc)"
    continue
  fi
  out="$REPO/app/src/main/jniLibs/$abi/libscan.so"
  mkdir -p "$(dirname "$out")"
  "$cc" "$SRC" -o "$out" -pie -fPIE -O2
  echo "built $abi -> $out"
done
