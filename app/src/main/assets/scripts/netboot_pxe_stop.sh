#!/system/bin/sh

# Stop the netboot server.
#
# Last stdout line is the status: "Success" or "Error: ...".

BASE=/data/local/tmp/isodroid-pxe
PIDFILE="$BASE/netboot.pid"

if [ ! -f "$PIDFILE" ]; then
    echo "Success"
    exit 0
fi

PID=$(cat "$PIDFILE" 2>/dev/null)
rm -f "$PIDFILE"
if [ -z "$PID" ] || [ ! -d "/proc/$PID" ]; then
    echo "Success"
    exit 0
fi

kill "$PID" 2>/dev/null
i=0
while [ "$i" -lt 10 ] && [ -d "/proc/$PID" ]; do
    sleep 0.2 2>/dev/null || sleep 1
    i=$((i + 1))
done
[ -d "/proc/$PID" ] && kill -9 "$PID" 2>/dev/null
echo "Success"
exit 0
