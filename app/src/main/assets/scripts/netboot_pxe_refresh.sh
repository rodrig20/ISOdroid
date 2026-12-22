#!/system/bin/sh

# Refresh the files and the boot script of a running netboot server.
# Usage: netboot_pxe_refresh.sh <job-file>
#
# The job file holds the shell-quoted assignments WWW_SRC (the folder the app
# has just written) and WWW_DIR (the folder the running server serves).
# The server keeps running, the PC picks the new menu up at its next boot.

JOB="$1"
if [ -z "$JOB" ] || [ ! -f "$JOB" ]; then
    echo "Error: netboot job file missing"
    exit 1
fi
. "$JOB"
rm -f "$JOB"

if [ -z "$WWW_SRC" ] || [ ! -d "$WWW_SRC" ]; then
    echo "Error: no source folder"
    exit 1
fi
if [ -z "$WWW_DIR" ] || [ ! -d "$WWW_DIR" ]; then
    echo "Error: the server is not running"
    exit 1
fi

# A linked file stays a link: an image of several gigabytes must not be
# copied a second time, the phone would run out of space.
for f in "$WWW_SRC"/*; do
    [ -e "$f" ] || continue
    base=$(basename "$f")
    if [ -L "$f" ]; then
        ln -sf "$f" "$WWW_DIR/$base" 2>/dev/null || cp -f "$f" "$WWW_DIR/$base"
    else
        cp -f "$f" "$WWW_DIR/$base"
    fi
done

echo "Success"
