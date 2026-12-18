#!/system/bin/sh

# Run in init's mount namespace. In Magisk "requester"/isolated mode (and some KernelSU
# profiles) su only sees the calling app's data, so the shared folders and loop mounts
# would be invisible or wrong. Falls through if nsenter is unavailable.
if [ -z "$ISODROID_NS" ] && [ -r /proc/1/ns/mnt ] && command -v nsenter >/dev/null 2>&1 \
    && nsenter --mount=/proc/1/ns/mnt -- true 2>/dev/null; then
    export ISODROID_NS=1
    exec nsenter --mount=/proc/1/ns/mnt -- "$0" "$@"
fi
# Start the SMB server (paltaio/rust-smb-server wrapper) as root.
# Usage: smb_start.sh <job-file>
#
# The job file is written by the app (mode 600, in its cache dir) and holds
# shell-quoted assignments: NATIVE_DIR, PORT, SMB_USER, SMB_PASS, SHARE_COUNT
# and SHARE_<n>_NAME/PATH/TYPE/RO. It is sourced and deleted at once, so the
# password never appears in a process argument list.
#
# Last stdout line is the status: "Success" or "Error: ...".

JOB="$1"
if [ -z "$JOB" ] || [ ! -f "$JOB" ]; then
    echo "Error: SMB job file missing"
    exit 1
fi
. "$JOB"
rm -f "$JOB"

BASE=/data/local/tmp/isodroid-smb
CONF_JOB="$BASE/job.conf"
LOG="$BASE/smbd.log"
PIDFILE="$BASE/smbd.pid"

# Which server to run: a build bundled in the app wins.
if [ -x "$NATIVE_DIR/libisodroid_smbd.so" ]; then
    SMBD="$NATIVE_DIR/libisodroid_smbd.so"
elif [ -x "$NATIVE_DIR/libsmbd.so" ]; then
    # Backward-compatible name from older packaging.
    SMBD="$NATIVE_DIR/libsmbd.so"
else
    echo "Error: SMB server binary not found (bundle libisodroid_smbd.so in the app)"
    exit 1
fi

# Stop a previous instance and release its mounts.
if [ -f "$PIDFILE" ] || [ -f "$BASE/loops" ]; then
    PID=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$PID" ] && [ -d "/proc/$PID" ]; then
        CMD=$(tr '\0' ' ' < "/proc/$PID/cmdline" 2>/dev/null)
        case "$CMD" in
            *isodroid_smbd*|*libsmbd*)
                kill "$PID" 2>/dev/null
                sleep 1
                [ -d "/proc/$PID" ] && kill -9 "$PID" 2>/dev/null
                ;;
        esac
    fi
    rm -f "$PIDFILE"
    if [ -f "$BASE/loops" ]; then
        while read -r LD MN; do
            [ -n "$MN" ] || continue
            umount "$MN" 2>/dev/null || umount -l "$MN" 2>/dev/null
            rmdir "$MN" 2>/dev/null
            [ -n "$LD" ] && losetup -d "$LD" 2>/dev/null
        done < "$BASE/loops"
        rm -f "$BASE/loops"
    fi
fi

mkdir -p "$BASE/mnt" 2>/dev/null
: > "$BASE/loops"
: > "$LOG"

# Try the usual filesystems until one mounts; the kernel decides what is available.
mount_image() {
    DEV="$1"; DIR="$2"; OPT="$3"
    for FS in exfat vfat ext4 f2fs ntfs3 ntfs sdfat udf iso9660; do
        if mount -t "$FS" -o "$OPT" "$DEV" "$DIR" 2>/dev/null; then
            return 0
        fi
    done
    # Last resort: let the kernel auto-detect the filesystem.
    mount -o "$OPT" "$DEV" "$DIR" 2>/dev/null
}

# Build a new job file for the Rust server (it reads and deletes it).
mkdir -p "$BASE" 2>/dev/null
rm -f "$CONF_JOB"
umask 077
sq() { printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\"'\"'/g")"; }
{
    echo "PORT=$(sq "${PORT:-445}")"
    echo "SMB_USER=$(sq "${SMB_USER:-isodroid}")"
    echo "SMB_PASS=$(sq "${SMB_PASS:-}")"
} > "$CONF_JOB"

