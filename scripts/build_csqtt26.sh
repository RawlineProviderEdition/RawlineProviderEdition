#!/usr/bin/env bash
# CSQTT 2.6 of SanityProtocol for one ABI, prepared by Rawline's script at THRONE_QWDTT_REF.
set -euo pipefail
ABI=${1:?Android ABI is required}
ROOT=$(pwd)
REF=$(sed -n 's/^THRONE_QWDTT_REF=//p' nb4a.properties | tr -d '\r[:space:]')
[[ "$REF" =~ ^[0-9a-f]{40}$ ]]
SANITY=c0f5605868fc29165a10fc330d927903343cd9b8
SOURCE=$(mktemp -d "${RUNNER_TEMP:?}/csqtt26.XXXXXX")
OUT="$ROOT/deployment/csqtt26/$ABI"
mkdir -p "$OUT"
fetch_source() {
  git init -q "$1"
  git -C "$1" fetch -q --depth=1 "$2" "$3"
  git -C "$1" checkout -q --detach FETCH_HEAD
  test "$(git -C "$1" rev-parse HEAD)" = "$3"
}
fetch_source "$SOURCE/csqtt" https://github.com/SanityProtocol/csqtt.git "$SANITY"
fetch_source "$SOURCE/desktop" https://github.com/ttrroyy/Rawline.git "$REF"
python3 "$SOURCE/desktop/script/prepare_csqtt.py" "$SOURCE/csqtt"
python3 scripts/prepare_private_csqtt.py "$SOURCE/csqtt"
rustup toolchain install 1.97.1 --profile minimal
# The host tests do not depend on the ABI.
if [[ "$ABI" == arm64-v8a ]]; then (cd "$SOURCE/csqtt/rust-client"; cargo +1.97.1 test --locked -- --test-threads=1); fi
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
(cd "$SOURCE/csqtt/rust-client"; cargo +1.97.1 ndk -t "$ABI" -P 26 build --release --locked)
cp "$CARGO_TARGET_DIR/$RUST/release/client" "$OUT/libcsqtt26.so"
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$OUT/libcsqtt26.so" | grep -q 'Type:.*DYN'
{ cat "$SOURCE/csqtt/LICENSE"; printf '\n'; cat "$SOURCE/csqtt/NOTICE"; } > "$OUT/CSQTT26-LICENSE"
printf 'CSQTT 2.6 %s\nRawline %s\nAndroid ABI %s\n' "$SANITY" "$REF" "$ABI" > "$OUT/SOURCES.txt"
(cd "$OUT"; sha256sum libcsqtt26.so CSQTT26-LICENSE SOURCES.txt > SHA256SUMS)
