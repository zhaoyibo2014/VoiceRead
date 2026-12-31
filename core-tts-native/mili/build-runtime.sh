#!/usr/bin/env bash
# Rebuild the bundled ARM64 library on macOS or Linux. Requires rustup and the Android NDK.
set -euo pipefail
cd "$(dirname "$0")"
src=$PWD
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) exit 1 ;;
esac
ndk=${ANDROID_NDK_HOME:-"$ANDROID_HOME/ndk/27.2.12479018"}
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android29-clang"
export RUSTUP_TOOLCHAIN=1.101.0
cd "$work"
fetch() {
  curl -fsSL --retry 3 "https://codeload.github.com/kevinzhow/$1/tar.gz/$2" -o "$1.tgz"
  echo "$3  $1.tgz" | shasum -a 256 -c -
  mkdir "$1"
  tar -xzf "$1.tgz" --strip-components=1 -C "$1"
}
fetch mili-tts refs/tags/v0.2.0 e44ceaf1c99d38a33506ddfa13794cb0e660a69a0c81b55f94d8487f24e981f0
fetch chibi_tts_flutter 025bf301ebbef8c6393328d8d6e7eb2060763461 25f52d1d7e4fd95a0ae64eace92e909f8178d750c58f2a58e03256389e4cbe2d
sed -i.bak 's|^chibi-core = { git = .*|chibi-core = { path = "../../chibi_tts_flutter/rust/crates/core", optional = true }|' mili-tts/zh_frontend/Cargo.toml
cd chibi_tts_flutter
patch -p1 < "$src/share-frontend.patch"
cd rust
sed -i.bak 's|^zh_frontend = { git = .*|zh_frontend = { path = "../../mili-tts/zh_frontend", features = ["neural-yomi"] }|' Cargo.toml
cp "$src/Cargo.lock" .
cargo build --locked --release --lib --target aarch64-linux-android
out="$src/../src/main/jniLibs/arm64-v8a"
mkdir -p "$out"
"$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER" -shared -fPIC -O2 -s -Wall -Werror \
  -Wl,-z,max-page-size=16384 -Wl,-z,defs -Wl,--gc-sections -Wl,--exclude-libs,ALL \
  -Wl,-soname,libvoiceread_mili.so -Iinclude "$src/mili_jni.c" \
  target/aarch64-linux-android/release/libchibi_tts_ffi.a -ldl -lm -llog -o "$out/libvoiceread_mili.so"
