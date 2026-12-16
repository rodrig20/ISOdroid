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

if [ -f "$BASE/smbd.pid" ]; then
    PID=$(cat "$BASE/smbd.pid" 2>/dev/null)
    if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
        kill "$PID" 2>/dev/null
        sleep 1
        kill -0 "$PID" 2>/dev/null && kill -9 "$PID" 2>/dev/null
    fi
    rm -f "$BASE/smbd.pid"
fi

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

echo "Success"
