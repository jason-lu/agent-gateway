#!/bin/bash
# Manages the shell sandboxes on the server. Run as root. Design and reasons:
# docs/compose/spec/react-agent-turn-loop.md S2.6.1.
#
#   sandbox.sh setup GROUP         once: OS user, rootless Docker, limits, firewall.
#                                  GROUP is the gateway's group; it may read the users file.
#   sandbox.sh load-image IMAGE    copy IMAGE from the server's normal Docker, restart sandboxes on it
#   sandbox.sh add USER            give a gateway user (exact login name) a sandbox
#   sandbox.sh remove USER [--delete-files]
#   sandbox.sh list
set -euo pipefail
umask 077

OS_USER=sandbox
MAX_USERS=10
FIRST_PORT=8901
DISK_SIZE=2G
USER_MEMORY=1g
USER_CPUS=1
USER_PIDS=256
TOTAL_MEMORY=3G
TOTAL_CPU=150%

CONF=/etc/agent-sandbox
USERS=$CONF/users.json
DATA=/var/lib/agent-sandbox
IMAGE=agent-shell:current

die() { echo "error: $*" >&2; exit 1; }
say() { echo "==> $*"; }

os_uid() { id -u "$OS_USER"; }

# Runs a command as the sandbox user, against its own Docker and systemd instance.
as_user() {
    local uid; uid=$(os_uid)
    (cd / && runuser -u "$OS_USER" -- env HOME="$(getent passwd "$OS_USER" | cut -d: -f6)" \
        XDG_RUNTIME_DIR="/run/user/$uid" DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$uid/bus" \
        DOCKER_HOST="unix:///run/user/$uid/docker.sock" "$@")
}
udocker() { as_user docker "$@"; }

# users.json: {"USER": {"port": 8901, "token": "..."}}, replaced atomically.
users() {
    python3 - "$USERS" "$@" <<'PY'
import json, os, sys
path, action, *args = sys.argv[1:]
with open(path, encoding="utf-8") as f:
    users = json.load(f)
if action == "names":
    print("\n".join(users))
elif action == "port":
    print(users[args[0]]["port"] if args[0] in users else "")
elif action == "token":
    print(users[args[0]]["token"])
elif action == "free-port":
    first, count = int(args[0]), int(args[1])
    used = {u["port"] for u in users.values()}
    print(next((p for p in range(first, first + count) if p not in used), ""))
else:
    if action == "set":
        users[args[0]] = {"port": int(args[1]), "token": os.environ["TOKEN"]}
    elif action == "delete":
        users.pop(args[0], None)
    old = os.stat(path)
    with open(path + ".new", "w", encoding="utf-8") as f:
        json.dump(users, f, ensure_ascii=False, indent=2)
    os.chown(path + ".new", old.st_uid, old.st_gid)
    os.chmod(path + ".new", 0o640)
    os.replace(path + ".new", path)
PY
}

# Files are kept under a hash of the name, so a new user can never get someone's old disk.
disk_id() { printf %s "$1" | sha256sum | cut -c1-16; }

need_setup() { [ -f "$USERS" ] || die "run '$0 setup GROUP' first"; }

setup() {
    local group=${1:-}
    [ -n "$group" ] && getent group "$group" >/dev/null || die "usage: $0 setup GROUP (an existing group)"
    # New homes are mounted while Docker runs; they only show up there with shared mounts.
    [[ $(findmnt -no PROPAGATION /) == shared* ]] || die "/ is not a shared mount (systemd's default)"
    say "packages"
    DEBIAN_FRONTEND=noninteractive apt-get install -y -q uidmap dbus-user-session slirp4netns nftables docker-ce-rootless-extras >/dev/null
    say "user $OS_USER"
    id "$OS_USER" >/dev/null 2>&1 || useradd --create-home --shell /usr/sbin/nologin "$OS_USER"
    local uid; uid=$(os_uid)
    grep -q "^$OS_USER:" /etc/subuid && grep -q "^$OS_USER:" /etc/subgid || die "$OS_USER has no subuid/subgid range"

    say "limits for all sandboxes together: $TOTAL_MEMORY memory, $TOTAL_CPU CPU"
    mkdir -p -m 755 "/etc/systemd/system/user-$uid.slice.d" "/etc/systemd/system/user@$uid.service.d"
    cat >"/etc/systemd/system/user-$uid.slice.d/agent-sandbox.conf" <<UNIT
[Slice]
MemoryMax=$TOTAL_MEMORY
MemorySwapMax=0
CPUQuota=$TOTAL_CPU
UNIT
    # No firewall, no sandboxes.
    cat >"/etc/systemd/system/user@$uid.service.d/agent-sandbox.conf" <<UNIT
[Unit]
Requires=agent-sandbox-firewall.service
After=agent-sandbox-firewall.service

[Service]
Delegate=cpu cpuset io memory pids
UNIT

    say "firewall"
    mkdir -p -m 750 "$CONF"
    chgrp "$group" "$CONF"
    local v4 v6
    v4=$(awk '$1 == "nameserver" && $2 !~ /:/ {print $2}' /etc/resolv.conf | paste -sd,)
    v6=$(awk '$1 == "nameserver" && $2 ~ /:/ && $2 !~ /%/ {print $2}' /etc/resolv.conf | paste -sd,)
    # All traffic of rootless containers leaves the host as processes of the sandbox user.
    # Traffic to any address of the host itself goes through "lo".
    cat >"$CONF/firewall.nft" <<NFT
table inet agent_sandbox
delete table inet agent_sandbox
table inet agent_sandbox {
    chain output {
        type filter hook output priority filter; policy accept;
        meta skuid != $uid accept
        ct state established,related accept
        ${v4:+ip daddr { $v4 \} meta l4proto { tcp, udp \} th dport 53 accept}
        ${v6:+ip6 daddr { $v6 \} meta l4proto { tcp, udp \} th dport 53 accept}
        oifname "lo" reject
        ip daddr { 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/3 } reject
        ip6 daddr { ::1, fc00::/7, fe80::/10, ff00::/8 } reject
        tcp dport 25 reject
    }
}
NFT
    cat >/etc/systemd/system/agent-sandbox-firewall.service <<UNIT
[Unit]
Description=Firewall for the shell sandboxes
After=network-pre.target nftables.service

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$(command -v nft) -f $CONF/firewall.nft
ExecReload=$(command -v nft) -f $CONF/firewall.nft

[Install]
WantedBy=multi-user.target
UNIT
    systemctl daemon-reload
    systemctl enable -q agent-sandbox-firewall.service
    # Not restart: that would also restart all sandboxes, which require this service.
    systemctl start agent-sandbox-firewall.service
    systemctl reload agent-sandbox-firewall.service

    say "rootless Docker"
    loginctl enable-linger "$OS_USER"
    systemctl start "user@$uid.service"
    local output
    output=$(as_user dockerd-rootless-setuptool.sh install 2>&1) || die "$output"
    as_user systemctl --user enable -q --now docker
    udocker info --format 'rootless Docker {{.ServerVersion}}, cgroup driver {{.CgroupDriver}}'

    mkdir -p -m 711 "$DATA" "$DATA/homes"
    mkdir -p -m 700 "$DATA/disks"
    [ -f "$USERS" ] || echo '{}' >"$USERS"
    chgrp "$group" "$USERS"
    chmod 640 "$USERS"
    say "done; next: $0 load-image IMAGE"
}

load_image() {
    local source=${1:-}
    [ -n "$source" ] || die "usage: $0 load-image IMAGE"
    docker image inspect "$source" >/dev/null || die "no image $source in the server's Docker"
    say "copying $source"
    docker save "$source" | udocker load -q
    udocker tag "$source" "$IMAGE"
    local name
    while IFS= read -r name; do
        [ -n "$name" ] || continue
        say "restarting sandbox of $name"
        start_container "$name" "$(users port "$name")" "$(users token "$name")"
    done < <(users names)
    udocker image prune -f >/dev/null
}

# Container user 1000 as seen from the host.
mapped_uid() { awk -F: -v u="$OS_USER" '$1 == u {print $2 + 999; exit}' "$1"; }

ensure_disk() {
    local id=$1 disk=$DATA/disks/$1.img home=$DATA/homes/$1
    if [ ! -f "$disk" ]; then
        say "creating a $DISK_SIZE home"
        fallocate -l "$DISK_SIZE" "$disk.new"
        mkfs.ext4 -q -m 0 -E "root_owner=$(mapped_uid /etc/subuid):$(mapped_uid /etc/subgid)" "$disk.new"
        mv "$disk.new" "$disk"
    fi
    mkdir -p -m 700 "$home"
    grep -qF "$disk " /etc/fstab || echo \
        "$disk $home ext4 loop,nosuid,nodev,nofail,x-systemd.before=user@$(os_uid).service 0 2" >>/etc/fstab
    systemctl daemon-reload
    mountpoint -q "$home" || mount "$home"
}

start_container() {
    local name=$1 port=$2 token=$3 id container
    id=$(disk_id "$name")
    container=sandbox-$((port - FIRST_PORT + 1))
    udocker rm -f "$container" >/dev/null 2>&1 || true
    udocker network inspect "$container" >/dev/null 2>&1 || udocker network create "$container" >/dev/null
    RUNNER_TOKEN=$token udocker run -d --name "$container" --hostname sandbox --restart unless-stopped --init \
        --network "$container" --publish "127.0.0.1:$port:8900" \
        --read-only --tmpfs /tmp:rw,nosuid,nodev,size=256m \
        --volume "$DATA/homes/$id:/home/agent" \
        --cap-drop ALL --security-opt no-new-privileges \
        --memory "$USER_MEMORY" --memory-swap "$USER_MEMORY" --cpus "$USER_CPUS" --pids-limit "$USER_PIDS" \
        --log-opt max-size=5m --log-opt max-file=2 \
        --env RUNNER_TOKEN "$IMAGE" >/dev/null || return 1
    for _ in {1..60}; do
        curl -fs --noproxy '*' -o /dev/null "http://127.0.0.1:$port/health" && return
        sleep 0.5
    done
    udocker logs --tail 20 "$container" >&2
    return 1
}

add() {
    local name=${1:-} port token
    [ -n "$name" ] || die "usage: $0 add USER"
    [ -z "$(users port "$name")" ] || die "$name already has a sandbox"
    udocker image inspect "$IMAGE" >/dev/null 2>&1 || die "no image yet; run '$0 load-image IMAGE'"
    port=$(users free-port "$FIRST_PORT" "$MAX_USERS")
    [ -n "$port" ] || die "all $MAX_USERS sandboxes are in use"
    token=$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')
    ensure_disk "$(disk_id "$name")"
    if ! start_container "$name" "$port" "$token"; then
        udocker rm -f "sandbox-$((port - FIRST_PORT + 1))" >/dev/null 2>&1 || true
        die "the sandbox did not start"
    fi
    TOKEN=$token users set "$name" "$port" # last, so the gateway only sees a working one
    say "$name has a sandbox on port $port"
}

remove() {
    local name=${1:-} option=${2:-} port id container
    [ -n "$name" ] || die "usage: $0 remove USER [--delete-files]"
    [ -z "$option" ] || [ "$option" = --delete-files ] || die "unknown option $option"
    port=$(users port "$name")
    id=$(disk_id "$name")
    if [ -n "$port" ]; then
        container=sandbox-$((port - FIRST_PORT + 1))
        users delete "$name" # first, so the gateway stops using it
        udocker rm -f "$container" >/dev/null
        udocker network rm "$container" >/dev/null
    elif [ ! -f "$DATA/disks/$id.img" ]; then
        die "$name has no sandbox"
    fi
    if [ -n "$option" ]; then
        ! mountpoint -q "$DATA/homes/$id" || umount "$DATA/homes/$id"
        sed -i "\|^$DATA/disks/$id.img |d" /etc/fstab
        rm -f "$DATA/disks/$id.img"
        rmdir "$DATA/homes/$id"
        systemctl daemon-reload
        say "removed $name and deleted their files"
    else
        say "removed $name; their files are kept and come back with 'add'"
    fi
}

list() {
    local name port
    while IFS= read -r name; do
        [ -n "$name" ] || continue
        port=$(users port "$name")
        printf '%s\tport %s\t%s\t%s\n' "$name" "$port" \
            "$(udocker ps -a --filter "name=^sandbox-$((port - FIRST_PORT + 1))\$" --format '{{.Status}}')" \
            "$(df -h --output=used,size "$DATA/homes/$(disk_id "$name")" | awk 'NR == 2 {print $1 " of " $2 " used"}')"
    done < <(users names)
}

[ "$(id -u)" = 0 ] || die "run as root"
action=${1:-}
shift || true
case $action in
    setup) setup "$@" ;;
    load-image) need_setup; load_image "$@" ;;
    add) need_setup; add "$@" ;;
    remove) need_setup; remove "$@" ;;
    list) need_setup; list ;;
    *) sed -n '2,/^set /{/^#/s/^# \{0,1\}//p}' "$0"; exit 1 ;;
esac
