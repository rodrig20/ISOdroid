#!/system/bin/sh
# Re-bind the existing mass_storage gadget without reconfiguring LUNs.
# Android's USB HAL can unbind the UDC when a cable is plugged; the configfs
# tree (including mounted LUN backing files) is still intact, so a plain
# re-bind is enough and does not eject active items.

gadget_locate || exit 1

if gadget_is_bound && our_link_present; then
    echo "Success"
    exit 0
fi

if ! our_link_present; then
    echo "Error: Mass storage function missing, re-enable the gadget"
    exit 1
fi

# Quiesce the HAL: it may have grabbed the UDC for its own config.
setprop sys.usb.config none 2>/dev/null || true
poll_until_success 20 hal_settled || true

# If another gadget still holds our controller, release it (one write only).
if [ -n "$UDC_NAME" ] && [ -d "$CONFIG_ROOT/usb_gadget" ]; then
    for g in "$CONFIG_ROOT/usb_gadget"/*; do
        [ -f "$g/UDC" ] || continue
        CUR=$(cat "$g/UDC" 2>/dev/null | tr -d '[:space:]')
        if [ "$CUR" = "$UDC_NAME" ] && [ "$g" != "$G_DIR" ]; then
            echo "" > "$g/UDC" 2>/dev/null || true
            poll_until_success 20 udc_free || true
            break
        fi
    done
fi

# Fresh detection after the HAL settles (it can rewrite sys.usb.controller).
detect_udc_name

bind_gadget || exit 1

await_live_gadget 10
RC=$?
if [ "$RC" -eq 0 ] || [ "$RC" -eq 2 ]; then
    echo "Success"
    exit 0
fi

echo "Error: Re-bind did not stick (unplug cable and retry)"
exit 1
