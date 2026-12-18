#!/system/bin/sh

# Run in init's mount namespace. In Magisk "requester"/isolated mode (and some KernelSU
# profiles) su only sees the calling app's data, so Termux's files, the shared folders
# and the loop mounts would be invisible or wrong. Falls through if nsenter is unavailable.
if [ -z "$ISODROID_NS" ] && [ -r /proc/1/ns/mnt ] && command -v nsenter >/dev/null 2>&1 \
    && nsenter --mount=/proc/1/ns/mnt -- true 2>/dev/null; then
    export ISODROID_NS=1
    exec nsenter --mount=/proc/1/ns/mnt -- "$0" "$@"
fi
# Stop the SMB server and release everything it holds (loop mounts, loop devices).
# Safe to run when nothing is running.

BASE=/data/local/tmp/isodroid-smb
PIDFILE="$BASE/smbd.pid"

if [ -f "$PIDFILE" ]; then
    PID=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$PID" ] && [ -d "/proc/$PID" ]; then
        CMD=$(tr '\0' ' ' < "/proc/$PID/cmdline" 2>/dev/null)
        case "$CMD" in
            *isodroid_smbd*|*libsmbd*|*smbd*)
                kill "$PID" 2>/dev/null
                sleep 1
                [ -d "/proc/$PID" ] && kill -9 "$PID" 2>/dev/null
                ;;
        esac
    fi
    rm -f "$PIDFILE"
fi

# Also stop any stray isodroid smbd process by cmdline match (best effort).
for P in /proc/[0-9]*/cmdline; do
    C=$(tr '\0' ' ' < "$P" 2>/dev/null)
    case "$C" in
        *isodroid_smbd*|*libisodroid_smbd.so*|*/isodroid-smb/*)
            PID=$(basename "$(dirname "$P")")
            kill "$PID" 2>/dev/null
            ;;
    esac
done

# Each line of $BASE/loops is "<loopdev> <mountdir>", written by smb_start.sh.
if [ -f "$BASE/loops" ]; then
    while read -r LOOPDEV MNT; do
        [ -n "$MNT" ] || continue
        if grep -q " $MNT " /proc/mounts 2>/dev/null; then
            umount "$MNT" 2>/dev/null || umount -l "$MNT" 2>/dev/null
        fi
        rmdir "$MNT" 2>/dev/null
        [ -n "$LOOPDEV" ] && losetup -d "$LOOPDEV" 2>/dev/null
    done < "$BASE/loops"
    rm -f "$BASE/loops"
fi

rm -f "$BASE/job.conf" 2>/dev/null

echo "Success"