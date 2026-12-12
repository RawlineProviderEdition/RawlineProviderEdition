#!/usr/bin/env bash
# MRTT 2.4: its go_client (libmrtt.so) and MDTT client (libmdtt.so, TURN over DNS for server bindings).
# Rawline's own launch and packet path come from the desktop's script/prepare_mrtt.py and mrtt/.
set -euo pipefail
ABI=${1:?Android ABI is required}
ROOT=$(pwd)
MRTT=57ffa81a7545d405689f5513fa99e36124a4787f
RAWLINE=339ece3e03ff59e9c71a734f05318131edc7cca6
case "$ABI" in
  arm64-v8a) ARCH=arm64; CLANG=aarch64-linux-android ;;
  armeabi-v7a) ARCH=arm; export GOARM=7; CLANG=armv7a-linux-androideabi ;;
  x86_64) ARCH=amd64; CLANG=x86_64-linux-android ;;
  *) exit 2 ;;
esac
SOURCE=$(mktemp -d)
trap 'rm -rf -- "$SOURCE"' EXIT
fetch_source() {
  git init -q "$1"
  git -C "$1" fetch -q --depth=1 "$2" "$3"
  git -C "$1" checkout -q --detach FETCH_HEAD
  test "$(git -C "$1" rev-parse HEAD)" = "$3"
}
fetch_source "$SOURCE/mrtt" https://github.com/ttrroyy/MRTT.git "$MRTT"
fetch_source "$SOURCE/Rawline" https://github.com/ttrroyy/Rawline.git "$RAWLINE"
python3 "$SOURCE/Rawline/script/prepare_mrtt.py" "$SOURCE/mrtt/go_client"
(cd "$SOURCE/mrtt/go_client"; CGO_ENABLED=0 go test -count=1 -run 'MRTT|Mrtt|Config' .)
export GOOS=android GOARCH="$ARCH" CGO_ENABLED=1
export CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/${CLANG}24-clang"
OUT="$ROOT/deployment/mrtt/$ABI"
mkdir -p "$OUT"
FLAGS='-s -w -checklinkname=0 -linkmode=external -extldflags=-Wl,-z,max-page-size=16384'
(cd "$SOURCE/mrtt/go_client"; go build -buildvcs=false -trimpath -buildmode=pie -ldflags="$FLAGS" -o "$OUT/libmrtt.so" .)
(cd "$SOURCE/mrtt/mdtt"; go build -buildvcs=false -mod=readonly -trimpath -buildmode=pie -ldflags="$FLAGS" -o "$OUT/libmdtt.so" ./cmd/client)
for binary in "$OUT/libmrtt.so" "$OUT/libmdtt.so"; do
  "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$binary" | grep -q 'Type:.*DYN'
done
cp "$SOURCE/mrtt/LICENSE" "$OUT/MRTT-LICENSE"
printf 'MRTT %s\nRawline %s\nAndroid ABI %s\n' "$MRTT" "$RAWLINE" "$ABI" > "$OUT/SOURCES.txt"
(cd "$OUT"; sha256sum libmrtt.so libmdtt.so > SHA256SUMS)
python3 - "$OUT" "$MRTT" "$RAWLINE" "$ABI" <<'PY'
from pathlib import Path
import hashlib,json,os,sys
metadata={'build_commit':os.environ['GITHUB_SHA'],'abi':sys.argv[4],'mrtt_commit':sys.argv[2],'core_commit':sys.argv[3],
          'inputs':{name:hashlib.sha256(Path(name).read_bytes()).hexdigest() for name in ['scripts/build_mrtt.sh']}}
(Path(sys.argv[1])/'MRTT.json').write_text(json.dumps(metadata,indent=2)+'\n')
PY
tar -czf "$ROOT/rawline-mrtt-${GITHUB_SHA:0:8}-$ABI.tar.gz" -C "$OUT" libmrtt.so libmdtt.so MRTT-LICENSE MRTT.json SOURCES.txt SHA256SUMS
