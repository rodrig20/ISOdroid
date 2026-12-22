#!/system/bin/sh

# Start the netboot server (PXE DHCP + TFTP + HTTP) as root.
# Usage: netboot_pxe_start.sh <job-file>
#
# The job file is written by the app (mode 600, in its cache dir) and holds
# shell-quoted assignments: NATIVE_DIR, WWW_SRC, IMAGE_PATH, IMAGE_NAME,
# IFACE, MAC, IP and HTTP_PORT. It is sourced and deleted at once.
#
# Last stdout line is the status: "Success" or "Error: ...".

# Run in init's mount namespace. In Magisk "requester"/isolated mode (and some
# KernelSU profiles) su only sees the calling app's data, so /data/local/tmp
# would be invisible. Falls through if nsenter is unavailable.
if [ -z "$ISODROID_NS" ] && [ -r /proc/1/ns/mnt ] && command -v nsenter >/dev/null 2>&1 \
    && nsenter --mount=/proc/1/ns/mnt -- true 2>/dev/null; then
    export ISODROID_NS=1
    exec nsenter --mount=/proc/1/ns/mnt -- "$0" "$@"
fi

JOB="$1"
if [ -z "$JOB" ] || [ ! -f "$JOB" ]; then
    echo "Error: netboot job file missing"
    exit 1
fi
. "$JOB"
rm -f "$JOB"

BASE=/data/local/tmp/isodroid-pxe
WWW="$BASE/www"
LOG="$BASE/netboot.log"
PIDFILE="$BASE/netboot.pid"
CONF="$BASE/server.conf"

if [ -x "$NATIVE_DIR/libisodroid_netboot.so" ]; then
    SERVER="$NATIVE_DIR/libisodroid_netboot.so"
else
    echo "Error: netboot server binary not found (bundle libisodroid_netboot.so in the app)"
    exit 1
fi

# Stop a previous instance.
if [ -f "$PIDFILE" ]; then
    PID=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$PID" ] && [ -d "/proc/$PID" ]; then
        kill "$PID" 2>/dev/null
        sleep 1
        [ -d "/proc/$PID" ] && kill -9 "$PID" 2>/dev/null
    fi
    rm -f "$PIDFILE"
fi

