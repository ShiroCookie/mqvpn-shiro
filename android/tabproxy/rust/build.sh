#!/usr/bin/env bash
# Builds libtabproxy.so for arm64-v8a into ../src/main/jniLibs.
# Needs the NDK (ANDROID_HOME) and either the rustup target aarch64-linux-android
# or rust-src in the sysroot (then std is built from source: -Zbuild-std).
set -euo pipefail
cd "$(dirname "$0")"
NDK_BIN=${ANDROID_HOME:-/opt/android-sdk}/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK_BIN/aarch64-linux-android26-clang
export CC_aarch64_linux_android=$NDK_BIN/aarch64-linux-android26-clang
export AR_aarch64_linux_android=$NDK_BIN/llvm-ar
if rustup target list --installed 2>/dev/null | grep -q aarch64-linux-android; then
    cargo build --release --target aarch64-linux-android
else
    RUSTC_BOOTSTRAP=1 cargo build --release --target aarch64-linux-android -Zbuild-std=std,panic_abort
fi
mkdir -p ../src/main/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/libtabproxy.so ../src/main/jniLibs/arm64-v8a/
ls -la ../src/main/jniLibs/arm64-v8a/
