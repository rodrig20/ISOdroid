#!/system/bin/sh
# Configure and enable USB gadget for mass storage (single blink).

MAX_DEVICES=$1
case "$MAX_DEVICES" in
    ''|*[!0-9]*) MAX_DEVICES=1 ;;
esac
if [ "$MAX_DEVICES" -lt 1 ]; then MAX_DEVICES=1; fi

# USB identity strings shown to the host (empty = keep Android default).
USB_MANUFACTURER=$2
USB_PRODUCT=$3
USB_SERIAL=$4

gadget_locate || exit 1
gadget_log "turn_on: maxDevices=$MAX_DEVICES udc_state_before=$(udc_state 2>/dev/null || echo unknown) bound_before=$(gadget_is_bound && echo yes || echo no)"

# Quiesce Android USB HAL so it does not re-bind mid-setup (main EBUSY source).
setprop sys.usb.config none 2>/dev/null || true
OLD_STATE=$(udc_state)
if ! gadget_is_unbound; then
    gadget_log "turn_on: unbinding gadget (state=$OLD_STATE)"
    unbind_gadget
    poll_until_success 5 udc_state_changed_from "$OLD_STATE" || true
fi

# Remove only our mass_storage link (keep adb/ffs links intact).
for l in "$CONFIG_PATH"/*; do
    if [ -L "$l" ]; then
        T=$(readlink "$l" 2>/dev/null)
        case "$T" in
            *mass_storage*) rm "$l" 2>/dev/null || true ;;
        esac
    fi
done
rm -f "$CONFIG_PATH/f100" 2>/dev/null || true

# USB identity: every enable writes all three values; blank fields restore Android defaults from ro.product.* / ro.serialno.
# This avoids stale custom values and makes a new serial show up as a new host device.
mkdir -p "$G_DIR/strings/0x409" 2>/dev/null || true
if [ -n "$USB_MANUFACTURER" ]; then
    ID_MANUFACTURER=$USB_MANUFACTURER
else
    ID_MANUFACTURER=$(getprop ro.product.manufacturer 2>/dev/null)
    if [ -z "$ID_MANUFACTURER" ]; then
        ID_MANUFACTURER=$(getprop ro.product.brand 2>/dev/null)
    fi
fi
if [ -n "$USB_PRODUCT" ]; then
    ID_PRODUCT=$USB_PRODUCT
else
    ID_PRODUCT=$(getprop ro.product.model 2>/dev/null)
    if [ -z "$ID_PRODUCT" ]; then
        ID_PRODUCT=$(getprop ro.product.device 2>/dev/null)
    fi
fi
if [ -n "$USB_SERIAL" ]; then
    ID_SERIAL=$USB_SERIAL
else
    ID_SERIAL=$(getprop ro.serialno 2>/dev/null)
    if [ -z "$ID_SERIAL" ]; then
        ID_SERIAL=$(getprop ro.boot.serialno 2>/dev/null)
    fi
fi
if [ -n "$ID_MANUFACTURER" ]; then
    printf '%s' "$ID_MANUFACTURER" | cut -c1-64 > "$G_DIR/strings/0x409/manufacturer" 2>/dev/null || true
fi
if [ -n "$ID_PRODUCT" ]; then
    printf '%s' "$ID_PRODUCT" | cut -c1-64 > "$G_DIR/strings/0x409/product" 2>/dev/null || true
fi
if [ -n "$ID_SERIAL" ]; then
    printf '%s' "$ID_SERIAL" | cut -c1-64 > "$G_DIR/strings/0x409/serialnumber" 2>/dev/null || true
fi

# Pre-create empty LUNs before bind to avoid EBUSY on stock kernels
if ! FUNC_ERR=$(gadget_ensure_function 2>&1); then
    if [ -n "$FUNC_ERR" ]; then
        echo "$FUNC_ERR"
    else
        echo "Error: Could not set up mass_storage (toggle off and retry)"
    fi
    exit 1
fi
i=0
while [ $i -lt "$MAX_DEVICES" ]; do
    LUN_DIR="$FUNC_PATH/lun.$i"
    mkdir -p "$LUN_DIR" 2>/dev/null || true
    echo 1 > "$LUN_DIR/removable" 2>/dev/null || true
    i=$((i + 1))
done

ln -s "$FUNC_PATH" "$CONFIG_PATH/$FUNC_NAME" 2>/dev/null || true
gadget_log "turn_on: linked $FUNC_PATH -> $CONFIG_PATH/$FUNC_NAME (present=$( [ -L "$CONFIG_PATH/$FUNC_NAME" ] && echo yes || echo no ))"

# Drop stale LUNs beyond the new limit; only empty ones are removed and the bare lun dir is never touched.
i=$MAX_DEVICES
while [ $i -le 31 ]; do
    STALE_DIR="$FUNC_PATH/lun.$i"
    if [ -d "$STALE_DIR" ]; then
        CONTENT=$(cat "$STALE_DIR/file" 2>/dev/null | tr -d '[:space:]')
        if [ -z "$CONTENT" ]; then
            rmdir "$STALE_DIR" 2>/dev/null || true
        fi
    fi
    i=$((i + 1))
done

if ! bind_gadget; then
    gadget_log "turn_on: bind failed udc=${UDC_NAME:-none} udc_state=$(udc_state 2>/dev/null || echo unknown)"
    echo "Error: Could not bind USB controller (toggle off and retry)"
    exit 1
fi

# Only check briefly for host configuration. Without a cable this used to wait
# 15 s before returning "Success:waiting-host"; the gadget is already bound and
# the LUN can be mounted immediately, so don't hold the toggle for the host.
await_live_gadget 5
RC=$?
if [ "$RC" -eq 0 ]; then
    gadget_log "turn_on: success (configured)"
    echo "Success"
elif [ "$RC" -eq 2 ]; then
    gadget_log "turn_on: bound but host not configured (state=$(udc_state 2>/dev/null || echo unknown))"
    echo "Success:waiting-host"
else
    gadget_log "turn_on: bind did not stick udc_state=$(udc_state 2>/dev/null || echo unknown) bound=$(gadget_is_bound && echo yes || echo no) link=$(our_link_present && echo yes || echo no)"
    echo "Error: Bind did not stick (unplug cable, enable, replug)"
    exit 1
fi
exit 0