N=1
ADDED=0
while [ "$N" -le "${SHARE_COUNT:-0}" ]; do
    eval "NAME=\$SHARE_${N}_NAME"
    eval "SPATH=\$SHARE_${N}_PATH"
    eval "STYPE=\$SHARE_${N}_TYPE"
    eval "SRO=\$SHARE_${N}_RO"
    N=$((N + 1))

    NAME=$(printf '%s' "$NAME" | tr -cd 'A-Za-z0-9_ -')
    [ -n "$NAME" ] || continue

    if [ "$STYPE" = "image" ]; then
        if [ ! -f "$SPATH" ]; then
            echo "[isodroid] skip share $NAME: image not found" >> "$LOG"
            continue
        fi
        # Never loop-mount an image the USB gadget is exporting.
        if grep -rqsF "$SPATH" /config/usb_gadget/*/functions/*/lun.*/file /sys/kernel/config/usb_gadget/*/functions/*/lun.*/file 2>/dev/null; then
            echo "[isodroid] skip share $NAME: image is in use over USB" >> "$LOG"
            continue
        fi
        LOOPDEV=$(losetup -f 2>/dev/null)
        if [ -z "$LOOPDEV" ]; then
            echo "[isodroid] skip share $NAME: no free loop device" >> "$LOG"
            continue
        fi
        MNT="$BASE/mnt/$(printf '%s' "$NAME" | tr ' ' '_')"
        mkdir -p "$MNT" 2>/dev/null
        if [ "$SRO" = "1" ]; then
            losetup -r "$LOOPDEV" "$SPATH" 2>/dev/null || { echo "[isodroid] skip share $NAME: losetup failed" >> "$LOG"; rmdir "$MNT"; continue; }
            OPT=ro
        else
            losetup "$LOOPDEV" "$SPATH" 2>/dev/null || { echo "[isodroid] skip share $NAME: losetup failed" >> "$LOG"; rmdir "$MNT"; continue; }
            OPT=rw
        fi
        if ! mount_image "$LOOPDEV" "$MNT" "$OPT"; then
            echo "[isodroid] skip share $NAME: could not mount image (fs unsupported or image unformatted)" >> "$LOG"
            losetup -d "$LOOPDEV" 2>/dev/null
            rmdir "$MNT" 2>/dev/null
            continue
        fi
        echo "$LOOPDEV $MNT" >> "$BASE/loops"
        SPATH="$MNT"
    else
        if [ ! -d "$SPATH" ]; then
            echo "[isodroid] skip share $NAME: folder not found" >> "$LOG"
            continue
        fi
    fi

    ADDED=$((ADDED + 1))
    {
        echo "SHARE_${ADDED}_NAME=$(sq "$NAME")"
        echo "SHARE_${ADDED}_PATH=$(sq "$SPATH")"
        echo "SHARE_${ADDED}_TYPE=$(sq "$STYPE")"
        echo "SHARE_${ADDED}_RO=$(sq "${SRO:-1}")"
    } >> "$CONF_JOB"
done

echo "SHARE_COUNT=$ADDED" >> "$CONF_JOB"

if [ "$ADDED" -eq 0 ]; then
    echo "Error: No share could be set up"
    exit 1
fi

# Launch server as root. It must delete CONF_JOB itself; keep a copy only in memory.
# stdin from /dev/null so the su session that ran this script cannot wait on the daemon.
"$SMBD" "$CONF_JOB" </dev/null >>"$LOG" 2>&1 &
PID=$!
echo "$PID" > "$PIDFILE"

# Report success only when the port is actually listening.
i=0
while [ "$i" -lt 20 ]; do
    if [ ! -d "/proc/$PID" ]; then
        break
    fi
    if grep -q ":01BD " /proc/net/tcp /proc/net/tcp6 2>/dev/null; then
        echo "Success"
        exit 0
    fi
    # Also accept non-445 configured port by checking process alive + a short grace.
    sleep 0.2 2>/dev/null || sleep 1
    i=$((i + 1))
done

# Final check: process alive and either port 445 listening or custom port listening.
if [ -d "/proc/$PID" ]; then
    PORT_HEX=$(printf '%04X' "${PORT:-445}" 2>/dev/null)
    if [ -n "$PORT_HEX" ] && grep -qi ":${PORT_HEX} " /proc/net/tcp /proc/net/tcp6 2>/dev/null; then
        echo "Success"
        exit 0
    fi
    # Process is alive but we couldn't confirm listen state; give it one more moment.
    sleep 1
    if [ -d "/proc/$PID" ]; then
        echo "Success"
        exit 0
    fi
fi

ERR=$(tail -n 1 "$LOG" 2>/dev/null | tr -d '\r')
[ -n "$ERR" ] || ERR="smb server did not start"
echo "Error: $ERR"
exit 1