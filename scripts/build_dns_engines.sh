#!/usr/bin/env bash
# CottenDNS, Soar, OpenFlux and the wlruscfd/openflux-server fork (OpenFlux Key): their own
# clients behind the authenticated loopback SOCKS5 bridge, pinned and built apart from the other
# transports, which stay as they are. This libopenflux.so replaces the one of the main archive.
set -euo pipefail
ABI=${1:?Android ABI is required}
ROOT=$(pwd)
case "$ABI" in
  arm64-v8a) ARCH=arm64; CLANG=aarch64-linux-android ;;
  armeabi-v7a) ARCH=arm; export GOARM=7; CLANG=armv7a-linux-androideabi ;;
  x86_64) ARCH=amd64; CLANG=x86_64-linux-android ;;
  *) exit 2 ;;
esac
export GOOS=android GOARCH="$ARCH" CGO_ENABLED=1
export CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/${CLANG}24-clang"
test -x "$CC"
SOURCE=$(mktemp -d "${RUNNER_TEMP:?}/rawline-dns.XXXXXX")
OUT="$ROOT/deployment/dns/$ABI"
mkdir -p "$OUT"
fetch_source() {
  local folder=$1 url=$2 revision=$3
  git init -q "$folder"
  git -C "$folder" fetch -q --depth=1 "$url" "$revision"
  git -C "$folder" checkout -q --detach FETCH_HEAD
  test "$(git -C "$folder" rev-parse HEAD)" = "$revision"
}
FLAGS='-s -w -linkmode=external -extldflags=-Wl,-z,max-page-size=16384'
COTTENDNS=ac8e86ed83a5006ab320468daaebe759d9574da6
fetch_source "$SOURCE/cottendns" https://github.com/TaJirax/cottenDNS.git "$COTTENDNS"
mkdir -p "$SOURCE/cottendns/cmd/rawline-cottendns"
cp "$ROOT/carriers/cottendns/"*.go "$SOURCE/cottendns/cmd/rawline-cottendns/"
(cd "$SOURCE/cottendns"; python3 "$ROOT/carriers/cottendns/patch/prepare_cottendns.py"; env -u GOARM -u CC GOOS= GOARCH= CGO_ENABLED=0 go test ./internal/client -run PingLeavesReset)
(cd "$SOURCE/cottendns"; env -u GOARM -u CC GOOS= GOARCH= CGO_ENABLED=0 go test ./cmd/rawline-cottendns)
(cd "$SOURCE/cottendns"; go build -trimpath -buildvcs=false -buildmode=pie -ldflags="$FLAGS" -o "$OUT/libcottendns.so" ./cmd/rawline-cottendns)
cp "$SOURCE/cottendns/LICENSE" "$OUT/CottenDNS-LICENSE"
# MasterDNS with the retransmission fix; this libmasterdns.so replaces the one of the main archive.
MASTERDNS=7198b45b86c7def2e226e41bcca3eca8ca2ea502
fetch_source "$SOURCE/masterdns" https://github.com/masterking32/MasterDnsVPN.git "$MASTERDNS"
mkdir -p "$SOURCE/masterdns/cmd/rawline-masterdns"
cp "$ROOT/carriers/masterdns/"*.go "$SOURCE/masterdns/cmd/rawline-masterdns/"
(cd "$SOURCE/masterdns"; python3 "$ROOT/carriers/masterdns/patch/prepare_masterdns.py"; env -u GOARM -u CC GOOS= GOARCH= CGO_ENABLED=0 go test ./internal/arq)
(cd "$SOURCE/masterdns"; go build -trimpath -buildvcs=false -buildmode=pie -ldflags="$FLAGS" -o "$OUT/libmasterdns.so" ./cmd/rawline-masterdns)
SOAR=8e947a7733796954418fbc0027d6f81ea8ec71fb
fetch_source "$SOURCE/soar" https://github.com/getlantern/soar.git "$SOAR"
mkdir -p "$SOURCE/soar/cmd/rawline-soar"
cp "$ROOT/carriers/soar/"*.go "$SOURCE/soar/cmd/rawline-soar/"
(cd "$SOURCE/soar"; go build -trimpath -buildvcs=false -buildmode=pie -ldflags="$FLAGS" -o "$OUT/libsoar.so" ./cmd/rawline-soar)
cp "$SOURCE/soar/LICENSE" "$OUT/Soar-LICENSE"
PION_DTLS=github.com/pion/dtls/v3@v3.1.16 # pion/dtls before 3.1.13 has known holes (GHSA-7c2r-jhm9-43vf, GHSA-jm57-r6vj-mwg9), upstream still pins 3.1.9.
# OpenFlux through its own mobile package, as the original Android app runs it (and as the main archive built it).
FLUX=0a4e645da6b38efea019ed92c7b46e4b17634d1b
fetch_source "$SOURCE/openflux" https://github.com/p1neappleXpress/OpenFlux.git "$FLUX"
mkdir -p "$SOURCE/openflux/mobile/cmd/rawline-openflux"
cp "$ROOT/carriers/openflux/"*.go "$SOURCE/openflux/mobile/cmd/rawline-openflux/"
(cd "$SOURCE/openflux/mobile"; env -u GOARM -u CC GOOS= GOARCH= CGO_ENABLED=0 go get "$PION_DTLS"; go build -trimpath -buildvcs=false -buildmode=pie -ldflags='-s -w -checklinkname=0' -o "$OUT/libopenflux.so" ./cmd/rawline-openflux)
cp "$SOURCE/openflux/LICENSE" "$OUT/OpenFlux-LICENSE"
# The fork's exit nodes frame traffic their own way: its profiles run through the fork's own bridge.
FLUXKEY=be7482d04eb7f80d87530226243cf86030225a0e
fetch_source "$SOURCE/openfluxkey" https://github.com/wlruscfd/openflux-server.git "$FLUXKEY"
mkdir -p "$SOURCE/openfluxkey/cmd/rawline-openfluxkey"
cp "$ROOT/carriers/openfluxkey/"*.go "$SOURCE/openfluxkey/cmd/rawline-openfluxkey/"
cp "$ROOT/carriers/openfluxkey/bridge/"*.go "$SOURCE/openfluxkey/bridge/"
(cd "$SOURCE/openfluxkey"; env -u GOARM -u CC GOOS= GOARCH= CGO_ENABLED=0 go get "$PION_DTLS"; go build -trimpath -buildvcs=false -buildmode=pie -ldflags='-s -w -checklinkname=0' -o "$OUT/libopenfluxkey.so" ./cmd/rawline-openfluxkey)
cp "$SOURCE/openfluxkey/LICENSE" "$OUT/OpenFluxKey-LICENSE"
for binary in "$OUT/"*.so; do
  "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$binary" | grep -q 'Type:.*DYN'
