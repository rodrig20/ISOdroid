#!/usr/bin/env bash
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PASS=0; FAIL=0
log() { printf '%s\n' "$*"; }
ok() { PASS=$((PASS+1)); log "PASS: $*"; }
bad() { FAIL=$((FAIL+1)); log "FAIL: $*"; }
assert_contains() { local n="$1" f="$2" needle="$3"; if grep -Fq -- "$needle" "$f"; then ok "$n"; else bad "$n (missing '$needle' in $f)"; fi; }

log "== static diagnostics guards =="

# Shell syntax
for f in "$ROOT"/app/src/main/assets/scripts/*.sh; do
  if sh -n "$f"; then ok "sh -n $(basename "$f")"; else bad "sh -n $(basename "$f")"; fi
done

COMMON="$ROOT/app/src/main/assets/scripts/gadget_common.sh"
TURN_ON="$ROOT/app/src/main/assets/scripts/turn_on_gadget.sh"
MOUNT="$ROOT/app/src/main/assets/scripts/mount_item.sh"
RMGR="$ROOT/app/src/main/java/com/rodrig20/isodroid/manager/RootManager.kt"
SETTINGS="$ROOT/app/src/main/java/com/rodrig20/isodroid/SettingsScreen.kt"

assert_contains "gadget_common logs modprobe unavailable" "$COMMON" 'modprobe $mod: unavailable'
assert_contains "gadget_common logs modprobe already present" "$COMMON" 'modprobe $mod: already present'
assert_contains "gadget_common logs configfs missing" "$COMMON" 'configfs: usb_gadget missing'
assert_contains "gadget_common logs locate summary" "$COMMON" 'gadget_log "locate: root=$CONFIG_ROOT gadget=$(basename "$G_DIR")'
assert_contains "gadget_common diagnostic includes funcs" "$COMMON" 'funcs=${FUNC_LIST:-none})"'
assert_contains "gadget_common diagnostic includes path" "$COMMON" 'Cannot set up mass_storage at $FUNC_PATH'

assert_contains "turn_on propagates FUNC_ERR" "$TURN_ON" 'FUNC_ERR=$(gadget_ensure_function 2>&1)'
assert_contains "turn_on logs bind/link failure context" "$TURN_ON" 'turn_on: bind did not stick'
assert_contains "turn_on logs target link" "$TURN_ON" 'turn_on: linked $FUNC_PATH'

assert_contains "mount logs context" "$MOUNT" 'gadget_log "mount: mode=$MODE'

assert_contains "RootManager captures stderr with stdout" "$RMGR" '+ " 2>&1"'
assert_contains "RootManager logs failure context" "$RMGR" 'logFailureContext("turnOnApp")'
assert_contains "RootManager logs mount failure context" "$RMGR" 'logFailureContext("mountItem")'
assert_contains "RootManager collects debug report" "$RMGR" 'fun collectDebugReport()'
assert_contains "RootManager reports gadget caps" "$RMGR" 'fun gadgetCapabilitySummary()'

assert_contains "Settings has save debug log action" "$SETTINGS" 'Save debug log'
assert_contains "Settings uses execution log report" "$SETTINGS" 'collectExecutionLogReport()'
assert_contains "Settings mentions SMB in debug report" "$SETTINGS" 'gadget/SMB'

SMBMGR="$ROOT/app/src/main/java/com/rodrig20/isodroid/network/SmbManager.kt"
SHARING="$ROOT/app/src/main/java/com/rodrig20/isodroid/network/ImageSharing.kt"

assert_contains "SmbManager logs rejected starts" "$SMBMGR" 'smb start: rejected'
assert_contains "SmbManager logs start result" "$SMBMGR" 'smb start: ->'
assert_contains "SmbManager logs status" "$SMBMGR" 'smb status: running='
assert_contains "SmbManager logs discovery" "$SMBMGR" 'smb discovery: enabled='
assert_contains "SmbManager logs reachable addresses" "$SMBMGR" 'smb addresses:'
assert_contains "ImageSharing logs share changes" "$SHARING" 'smb share:'
assert_contains "ImageSharing logs apply decisions" "$SHARING" 'smb apply:'
assert_contains "RootManager logs SMB failure context" "$RMGR" 'logSmbFailureContext(scriptName)'
assert_contains "RootManager reports SMB status" "$RMGR" 'smbStatus=$smbStatus'
assert_contains "RootManager reports SMB daemon facts" "$RMGR" 'smb=$smbDetail'

log "== summary =="
log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
