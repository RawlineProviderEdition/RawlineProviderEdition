#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
OLC=00189effcb03c7a3ca1f5a8d0dc46b8f64283b7e
SOURCE=$(mktemp -d)
trap 'rm -rf -- "$SOURCE"' EXIT
git init -q "$SOURCE"
git -C "$SOURCE" fetch -q --depth=1 https://github.com/ghostlane-project/olcrtc.git "$OLC"
git -C "$SOURCE" checkout -q --detach FETCH_HEAD
test "$(git -C "$SOURCE" rev-parse HEAD)" = "$OLC"
mkdir "$SOURCE/cmd/rawline-olcrtc"
cp carriers/olcrtc/*.go "$SOURCE/cmd/rawline-olcrtc/"
# VK Teams guest calls as the "vkteams" provider (carriers/olcrtc/patch/hook.py).
python3 carriers/olcrtc/patch/hook.py "$SOURCE"
(cd "$SOURCE"; OLCRTC_TEST_ALLOW_PRIVATE_TARGETS=1 go test -tags olcrtc_testhooks -count=1 ./cmd/rawline-olcrtc)

TOOLS="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
if (( $# == 0 )); then set -- arm64-v8a armeabi-v7a x86_64; fi
for ABI in "$@"; do
  case "$ABI" in
    arm64-v8a) ARCH=arm64; CLANG=aarch64-linux-android ;;
    armeabi-v7a) ARCH=arm; CLANG=armv7a-linux-androideabi ;;
    x86_64) ARCH=amd64; CLANG=x86_64-linux-android ;;
    *) echo "Unsupported ABI $ABI" >&2; exit 2 ;;
  esac
  OUT="$ROOT/deployment/olcrtc/$ABI"
  mkdir -p "$OUT"
  (cd "$SOURCE"; GOOS=android GOARCH="$ARCH" GOARM=7 CGO_ENABLED=1 CC="$TOOLS/${CLANG}24-clang" \
    go build -buildvcs=false -trimpath -buildmode=pie \
      -ldflags='-s -w -checklinkname=0 -linkmode=external -extldflags=-Wl,-z,max-page-size=16384' \
      -o "$OUT/libolcrtc.so" ./cmd/rawline-olcrtc)
  "$TOOLS/llvm-readelf" -h "$OUT/libolcrtc.so" | grep -q 'Type:.*DYN'
  { cat "$SOURCE/LICENSE"; printf '\n'; cat "$SOURCE/NOTICE"; } > "$OUT/OLCRTC-LICENSE"
  printf 'olcRTC %s\nAndroid ABI %s\n' "$OLC" "$ABI" > "$OUT/SOURCES.txt"
  (cd "$OUT"; sha256sum libolcrtc.so OLCRTC-LICENSE SOURCES.txt > SHA256SUMS)
done