done
python3 - "$ABI" "$OUT" "$COTTENDNS" "$SOAR" "$FLUX" "$FLUXKEY" "$MASTERDNS" <<'PY'
import hashlib,json,subprocess,sys
from pathlib import Path
abi,out,cotten,soar,flux,fluxkey,masterdns=sys.argv[1],Path(sys.argv[2]),*sys.argv[3:8]
commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()
paths=sorted(p for folder in ('carriers/cottendns','carriers/masterdns','carriers/soar','carriers/openflux','carriers/openfluxkey') for p in Path(folder).rglob('*') if p.suffix in ('.go','.patch','.py'))
paths.append(Path('scripts/build_dns_engines.sh'))
inputs={p.as_posix():hashlib.sha256(p.read_bytes()).hexdigest() for p in paths}
(out/'DNS.json').write_text(json.dumps({'build_commit':commit,'abi':abi,'inputs':inputs},indent=2)+'\n')
(out/'SOURCES.txt').write_text(f'RawlineMobile DNS engines {commit}\nCottenDNS {cotten}\nSoar {soar}\nOpenFlux {flux}\nOpenFlux Key {fluxkey}\nMasterDnsVPN {masterdns}\nAndroid ABI {abi}\n')
(out/'SHA256SUMS').write_text(''.join(f'{hashlib.sha256((out/n).read_bytes()).hexdigest()}  {n}\n' for n in ('libcottendns.so','libsoar.so','libopenflux.so','libopenfluxkey.so','libmasterdns.so')))
PY
tar -C "$OUT" -czf "rawline-dns-$(git rev-parse --short=8 HEAD)-$ABI.tar.gz" \
  libcottendns.so libsoar.so libopenflux.so libopenfluxkey.so libmasterdns.so CottenDNS-LICENSE Soar-LICENSE OpenFlux-LICENSE OpenFluxKey-LICENSE \
  DNS.json SOURCES.txt SHA256SUMS
