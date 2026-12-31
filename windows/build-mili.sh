#!/usr/bin/env bash
# Git Bash on Windows, also usable for native integration tests on macOS/Linux.
set -euo pipefail
cd "$(dirname "$0")"
source_dir="$PWD/../core-tts-native/mili"
mkdir -p build
work=$(mktemp -d "$PWD/build/mili-XXXXXXXX")
trap 'rm -rf "$work"' EXIT
cd "$work"

fetch_source() {
  curl -fsSL --retry 3 "https://codeload.github.com/kevinzhow/$1/tar.gz/$2" -o "$1.tgz"
  if command -v sha256sum >/dev/null; then
    echo "$3  $1.tgz" | sha256sum -c -
  else
    echo "$3  $1.tgz" | shasum -a 256 -c -
  fi
  mkdir "$1"
  tar -xzf "$1.tgz" --strip-components=1 -C "$1"
}
fetch_source mili-tts refs/tags/v0.2.0 e44ceaf1c99d38a33506ddfa13794cb0e660a69a0c81b55f94d8487f24e981f0
fetch_source chibi_tts_flutter 025bf301ebbef8c6393328d8d6e7eb2060763461 25f52d1d7e4fd95a0ae64eace92e909f8178d750c58f2a58e03256389e4cbe2d
sed -i.bak 's|^chibi-core = { git = .*|chibi-core = { path = "../../chibi_tts_flutter/rust/crates/core", optional = true }|' mili-tts/zh_frontend/Cargo.toml
cd chibi_tts_flutter
tr -d '\r' < "$source_dir/share-frontend.patch" | git apply --no-index -
grep -q "Modified by VoiceRead" rust/src/engine.rs || exit 1
cd rust
sed -i.bak 's|^zh_frontend = { git = .*|zh_frontend = { path = "../../mili-tts/zh_frontend", features = ["neural-yomi"] }|' Cargo.toml
cp "$source_dir/Cargo.lock" .
cargo +1.101.0 build --locked --release --lib
case "$(uname -s)" in
  MINGW*|MSYS*) lib=chibi_tts_ffi.dll ;;
  Darwin) lib=libchibi_tts_ffi.dylib ;;
  Linux) lib=libchibi_tts_ffi.so ;;
  *) exit 1 ;;
esac
cp "target/release/$lib" "$work/../$lib"
