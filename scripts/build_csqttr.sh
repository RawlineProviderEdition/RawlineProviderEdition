#!/usr/bin/env bash
set -euo pipefail
ABI=${1:?Android ABI is required}
ROOT=$(pwd)
REF=e2acdb2417b8796b9c368323920baffcf37bd018
COMPAT=84a2ce84dd4ac0716ceabd1b9a9ae455e6e86806
SOURCE=$(mktemp -d "${RUNNER_TEMP:?}/csqttr.XXXXXX")
OUT="$ROOT/deployment/csqttr/$ABI"
mkdir -p "$OUT"
fetch_source() {
  git init -q "$1"
  git -C "$1" fetch -q --depth=1 "$2" "$3"
  git -C "$1" checkout -q --detach FETCH_HEAD
  test "$(git -C "$1" rev-parse HEAD)" = "$3"
}
fetch_source "$SOURCE/compat" https://github.com/Afteroid/csqttr.git "$COMPAT"
fetch_source "$SOURCE/desktop" https://github.com/ttrroyy/Rawline.git "$REF"
python3 "$SOURCE/desktop/script/prepare_csqtt.py" "$SOURCE/compat"
python3 scripts/prepare_private_csqtt.py "$SOURCE/compat"
rustup toolchain install 1.97.1 --profile minimal
(cd "$SOURCE/compat/rust-client"; cargo +1.97.1 test --locked -- --test-threads=1)
case "$ABI" in
  arm64-v8a) export GOARCH=arm64; CLANG=aarch64-linux-android; RUST=aarch64-linux-android ;;
  armeabi-v7a) export GOARCH=arm GOARM=7; CLANG=armv7a-linux-androideabi; RUST=armv7-linux-androideabi ;;
  x86_64) export GOARCH=amd64; CLANG=x86_64-linux-android; RUST=x86_64-linux-android ;;
  *) exit 2 ;;
esac
export GOOS=android CGO_ENABLED=1
export CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/${CLANG}24-clang"
test -x "$CC"
if [[ "$ABI" == armeabi-v7a || "$ABI" == arm64-v8a ]]; then
  builtins=$("$CC" --print-libgcc-file-name)
  test -f "$builtins"
  llvm_nm="$(dirname "$CC")/llvm-nm"
  "$llvm_nm" --defined-only "$builtins" | grep ' __clear_cache$'
  if [[ "$ABI" == arm64-v8a ]]; then
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=$builtins"
  else
    export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-C link-arg=$builtins"
  fi
fi
rustup target add --toolchain 1.97.1 "$RUST"
cargo +1.97.1 install cargo-ndk --version 4.1.2 --locked --root "$RUNNER_TEMP/rawline-cargo-tools"
export PATH="$RUNNER_TEMP/rawline-cargo-tools/bin:$PATH"
export CARGO_TARGET_DIR="$SOURCE/rust-build"
(cd "$SOURCE/compat/rust-client"; cargo +1.97.1 ndk -t "$ABI" -P 26 build --release --locked)
cp "$CARGO_TARGET_DIR/$RUST/release/client" "$OUT/libcsqttr.so"
cp "$SOURCE/compat/LICENSE" "$OUT/CSQTTR-LICENSE"
printf 'Rawline %s\nCSQTTR %s\nAndroid ABI %s\nPrivate IPC %s\n' "$REF" "$COMPAT" "$ABI" "$GITHUB_SHA" > "$OUT/SOURCES.txt"
(cd "$OUT"; sha256sum *.so > SHA256SUMS)
for binary in "$OUT/"*.so; do
  "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$binary" | grep -q 'Type:.*DYN'
done
tar -czf "$ROOT/rawline-csqttr-${GITHUB_SHA:0:8}-$ABI.tar.gz" -C "$OUT" libcsqttr.so CSQTTR-LICENSE SOURCES.txt SHA256SUMS
