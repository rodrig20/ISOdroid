#!/usr/bin/env bash
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PASS=0; FAIL=0
log() { printf '%s\n' "$*"; }
ok() { PASS=$((PASS+1)); log "PASS: $*"; }
bad() { FAIL=$((FAIL+1)); log "FAIL: $*"; }
assert_eq() { local n="$1" e="$2" a="$3"; if [ "$e" = "$a" ]; then ok "$n"; else bad "$n (expected='$e' actual='$a')"; fi; }
assert_contains() { local n="$1" h="$2" needle="$3"; if printf '%s' "$h" | grep -Fq -- "$needle"; then ok "$n"; else bad "$n (missing '$needle' in: $h)"; fi; }

make_env() {
  TMP="$(mktemp -d)"
  MOCKBIN="$TMP/bin"; mkdir -p "$MOCKBIN"
  cat > "$MOCKBIN/modprobe" <<'EOF'
#!/usr/bin/env sh
echo "modprobe $*" >> "${MOCK_LOG:?}"
exit ${MODPROBE_RC:-0}
EOF
  cat > "$MOCKBIN/mount" <<'EOF'
#!/usr/bin/env sh
echo "mount $*" >> "${MOCK_LOG:?}"
exit ${MOUNT_RC:-0}
EOF
  cat > "$MOCKBIN/getprop" <<'EOF'
#!/usr/bin/env sh
exit 0
EOF
  chmod +x "$MOCKBIN"/modprobe "$MOCKBIN"/mount "$MOCKBIN"/getprop
  MOCK_LOG="$TMP/mock.log"; : > "$MOCK_LOG"; export MOCK_LOG
  export MODPROBE_RC=0 MOUNT_RC=0
  export PATH="$MOCKBIN:$PATH"

  SYSROOT="$TMP/sysroot"
  mkdir -p "$SYSROOT/sys/kernel/config" "$SYSROOT/config" "$SYSROOT/sys/class/udc" "$SYSROOT/sys/module"
  COMMON="$TMP/gadget_common.sh"
  sed \
    -e "s|/sys/kernel/config/usb_gadget|@SYSKG@|g" \
    -e "s|/sys/kernel/config|@SYSK@|g" \
    -e "s|/config/usb_gadget|@CFGG@|g" \
    -e "s|/sys/class/udc|@UDC@|g" \
    -e "s|/sys/module/|@MOD@|g" \
    -e "s|/config|@CFG@|g" \
    -e "s|@SYSKG@|$SYSROOT/sys/kernel/config/usb_gadget|g" \
    -e "s|@SYSK@|$SYSROOT/sys/kernel/config|g" \
    -e "s|@CFGG@|$SYSROOT/config/usb_gadget|g" \
    -e "s|@UDC@|$SYSROOT/sys/class/udc|g" \
    -e "s|@MOD@|$SYSROOT/sys/module/|g" \
    -e "s|@CFG@|$SYSROOT/config|g" \
    "$ROOT/app/src/main/assets/scripts/gadget_common.sh" > "$COMMON"
}

source_common() { # shellcheck source=/dev/null
  set +u
  # shellcheck disable=SC1090
  . "$COMMON"
  set -u
}

run_cap() { # run command, capture stdout+stderr and rc
  local __outvar="$1" __rcvar="$2"; shift 2
  local __tmp="$TMP/cap.$$.$RANDOM"
  set +e
  "$@" >"$__tmp" 2>&1
  local __rc=$?
  set -e
  printf -v "$__outvar" '%s' "$(cat "$__tmp")"
  printf -v "$__rcvar" '%s' "$__rc"
}

log "== gadget_common.sh =="

# 1. ensure_modules logs unavailable when modprobe fails and module not present
make_env; source_common
export MODPROBE_RC=1
run_cap out rc ensure_modules
assert_eq "ensure_modules rc" "0" "$rc"
assert_contains "ensure_modules logs unavailable" "$out" "modprobe usb_f_mass_storage: unavailable"

