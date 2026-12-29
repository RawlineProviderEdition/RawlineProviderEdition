#!/usr/bin/env bash
set -euo pipefail
ROOT=$(pwd)
REF=$(sed -n 's/^THRONE_QWDTT_REF=//p' nb4a.properties | tr -d '\r[:space:]')
[[ "$REF" =~ ^[0-9a-f]{40}$ ]]
SOURCE=$(mktemp -d "${RUNNER_TEMP:-/tmp}/qwdtt145.XXXXXX")
trap 'rm -rf -- "$SOURCE"' EXIT
git init -q "$SOURCE"
git -C "$SOURCE" fetch -q --depth=1 https://github.com/ttrroyy/Rawline.git "$REF"
git -C "$SOURCE" checkout -q --detach FETCH_HEAD
test "$(git -C "$SOURCE" rev-parse HEAD)" = "$REF"
python3 scripts/prepare_qwdtt145.py "$SOURCE/qwdtt"
python3 scripts/prepare_android_qwdtt.py "$SOURCE/qwdtt"
python3 scripts/prepare_csqtt_compat_bridge.py "$SOURCE/qwdtt"
(cd "$SOURCE/qwdtt"; gofmt -w .; CGO_ENABLED=0 go test -run 'TestMobileSOCKS|TestPrivateBridgeConfig|TestTurnAccountServer|TestTeamsTurnAccountNeedsNoAccount|TestCSQTTTeamsNeedsTheTeamsProvider|TestTeamsMemoryCacheWithoutFile|TestAccountGroupsGetTheirOwnCalls|TestAccountRenewedMAXSession' -count=1 .)
NDK="$ANDROID_HOME/ndk/28.2.13676358"
if [ ! -d "$NDK" ]; then
  yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install 'ndk;28.2.13676358' > /dev/null || test -d "$NDK"
fi
if (( $# > 0 )); then
  ABIS=("$@")
elif [ -n "${RAWLINE_ABIS:-}" ]; then
  IFS=',' read -r -a ABIS <<< "$RAWLINE_ABIS"
else
  ABIS=(arm64-v8a armeabi-v7a)
fi
for ABI in "${ABIS[@]}"; do
  case "$ABI" in
    arm64-v8a) ARCH=arm64; CLANG=aarch64-linux-android ;;
    armeabi-v7a) ARCH=arm; CLANG=armv7a-linux-androideabi ;;
    x86_64) ARCH=amd64; CLANG=x86_64-linux-android ;;
  esac
  OUT="$ROOT/deployment/qwdtt145/$ABI"
  mkdir -p "$OUT"
  (cd "$SOURCE/qwdtt"; GOOS=android GOARCH="$ARCH" GOARM=7 CGO_ENABLED=1 \
    CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${CLANG}24-clang" \
    go build -trimpath -buildmode=pie -ldflags='-s -w -checklinkname=0' -o "$OUT/libqwdtt.so" .)
  "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$OUT/libqwdtt.so" | grep -q 'Type:.*DYN'
  printf 'Rawline %s\nAndroid ABI %s\nRawline qWDTT bridge with VK Teams (qWDTT v1.5.1 guest calls; CSQTT, FreeTurn and WDTT Plus TURN helper) (81179e5476d5a761872479383e82a7404f64beb0)\n' "$REF" "$ABI" > "$OUT/SOURCES.txt"
done
