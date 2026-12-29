#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$PWD"
ABIS_CSV="${RAWLINE_ABIS:-arm64-v8a,armeabi-v7a}"
IFS=',' read -r -a TARGET_ABIS <<< "$ABIS_CSV"

if [ ! -s app/libs/RawlineCore.aar ] || [ ! -s app/src/main/assets/schema/sing-box.json ]; then
  echo "Cache miss: building RawlineCore.aar and sing-box.json for ${ABIS_CSV}..."
  REF=$(sed -n 's/^THRONE_AAR_REF=//p' nb4a.properties | tr -d '\r[:space:]')
  if [ -z "$REF" ]; then
    REF=$(sed -n 's/^THRONE_CORE_REF=//p' nb4a.properties | tr -d '\r[:space:]')
  fi
  test -n "$REF"

  CORE_DIR="/tmp/Rawline-core"
  chmod -R u+w "$CORE_DIR" 2>/dev/null || true
  rm -rf "$CORE_DIR" || true
  git init -q "$CORE_DIR"
  git -C "$CORE_DIR" remote add origin https://github.com/ttrroyy/Rawline
  git -C "$CORE_DIR" fetch -q --depth 1 origin "$REF"
  git -C "$CORE_DIR" checkout -q --detach FETCH_HEAD

  if [ ! -x /tmp/go-1.27.2/bin/go ]; then
    mkdir -p /tmp/go-1.27.2
    curl -fsSL --retry 3 "https://go.dev/dl/go1.27.2.linux-amd64.tar.gz" \
      | tar -C /tmp/go-1.27.2 --strip-components=1 -xzf -
  fi
  export PATH="/tmp/go-1.27.2/bin:$HOME/go/bin:$PATH"

  python3 scripts/prepare_mobile_core.py "$CORE_DIR/core"
  python3 scripts/patch_mobile_trusttunnel.py "$CORE_DIR/core"
  python3 scripts/patch_mobile_socks.py "$CORE_DIR/core"
  python3 scripts/patch_mobile_xray_socks.py "$CORE_DIR/core"
  python3 scripts/patch_mobile_obfs.py "$CORE_DIR/core"
  python3 scripts/patch_mobile_warp.py "$CORE_DIR/core"

  NDK_DIR="$ANDROID_HOME/ndk/28.2.13676358"
  if [ ! -d "$NDK_DIR" ]; then
    yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "ndk;28.2.13676358" > /dev/null || test -d "$NDK_DIR"
  fi
  export ANDROID_NDK_HOME="$NDK_DIR"

  go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
  go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13

  GOMOBILE_TARGETS=""
  GOARCH_LIST=()
  for abi in "${TARGET_ABIS[@]}"; do
    case "$abi" in
      arm64-v8a) t="android/arm64"; a="arm64" ;;
      armeabi-v7a) t="android/arm"; a="arm" ;;
      x86_64) t="android/amd64"; a="amd64" ;;
      *) echo "Unsupported ABI: $abi"; exit 2 ;;
    esac
    GOMOBILE_TARGETS="${GOMOBILE_TARGETS:+${GOMOBILE_TARGETS},}${t}"
    GOARCH_LIST+=("$a")
  done

  (
    cd "$CORE_DIR/core"
    TAGS=$(sed -n 's/^TAGS="\(.*\)"$/\1/p' ../script/build_android.sh)
    test -n "$TAGS"
    for ARCH in "${GOARCH_LIST[@]}"; do
      GOOS=android GOARCH="$ARCH" CGO_ENABLED=1 go list -mod=readonly -deps -tags "$TAGS" ./mobile > /dev/null
    done
  )

  (
    cd "$CORE_DIR"
    sed -i \
      -e 's/ThroneCore.aar/RawlineCore.aar/g' \
      -e 's/-javapkg=io.throneproj/-javapkg=app.rawline.core/g' \
      -e 's/-libname=throne/-libname=rawline/g' \
      -e "s#^TARGET=\".*\"#TARGET=\"${GOMOBILE_TARGETS}\"#" \
      script/build_android.sh
    DEST="$REPO_ROOT/app/libs" bash script/build_android.sh
  )

  (
    cd "$CORE_DIR/core"
    CGO_ENABLED=0 go test -tags with_quic,with_utls,with_purego github.com/sagernet/sing-box/transport/trusttunnel ./mobile ./internal/warp -count=1
    CGO_ENABLED=0 go test github.com/sagernet/sing/protocol/socks github.com/xtls/xray-core/proxy/socks -count=1
    CGO_ENABLED=0 go test -tags with_purego ./internal/obfs ./internal/juicity ./internal/ssr ./internal/providergeo -count=1
    TAGS=$(sed -n 's/^TAGS="\(.*\)"$/\1/p' ../script/build_android.sh)
    OUT="$REPO_ROOT/app/src/main/assets/schema/sing-box.json"
    mkdir -p "$(dirname "$OUT")"
    CGO_ENABLED=0 go run -trimpath -ldflags=-checklinkname=0 -tags "$TAGS,with_purego" ./cmd/schemagen -o "$OUT"
  )
  chmod -R u+w "$CORE_DIR" 2>/dev/null || true
  rm -rf "$CORE_DIR" || true
else
  echo "Restored app/libs/RawlineCore.aar and sing-box.json from cache"
fi

# Always verify AAR exports, target ABIs, and schema JSON
test -s app/libs/RawlineCore.aar
unzip -l app/libs/RawlineCore.aar > /tmp/rawline-core-aar.txt
unzip -p app/libs/RawlineCore.aar classes.jar > /tmp/rawline-core-classes.jar
unzip -l /tmp/rawline-core-classes.jar > /tmp/rawline-core-classes.txt
grep -q 'app/rawline/core/mobile/Mobile.class' /tmp/rawline-core-classes.txt
grep -q 'app/rawline/core/mobile/ResolveRequest.class' /tmp/rawline-core-classes.txt
javap -classpath /tmp/rawline-core-classes.jar app.rawline.core.mobile.Mobile > /tmp/rawline-core-api.txt
grep -q 'fetchThroughProxy(' /tmp/rawline-core-api.txt
grep -q 'resolveDomains(' /tmp/rawline-core-api.txt
grep -q 'validateGeoFile(' /tmp/rawline-core-api.txt
grep -q 'go/Seq.class' /tmp/rawline-core-classes.txt
for abi in "${TARGET_ABIS[@]}"; do
  grep -q "jni/$abi/librawline.so" /tmp/rawline-core-aar.txt \
    || { echo "ERROR: RawlineCore.aar has no jni/$abi/librawline.so"; exit 1; }
done
python3 -c 'import json, sys; json.load(open(sys.argv[1]))' app/src/main/assets/schema/sing-box.json
