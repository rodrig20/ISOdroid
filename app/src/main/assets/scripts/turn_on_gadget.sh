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

# Remember the current mode so disable can restore it.
usb_config_capture

# Quiesce the USB HAL and wait for its async handler (main EBUSY source).
setprop sys.usb.config none 2>/dev/null || true
poll_until_success 20 hal_settled || true
# The controller is free now: prefer sys.usb.controller over the old binding.
detect_udc_name
if ! gadget_is_unbound; then
    unbind_gadget
    poll_until_success 20 udc_free || true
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
if ! gadget_ensure_function; then
    echo "Error: Could not set up mass_storage (toggle off and retry)"
    exit 1
fi
i=0
while [ $i -lt "$MAX_DEVICES" ]; do
    LUN_DIR="$FUNC_PATH/lun.$i"
    mkdir -p "$LUN_DIR" 2>/dev/null || true
    echo 1 > "$LUN_DIR/removable" 2>/dev/null || true
    i=$((i + 1))
done

# Link into the config under a free name (never reuse HAL/other-app links).
if ! ensure_our_link; then
    echo "Error: Could not link mass_storage into the USB config"
    exit 1
fi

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
    echo "Error: Could not bind USB controller (toggle off and retry)"
    exit 1
fi

# Wait for host to configure us
await_live_gadget 15
RC=$?
if [ "$RC" -eq 0 ]; then
    echo "Success"
elif [ "$RC" -eq 2 ]; then
    echo "Success:waiting-host"
else
    echo "Error: Bind did not stick (unplug cable, enable, replug)"
    exit 1
fi
exit 0
