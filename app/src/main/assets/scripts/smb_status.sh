#!/system/bin/sh

# Run in init's mount namespace. In Magisk "requester"/isolated mode (and some KernelSU
# profiles) su only sees the calling app's data, so Termux's files, the shared folders
# and the loop mounts would be invisible or wrong. Falls through if nsenter is unavailable.
if [ -z "$ISODROID_NS" ] && [ -r /proc/1/ns/mnt ] && command -v nsenter >/dev/null 2>&1 \
    && nsenter --mount=/proc/1/ns/mnt -- true 2>/dev/null; then
    export ISODROID_NS=1
    exec nsenter --mount=/proc/1/ns/mnt -- "$0" "$@"
fi
# Report whether the SMB server is running. Last line: "Running" or "Stopped".

BASE=/data/local/tmp/isodroid-smb
PIDFILE="$BASE/smbd.pid"
PID=$(cat "$PIDFILE" 2>/dev/null)
if [ -n "$PID" ] && [ -d "/proc/$PID" ]; then
    CMD=$(tr '\0' ' ' < "/proc/$PID/cmdline" 2>/dev/null)
    case "$CMD" in
        *isodroid_smbd*|*libsmbd*|*smbd*)
            echo "Running"
            exit 0
            ;;
    esac
fi

# Fallback: detect by listening port 445 if pidfile is stale/missing.
if grep -q ":01BD " /proc/net/tcp /proc/net/tcp6 2>/dev/null; then
    echo "Running"
else
    echo "Stopped"
fi