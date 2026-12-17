#!/system/bin/sh
# Collect read-only gadget/USB diagnostics for bug reports.
# Usage: collect_gadget_diag.sh [caps|detail|modules]
# No gadget state is mutated.

MODE=${1:-detail}

if [ "$MODE" = "modules" ]; then
    for m in libcomposite usb_f_mass_storage usb_f_fs android_usb configfs loop; do
        if [ -d "/sys/module/$m" ]; then
            echo "$m=loaded"
        else
            echo "$m=absent"
        fi
    done | tr '\n' ' '
    echo
    exit 0
fi

CFG=$( [ -d /sys/kernel/config/usb_gadget ] && echo /sys/kernel/config || { [ -d /config/usb_gadget ] && echo /config || echo none; }; )

if [ "$MODE" = "caps" ]; then
    G=$(ls -1 "$CFG/usb_gadget" 2>/dev/null | head -n1 | tr -d '[:space:]')
    if [ -z "$G" ]; then G=none; fi
    FUNCS=$(ls -1 "$CFG/usb_gadget/$G/functions" 2>/dev/null | tr '\n' ',' | sed 's/,$//')
    HAS_MASS=$(ls -1 "$CFG/usb_gadget/$G/functions" 2>/dev/null | grep '^mass_storage' | head -n1 | tr -d '[:space:]')
    UDC=$(ls -1 /sys/class/udc 2>/dev/null | tr '\n' ',' | sed 's/,$//')
    MSM=$( [ -d "$CFG/usb_gadget/$G/functions/mass_storage.0" ] && echo present || echo absent )
    KMSG=$(dmesg 2>/dev/null | grep -iE 'mass_storage|usb_f_mass|configfs|gadget|udc' | tail -n 8 | tr '\n' ';' | cut -c1-500)
    echo "cfg=$CFG gadget=$G funcs=${FUNCS:-none} mass_storage=${HAS_MASS:-missing} udcs=${UDC:-none} mass_storage.0=$MSM dmesg=${KMSG:-none}"
    exit 0
fi

echo "configfs_root=$CFG"
if [ "$CFG" = "none" ]; then
    echo "gadget=none"
    exit 0
fi

G=$(ls -1 "$CFG/usb_gadget" 2>/dev/null | head -n1 | tr -d '[:space:]')
if [ -z "$G" ]; then
    echo "gadget=none"
else
    echo "gadget=$G udc=$(cat "$CFG/usb_gadget/$G/UDC" 2>/dev/null | tr -d '[:space:]')"
    for c in "$CFG/usb_gadget/$G"/configs/*; do
        [ -d "$c" ] || continue
        LINKS=$(ls -1 "$c" 2>/dev/null | while read n; do
            if [ -L "$c/$n" ]; then
                echo "$n->$(readlink "$c/$n" 2>/dev/null)"
            fi
        done | tr '\n' ',' | sed 's/,$//')
        echo "config=$(basename "$c") links=${LINKS:-none}"
    done
    for f in "$CFG/usb_gadget/$G"/functions/mass_storage.*; do
        [ -d "$f" ] || continue
        for lun in "$f"/lun "$f"/lun.*; do
            [ -d "$lun" ] || continue
            FILE=$(cat "$lun/file" 2>/dev/null | tr -d '[:space:]')
            RO=$(cat "$lun/ro" 2>/dev/null | tr -d '[:space:]')
            REM=$(cat "$lun/removable" 2>/dev/null | tr -d '[:space:]')
            CD=$(cat "$lun/cdrom" 2>/dev/null | tr -d '[:space:]')
            echo "lun=$(basename "$lun") file=${FILE:-empty} ro=${RO:-?} removable=${REM:-?} cdrom=${CD:-?}"
        done
    done
fi

for u in /sys/class/udc/*; do
    [ -e "$u" ] || continue
    echo "udc=$(basename "$u") state=$(cat "$u/state" 2>/dev/null | tr -d '[:space:]') function=$(cat "$u/function" 2>/dev/null | tr -d '[:space:]')"
done
