#!/usr/bin/env bash
set -euo pipefail

ABIS_CSV="${RAWLINE_ABIS:-arm64-v8a,armeabi-v7a}"
export RAWLINE_ABIS="$ABIS_CSV"
IFS=',' read -r -a TARGET_ABIS <<< "$ABIS_CSV"

CACHE_OK=true
for ABI in "${TARGET_ABIS[@]}"; do
  for f in \
    "deployment/carriers/$ABI/libqwdtt.so" \
    "deployment/carriers/$ABI/libfreeturn.so" \
    "deployment/carriers/$ABI/libolcrtc.so" \
    "deployment/carriers/$ABI/libaivpn.so" \
    "deployment/carriers/$ABI/libsstp.so" \
    "app/src/main/assets/carrier-licenses/$ABI/qWDTT-SOURCES.txt" \
    "app/src/main/assets/carrier-licenses/$ABI/FreeTurn-SOURCES.txt" \
    "app/src/main/assets/carrier-licenses/$ABI/olcRTC-SOURCES.txt"; do
    if [ ! -s "$f" ]; then
      CACHE_OK=false
      break 2
    fi
  done
done

if [ "$CACHE_OK" = "true" ]; then
  echo "Restored all staged native transports and carriers from cache (${ABIS_CSV})"
  exit 0
fi

echo "Cache miss: staging native transports and building qWDTT, FreeTurn, and olcRTC in parallel..."
python3 scripts/stage_native_transports.py

if [ ! -x /tmp/go-1.27.4/bin/go ]; then
  mkdir -p /tmp/go-1.27.4
  curl -fsSL --retry 3 "https://go.dev/dl/go1.27.4.linux-amd64.tar.gz" \
    | tar -C /tmp/go-1.27.4 --strip-components=1 -xzf -
fi
export PATH="/tmp/go-1.27.4/bin:$HOME/go/bin:$PATH"

NDK_DIR="$ANDROID_HOME/ndk/28.2.13676358"
if [ ! -d "$NDK_DIR" ]; then
  yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;28.2.13676358" > /dev/null || test -d "$NDK_DIR"
fi
export ANDROID_NDK_HOME="$NDK_DIR"

bash scripts/build_qwdtt145.sh "${TARGET_ABIS[@]}" &
PID_QWDTT=$!

bash scripts/build_olcrtc.sh "${TARGET_ABIS[@]}" &
PID_OLC=$!

FT_PIDS=()
for ABI in "${TARGET_ABIS[@]}"; do
  bash scripts/build_freeturn.sh "$ABI" &
  FT_PIDS+=($!)
done

wait "$PID_QWDTT"
wait "$PID_OLC"
for pid in "${FT_PIDS[@]}"; do
  wait "$pid"
done
rm -f rawline-freeturn-*.tar.gz

for ABI in "${TARGET_ABIS[@]}"; do
  test -s "deployment/qwdtt145/$ABI/libqwdtt.so"
  cp "deployment/qwdtt145/$ABI/libqwdtt.so" "deployment/carriers/$ABI/libqwdtt.so"
  cp "deployment/qwdtt145/$ABI/SOURCES.txt" "app/src/main/assets/carrier-licenses/$ABI/qWDTT-SOURCES.txt"

  (cd "deployment/freeturn/$ABI"; sha256sum -c SHA256SUMS)
  cp "deployment/freeturn/$ABI/libfreeturn.so" "deployment/carriers/$ABI/"
  cp "deployment/freeturn/$ABI/FreeTurn-LICENSE" "app/src/main/assets/carrier-licenses/$ABI/"
  cp "deployment/freeturn/$ABI/SOURCES.txt" "app/src/main/assets/carrier-licenses/$ABI/FreeTurn-SOURCES.txt"

  (cd "deployment/olcrtc/$ABI"; sha256sum -c SHA256SUMS)
  cp "deployment/olcrtc/$ABI/libolcrtc.so" "deployment/carriers/$ABI/"
  cp "deployment/olcrtc/$ABI/OLCRTC-LICENSE" "app/src/main/assets/carrier-licenses/$ABI/"
  cp "deployment/olcrtc/$ABI/SOURCES.txt" "app/src/main/assets/carrier-licenses/$ABI/olcRTC-SOURCES.txt"
done
