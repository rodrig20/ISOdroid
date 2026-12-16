#!/system/bin/sh

# Run in init's mount namespace. In Magisk "requester"/isolated mode (and some KernelSU
# profiles) su only sees the calling app's data, so Termux's files, the shared folders
# and the loop mounts would be invisible or wrong. Falls through if nsenter is unavailable.
if [ -z "$ISODROID_NS" ] && [ -r /proc/1/ns/mnt ] && command -v nsenter >/dev/null 2>&1 \
    && nsenter --mount=/proc/1/ns/mnt -- true 2>/dev/null; then
    export ISODROID_NS=1
    exec nsenter --mount=/proc/1/ns/mnt -- "$0" "$@"
fi
# Start the SMB (Samba) server as root.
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
CONF="$BASE/smb.conf"

# Which Samba to run: a build bundled in the app wins, else the one from Termux
# (pkg install samba), which keeps its own libraries under its prefix.
TERMUX_PREFIX=/data/data/com.termux/files/usr
if [ -x "$NATIVE_DIR/libsmbd.so" ]; then
    SMBD="$NATIVE_DIR/libsmbd.so"
    SMBPASSWD="$NATIVE_DIR/libsmbpasswd.so"
    LIBDIR="$NATIVE_DIR"
elif [ -x "$TERMUX_PREFIX/bin/smbd" ]; then
    SMBD="$TERMUX_PREFIX/bin/smbd"
    SMBPASSWD="$TERMUX_PREFIX/bin/smbpasswd"
    LIBDIR="$TERMUX_PREFIX/lib"
else
    echo "Error: smbd not found (bundle libsmbd.so in the app, or install Samba in Termux)"
    exit 1
fi

# Start from a clean slate: stop a previous instance and release its mounts.
if [ -f "$BASE/smbd.pid" ] || [ -f "$BASE/loops" ]; then
    PID=$(cat "$BASE/smbd.pid" 2>/dev/null)
    [ -n "$PID" ] && kill "$PID" 2>/dev/null && sleep 1
    rm -f "$BASE/smbd.pid"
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

mkdir -p "$BASE/log" "$BASE/lock" "$BASE/state" "$BASE/cache" "$BASE/private" "$BASE/ncalrpc" "$BASE/mnt" 2>/dev/null
chmod 700 "$BASE/private" 2>/dev/null
: > "$BASE/loops"

export LD_LIBRARY_PATH="$LIBDIR:$LD_LIBRARY_PATH"

# Try the usual filesystems until one mounts; the kernel decides what is available.
mount_image() {
    DEV="$1"; DIR="$2"; OPT="$3"
    for FS in exfat vfat ext4 f2fs ntfs3 ntfs sdfat; do
        if mount -t "$FS" -o "$OPT" "$DEV" "$DIR" 2>/dev/null; then
            return 0
        fi
    done
    # Last resort: let the kernel auto-detect the filesystem.
    mount -o "$OPT" "$DEV" "$DIR" 2>/dev/null
}

# Global section.
cat > "$CONF" <<CFG
[global]
    workgroup = WORKGROUP
    server string = ISOdroid
    netbios name = ISOdroid
    server role = standalone server
    disable netbios = yes
    smb ports = $PORT
    server min protocol = SMB2_02
    client min protocol = SMB2_02
    load printers = no
    printing = bsd
    printcap name = /dev/null
    disable spoolss = yes
    unix extensions = no
    log file = $BASE/log/smbd.log
    log level = 1
    pid directory = $BASE
    lock directory = $BASE/lock
    state directory = $BASE/state
    cache directory = $BASE/cache
    private dir = $BASE/private
    ncalrpc dir = $BASE/ncalrpc
    passdb backend = smbpasswd:$BASE/private/smbpasswd
    username map = $BASE/usermap
    security = user
CFG

if [ -n "$SMB_PASS" ]; then
    GUEST=no
    echo "root = $SMB_USER" > "$BASE/usermap"
    if [ ! -x "$SMBPASSWD" ]; then
        echo "Error: smbpasswd not found; needed for password login"
        exit 1
    fi
    rm -f "$BASE/private/smbpasswd"
    # Samba needs a unix account behind the login; the login name is mapped to root.
    printf '%s\n%s\n' "$SMB_PASS" "$SMB_PASS" | "$SMBPASSWD" -c "$CONF" -a -s root >/dev/null 2>&1
    if [ $? -ne 0 ]; then
        echo "Error: Could not set the SMB password"
        exit 1
    fi
else
    GUEST=yes
    echo "    map to guest = Bad User" >> "$CONF"
    echo "    guest account = root" >> "$CONF"
    : > "$BASE/usermap"
fi

# One section per share; image shares are loop-mounted first.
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
            echo "[isodroid] skip share $NAME: image not found" >&2
            continue
        fi
        # Never loop-mount an image the USB gadget is exporting.
        if grep -rqsF "$SPATH" /config/usb_gadget/*/functions/*/lun.*/file /sys/kernel/config/usb_gadget/*/functions/*/lun.*/file 2>/dev/null; then
            echo "[isodroid] skip share $NAME: image is in use over USB" >&2
            continue
        fi
        LOOPDEV=$(losetup -f 2>/dev/null)
        if [ -z "$LOOPDEV" ]; then
            echo "[isodroid] skip share $NAME: no free loop device" >&2
            continue
        fi
        MNT="$BASE/mnt/$(printf '%s' "$NAME" | tr ' ' '_')"
        mkdir -p "$MNT" 2>/dev/null
        if [ "$SRO" = "1" ]; then
            losetup -r "$LOOPDEV" "$SPATH" 2>/dev/null || { echo "[isodroid] skip share $NAME: losetup failed" >&2; rmdir "$MNT"; continue; }
            OPT=ro
        else
            losetup "$LOOPDEV" "$SPATH" 2>/dev/null || { echo "[isodroid] skip share $NAME: losetup failed" >&2; rmdir "$MNT"; continue; }
            OPT=rw
        fi
        if ! mount_image "$LOOPDEV" "$MNT" "$OPT"; then
            echo "[isodroid] skip share $NAME: could not mount image (fs unsupported or image unformatted)" >&2
            losetup -d "$LOOPDEV" 2>/dev/null
            rmdir "$MNT" 2>/dev/null
            continue
        fi
        echo "$LOOPDEV $MNT" >> "$BASE/loops"
        SPATH="$MNT"
    else
        if [ ! -d "$SPATH" ]; then
            echo "[isodroid] skip share $NAME: folder not found" >&2
            continue
        fi
    fi

    if [ "$SRO" = "1" ]; then RO=yes; else RO=no; fi
    cat >> "$CONF" <<CFG

[$NAME]
    path = $SPATH
    read only = $RO
    browseable = yes
    guest ok = $GUEST
    force user = root
    create mask = 0666
    directory mask = 0777
CFG
    ADDED=$((ADDED + 1))
done

if [ "$ADDED" -eq 0 ]; then
    echo "Error: No share could be set up"
    exit 1
fi

"$SMBD" -D -s "$CONF" 2>"$BASE/log/start.err"
sleep 1
PID=$(cat "$BASE/smbd.pid" 2>/dev/null)
if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    echo "Success"
else
    echo "Error: smbd did not start ($(tail -n 1 "$BASE/log/start.err" 2>/dev/null))"
    exit 1
fi