mkdir -p "$WWW" 2>/dev/null || {
    echo "Error: cannot create $WWW"
    exit 1
}
rm -f "$WWW"/* 2>/dev/null

# The boot script and the iPXE loader come from the app's own storage.
# A linked file stays a link: an image of several gigabytes must not be
# copied a second time, the phone would run out of space.
if [ -n "$WWW_SRC" ] && [ -d "$WWW_SRC" ]; then
    for f in "$WWW_SRC"/*; do
        [ -e "$f" ] || continue
        base=$(basename "$f")
        if [ -L "$f" ]; then
            ln -sf "$f" "$WWW/$base" 2>/dev/null || cp -f "$f" "$WWW/$base"
        else
            cp -f "$f" "$WWW/$base"
        fi
    done
fi

# An image is optional: with only the iPXE script the PC boots the menu.
# It is linked in, not copied: it can be several gigabytes.
if [ -n "$IMAGE_PATH" ]; then
    if [ ! -e "$IMAGE_PATH" ]; then
        echo "Error: image not found: $IMAGE_PATH"
        exit 1
    fi
    ln -sf "$IMAGE_PATH" "$WWW/$IMAGE_NAME" 2>/dev/null || {
        echo "Error: cannot link the image into $WWW"
        exit 1
    }
fi

sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\"'\"'/g")"; }

# Tools live in /system/bin, the app shell PATH may not have them.
GETPROP=getprop; [ -x /system/bin/getprop ] && GETPROP=/system/bin/getprop
SETTINGS=settings; [ -x /system/bin/settings ] && SETTINGS=/system/bin/settings
IPCMD=ip; [ -x /system/bin/ip ] && IPCMD=/system/bin/ip

# Android hides the MAC address from apps, so read it from sysfs as root.
# MAC_IFACE is the interface the phone advertises, it may differ from the
# interface the sockets are bound to ("all interfaces" mode).
IFACE_NAME="${IFACE-}"
MAC_IFACE_NAME="${MAC_IFACE:-$IFACE_NAME}"
MAC_ADDR="${MAC-}"
if [ -z "$MAC_ADDR" ] && [ -n "$MAC_IFACE_NAME" ] && [ -r "/sys/class/net/$MAC_IFACE_NAME/address" ]; then
    MAC_ADDR=$(cat "/sys/class/net/$MAC_IFACE_NAME/address" 2>/dev/null | tr -d '\r\n')
fi

# The phone relays to the router's DHCP server: the addresses still come
# from the router, the phone only adds the boot file options to the lease.
# The server that handed out our own lease is the one to talk to.
UPSTREAM=""
for PROP_IF in "$MAC_IFACE_NAME" "$IFACE_NAME"; do
    [ -n "$PROP_IF" ] || continue
    UPSTREAM=$($GETPROP "dhcp.$PROP_IF.server" 2>/dev/null | tr -d '\r\n')
    [ -n "$UPSTREAM" ] && break
done
if [ -z "$UPSTREAM" ]; then
    # Fall back to the default gateway: on a home router it is the DHCP
    # server as well.
    UPSTREAM=$($IPCMD route show default 2>/dev/null | head -n 1 | cut -d' ' -f3 | tr -d '\r\n')
fi

# Keep the display on: with the screen dark the Wi-Fi chip filters broadcast
# frames and the DHCP DISCOVER of a booting PC never reaches us.
OLD_TIMEOUT=$($SETTINGS get system screen_off_timeout 2>/dev/null | tr -d '\r\n')
if [ -n "$OLD_TIMEOUT" ] && [ "$OLD_TIMEOUT" != "null" ]; then
    echo "$OLD_TIMEOUT" > "$BASE/screen_timeout"
    $SETTINGS put system screen_off_timeout 2147483647 >/dev/null 2>&1
fi

umask 077
{
    echo "IFACE=$(sq "$IFACE_NAME")"
    echo "MAC=$(sq "$MAC_ADDR")"
    echo "IP=$(sq "${IP:-}")"
    echo "HTTP_PORT=$(sq "${HTTP_PORT:-8080}")"
    echo "WWW_DIR=$(sq "$WWW")"
    echo "DHCP_MODE=$(sq "${DHCP_MODE:-proxy}")"
    echo "BOOT_FILE=$(sq "${BOOT_FILE:-}")"
    echo "UPSTREAM=$(sq "$UPSTREAM")"
    echo "ROUTE_IFACE=$(sq "${ROUTE_IFACE:-$MAC_IFACE_NAME}")"
} > "$CONF"

: > "$LOG"
"$SERVER" "$CONF" </dev/null >>"$LOG" 2>&1 &
PID=$!
echo "$PID" > "$PIDFILE"

# Report success only once the ports are actually bound.
listening() {
    HEX=$(printf '%04X' "$1" 2>/dev/null)
    [ -n "$HEX" ] || return 1
    grep -qi ":${HEX} " /proc/net/udp /proc/net/tcp /proc/net/tcp6 2>/dev/null
}

i=0
while [ "$i" -lt 25 ]; do
    if [ ! -d "/proc/$PID" ]; then
        break
    fi
    if listening 67 && listening 69 && listening "${HTTP_PORT:-8080}"; then
        echo "Success"
        exit 0
    fi
    sleep 0.2 2>/dev/null || sleep 1
    i=$((i + 1))
done

if [ -d "/proc/$PID" ]; then
    echo "Success"
    exit 0
fi

ERR=$(tail -n 1 "$LOG" 2>/dev/null | tr -d '\r')
[ -n "$ERR" ] || ERR="netboot server did not start"
echo "Error: $ERR"
exit 1
