#!/usr/bin/env bash
set -euo pipefail
umask 077

action=$1
id=$2
room=${3:-}
[[ $id =~ ^[a-fA-F0-9-]{36}$ ]] || exit 2
service="rawline-olcrtc-$id.service"
unit="/etc/systemd/system/$service"
dir="/opt/rawline-olcrtc/$id"

install -d -m 0755 /opt/rawline-olcrtc
exec 9>/opt/rawline-olcrtc/.install.lock
flock -w 60 9

if [[ $action == remove ]]; then
    if [[ -f $unit ]]; then
        systemctl disable --now "$service"
        rm -- "$unit"
        systemctl daemon-reload
    fi
    if [[ -d $dir ]]; then
        rm -f -- "$dir/olcrtc" "$dir/config.json"
        rmdir -- "$dir"
    fi
    exit
fi
[[ $action == install && $room =~ ^https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?/[a-zA-Z0-9._/-]+$ ]] || exit 2
case "$(uname -m)" in
    x86_64) arch=amd64; go_sha=ecbadb99091a3f46e31f5f934b068b1864eafa7995211b39eaddf76996045fe5 ;;
    aarch64) arch=arm64; go_sha=94f3e30b8e374bc285e7dadc11e0865726b9bc6e85b841ccceaabc0214c6b7c8 ;;
    *) echo 'olcRTC requires an x86_64 or aarch64 Linux server' >&2; exit 2 ;;
esac

stage=$(mktemp -d /opt/rawline-olcrtc/.install.XXXXXXXX)
committing=0
rollback() {
    if [[ $committing == 1 ]]; then
        systemctl disable --now "$service" || true
        if [[ -f $stage/old.unit ]]; then
            install -m 0644 "$stage/old.unit" "$unit"
        else
            rm -f -- "$unit"
        fi
        if [[ -f $stage/old.json ]]; then
            install -m 0600 "$stage/old.json" "$dir/config.json"
            install -m 0755 "$stage/old.bin" "$dir/olcrtc"
        else
            rm -f -- "$dir/olcrtc" "$dir/config.json"
        fi
        systemctl daemon-reload
        if [[ -f $stage/old.unit ]]; then systemctl enable --now "$service" || true; fi
    fi
    rm -rf -- "$stage"
}
trap rollback EXIT
trap 'exit 130' INT TERM HUP

download() {
    curl -fsSL --retry 2 --connect-timeout 15 --max-time 180 "$1" -o "$2"
    printf '%s  %s\n' "$3" "$2" | sha256sum --check --status
}
download "https://go.dev/dl/go1.27.2.linux-$arch.tar.gz" "$stage/go.tar.gz" "$go_sha"
download https://codeload.github.com/ghostlane-project/olcrtc/tar.gz/02ae1fdc12431f0e57c2ed4384afd7fd68296406 "$stage/source.tar.gz" 06f75d3e76206657a61643e19c228a57ec333098ed28bdbfdf8df1b7b9395029
mkdir "$stage/source"
tar -xzf "$stage/go.tar.gz" -C "$stage"
tar -xzf "$stage/source.tar.gz" -C "$stage/source" --strip-components=1
(cd "$stage/source"; GOTOOLCHAIN=local GOWORK=off CGO_ENABLED=0 "$stage/go/bin/go" build -mod=readonly -trimpath -o "$stage/olcrtc" ./cmd/olcrtc)
key=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
if [[ -f $dir/config.json ]]; then
    cp "$dir/config.json" "$stage/old.json"
    cp "$dir/olcrtc" "$stage/old.bin"
    previous=$(sed -n 's/.*"key":"\([0-9a-f]\{64\}\)".*/\1/p' "$stage/old.json")
    if [[ ${#previous} == 64 ]]; then key=$previous; fi
fi
if [[ -f $unit ]]; then cp "$unit" "$stage/old.unit"; fi
printf '{"mode":"srv","auth":{"provider":"jitsi"},"room":{"id":"%s"},"crypto":{"key":"%s"},"net":{"transport":"datachannel","dns":"1.1.1.1:53"}}\n' "$room" "$key" >"$stage/config.json"
cat >"$stage/unit" <<UNIT
[Unit]
Description=Rawline olcRTC
After=network-online.target
Wants=network-online.target

[Service]
Type=exec
DynamicUser=yes
NoNewPrivileges=yes
LoadCredential=config.json:$dir/config.json
ExecStart=$dir/olcrtc %d/config.json
Restart=on-failure
RestartSec=3

[Install]
WantedBy=multi-user.target
UNIT
committing=1
if [[ -f $unit ]]; then systemctl stop "$service"; fi
install -d -m 0755 "$dir"
install -m 0755 "$stage/olcrtc" "$dir/olcrtc"
install -m 0600 "$stage/config.json" "$dir/config.json"
install -m 0644 "$stage/unit" "$unit"
systemctl daemon-reload
systemctl enable --now "$service"
sleep 2
systemctl is-active --quiet "$service"
committing=0
printf 'OLCRTC_KEY=%s\n' "$key"
