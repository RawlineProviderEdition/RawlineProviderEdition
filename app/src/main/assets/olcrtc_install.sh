#!/usr/bin/env bash
set -euo pipefail
umask 077

action=$1
id=$2
room=${3:-}
# The call service: a Jitsi room the user gives, or VK Teams, whose guest call the server makes itself when no
# invite is given. VK Teams is Rawline's olcRTC provider: its two Go files come base64-encoded in the next arguments.
provider=${4:-jitsi}
teams_auth=${5:-}
teams_engine=${6:-}
[[ $id =~ ^[a-fA-F0-9-]{36}$ ]] || exit 2
[[ $provider == jitsi || $provider == vkteams ]] || exit 2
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
[[ $action == install ]] || exit 2
if [[ $provider == jitsi ]]; then
    [[ $room =~ ^https://[a-zA-Z0-9.-]+(:[0-9]{1,5})?/[a-zA-Z0-9._/-]+$ ]] || exit 2
else
    [[ -z $room || $room =~ ^https://calls\.myteam\.mail\.ru/join/[a-zA-Z0-9_-]+$ ]] || exit 2
    [[ -n $teams_auth && -n $teams_engine ]] || exit 2
fi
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
download https://codeload.github.com/ghostlane-project/olcrtc/tar.gz/00189effcb03c7a3ca1f5a8d0dc46b8f64283b7e "$stage/source.tar.gz" 3a7f98f9ff77726e84b9f2a995401416097dcc405e023f1edfc4621e670c7ac5
mkdir "$stage/source"
tar -xzf "$stage/go.tar.gz" -C "$stage"
tar -xzf "$stage/source.tar.gz" -C "$stage/source" --strip-components=1
if [[ $provider == vkteams ]]; then
    # The edits of Rawline's script/olcrtc/patch/hook.py, on the pinned source checked above.
    src=$stage/source/internal
    printf '%s' "$teams_auth" | base64 -d >"$src/auth/vkcalls/vkteams.go"
    printf '%s' "$teams_engine" | base64 -d >"$src/engine/vkcalls/vkteams_engine.go"
    # GNU sed only (perl is missing on some minimal images); each edit is checked below.
    sed -i 's/^\tregister("vkcalls", authVKCalls\.New())$/&\n\tregister("vkteams", authVKCalls.NewTeams())/' "$src/engine/builtin/builtin.go"
    sed -i 's/^\tq\.Set("clientType", "VK")$/\tif q.Get("clientType") == "" {\n\t\tq.Set("clientType", "VK")\n\t}/' "$src/engine/vkcalls/signaling.go"
    sed -i '/"mediaSettings": map\[string\]any{"isAudioEnabled": false, "isVideoEnabled": false,$/{N;N;s/"mediaSettings": map\[string\]any{"isAudioEnabled": false, "isVideoEnabled": false,\n[[:space:]]*"isScreenSharingEnabled": false, "isFastScreenSharingEnabled": false,\n[[:space:]]*"isAudioSharingEnabled": false, "isAnimojiEnabled": true},/"mediaSettings": rawlineMediaSettings(s.endpoint),/}' "$src/engine/vkcalls/vkcalls.go"
    grep -q 'register("vkteams"' "$src/engine/builtin/builtin.go"
    grep -q 'q.Get("clientType") == ""' "$src/engine/vkcalls/signaling.go"
    grep -q 'rawlineMediaSettings(s.endpoint)' "$src/engine/vkcalls/vkcalls.go"
fi
(cd "$stage/source"; GOTOOLCHAIN=local GOWORK=off CGO_ENABLED=0 "$stage/go/bin/go" build -mod=readonly -trimpath -o "$stage/olcrtc" ./cmd/olcrtc)
key=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
if [[ -f $dir/config.json ]]; then
    cp "$dir/config.json" "$stage/old.json"
    cp "$dir/olcrtc" "$stage/old.bin"
    previous=$(sed -n 's/.*"key":"\([0-9a-f]\{64\}\)".*/\1/p' "$stage/old.json")
    if [[ ${#previous} == 64 ]]; then key=$previous; fi
    # A reinstall keeps the server's VK Teams call, so the profiles' link stays valid.
    if [[ $provider == vkteams && -z $room ]]; then
        room=$(sed -n 's/.*"provider":"vkteams".*"id":"\(https:\/\/calls\.myteam\.mail\.ru\/join\/[a-zA-Z0-9_-]*\)".*/\1/p' "$stage/old.json")
    fi
fi
# olcRTC needs a resolver (net.dns): the VPS's own, as its other services use; 1.1.1.1 when it names none.
# 127.0.0.53 (systemd-resolved) and 169.254.169.253/.254 (AWS, GCP) are such resolvers; an IPv6 link-local
# address needs its interface, which net.dns cannot carry.
dns=$(awk '$1 == "nameserver" {print $2; exit}' /etc/resolv.conf 2>/dev/null || true)
if [[ $dns =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}$ ]]; then dns=$dns:53
elif [[ $dns =~ ^[0-9a-fA-F:]+$ && $dns == *:* && ! ${dns,,} =~ ^fe[89ab][0-9a-f]: ]]; then dns=[$dns]:53
else dns=1.1.1.1:53; fi
if [[ $provider == vkteams && -z $room ]]; then
    printf '{"mode":"gen","auth":{"provider":"vkteams"},"net":{"transport":"vp8channel","dns":"%s"},"gen":{"amount":1}}\n' "$dns" >"$stage/gen.json"
    room=$("$stage/olcrtc" "$stage/gen.json" | grep -m1 -oE '^https://calls\.myteam\.mail\.ru/join/[a-zA-Z0-9_-]+$' || true)
    [[ -n $room ]] || { echo 'olcRTC: VK Teams did not create a call' >&2; exit 1; }
fi
transport=datachannel
if [[ $provider == vkteams ]]; then transport=vp8channel; fi
if [[ -f $unit ]]; then cp "$unit" "$stage/old.unit"; fi
printf '{"mode":"srv","auth":{"provider":"%s"},"room":{"id":"%s"},"crypto":{"key":"%s"},"net":{"transport":"%s","dns":"%s"}}\n' "$provider" "$room" "$key" "$transport" "$dns" >"$stage/config.json"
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
printf 'OLCRTC_ROOM=%s\n' "$room"