# 2. ensure_modules logs already present when module dir exists
make_env; mkdir -p "$SYSROOT/sys/module/usb_f_mass_storage"; source_common
export MODPROBE_RC=1
run_cap out rc ensure_modules
assert_contains "ensure_modules logs already present" "$out" "modprobe usb_f_mass_storage: already present"

# 3. ensure_configfs detects /config/usb_gadget
make_env; mkdir -p "$SYSROOT/config/usb_gadget"; source_common
run_cap out rc ensure_configfs
assert_contains "ensure_configfs finds /config" "$out" "configfs: $SYSROOT/config/usb_gadget"

# 4. ensure_configfs reports missing
make_env; source_common
run_cap out rc ensure_configfs
assert_contains "ensure_configfs missing" "$out" "configfs: usb_gadget missing"

# 5. detect_config_root returns failure when missing
make_env; source_common
run_cap out rc detect_config_root
assert_eq "detect_config_root fails when missing" "1" "$rc"

# 6. gadget_locate fails when no gadget
make_env; mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget"; source_common
run_cap out rc gadget_locate
assert_eq "gadget_locate no gadget rc" "1" "$rc"
assert_contains "gadget_locate no gadget msg" "$out" "Error: No USB gadget found"

# 7. gadget_locate picks g1 and logs capability summary
make_env
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/functions/ffs.adb"
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/configs/b.1"
mkdir -p "$SYSROOT/sys/class/udc/11200000.dwc3"
source_common
run_cap out rc gadget_locate
assert_eq "gadget_locate g1 rc" "0" "$rc"
assert_contains "gadget_locate logs gadget" "$out" "gadget=g1"
assert_contains "gadget_locate logs udc" "$out" "udc=11200000.dwc3"
assert_contains "gadget_locate logs funcs" "$out" "ffs.adb"
assert_contains "gadget_locate logs target mass_storage.0" "$out" "target=mass_storage.0"
assert_eq "FUNC_NAME default" "mass_storage.0" "${FUNC_NAME:-}"
assert_eq "CONFIG_NAME" "b.1" "${CONFIG_NAME:-}"

# 8. gadget_locate picks existing mass_storage function name
make_env
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/functions/mass_storage.usb0"
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/configs/b.1"
mkdir -p "$SYSROOT/sys/class/udc/udc0"
source_common
run_cap out rc gadget_locate
assert_eq "FUNC_NAME existing" "mass_storage.usb0" "${FUNC_NAME:-}"

# 9. gadget_ensure_function fails with diagnostic when mkdir impossible
make_env
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/functions/ffs.adb"
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/configs/b.1"
mkdir -p "$SYSROOT/sys/class/udc/udc0"
source_common
run_cap out rc gadget_locate
chmod a-w "$SYSROOT/sys/kernel/config/usb_gadget/g1/functions"
run_cap out rc gadget_ensure_function
chmod u+w "$SYSROOT/sys/kernel/config/usb_gadget/g1/functions"
assert_eq "gadget_ensure_function fails" "1" "$rc"
assert_contains "diagnostic has path" "$out" "mass_storage.0"
assert_contains "diagnostic has funcs" "$out" "funcs=ffs.adb"
assert_contains "diagnostic has cfg present" "$out" "cfg=present"

# 10. gadget_ensure_function succeeds when dir can be created
make_env
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/functions"
mkdir -p "$SYSROOT/sys/kernel/config/usb_gadget/g1/configs/b.1"
mkdir -p "$SYSROOT/sys/class/udc/udc0"
source_common
run_cap out rc gadget_locate
run_cap out rc gadget_ensure_function
assert_eq "gadget_ensure_function ok" "0" "$rc"
[ -d "${FUNC_PATH:-}" ] && ok "FUNC_PATH created" || bad "FUNC_PATH not created (${FUNC_PATH:-unset})"

log "== summary =="
log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
