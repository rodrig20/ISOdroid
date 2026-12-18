#!/usr/bin/env bash
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PASS=0; FAIL=0
ALL_TMPS=""

log() { printf '%s\n' "$*"; }
ok() { PASS=$((PASS+1)); log "PASS: $*"; }
bad() { FAIL=$((FAIL+1)); log "FAIL: $*"; }
assert_eq() { local n="$1" e="$2" a="$3"; if [ "$e" = "$a" ]; then ok "$n"; else bad "$n (expected='$e' actual='$a')"; fi; }
assert_contains() { local n="$1" h="$2" needle="$3"; if printf '%s' "$h" | grep -Fq -- "$needle"; then ok "$n"; else bad "$n (missing '$needle' in: $h)"; fi; }
assert_not_contains() { local n="$1" h="$2" needle="$3"; if printf '%s' "$h" | grep -Fq -- "$needle"; then bad "$n (unexpected '$needle' in: $h)"; else ok "$n"; fi; }
assert_file_contains() { local n="$1" f="$2" needle="$3"; if [ -f "$f" ] && grep -Fq -- "$needle" "$f"; then ok "$n"; else bad "$n (missing '$needle' in $f)"; fi; }
assert_absent() { local n="$1" f="$2"; if [ -e "$f" ]; then bad "$n (still exists: $f)"; else ok "$n"; fi; }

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

cleanup() {
  if [ -n "${BASE:-}" ] && [ -f "$BASE/smbd.pid" ]; then
    kill "$(cat "$BASE/smbd.pid" 2>/dev/null)" 2>/dev/null || true
  fi
  for d in $ALL_TMPS ${TMP:-}; do rm -rf "$d"; done
}
trap cleanup EXIT

copy_scripts() {
  # Status/stop get a fake /proc: no real process is ever signalled there.
  sed -e "s|BASE=/data/local/tmp/isodroid-smb|BASE=$BASE|g" \
      -e "s|/proc/|$PROC/|g" \
      "$ROOT/app/src/main/assets/scripts/smb_status.sh" > "$TMP/smb_status.sh"
  sed -e "s|BASE=/data/local/tmp/isodroid-smb|BASE=$BASE|g" \
      -e "s|/proc/|$PROC/|g" \
      "$ROOT/app/src/main/assets/scripts/smb_stop.sh" > "$TMP/smb_stop.sh"

  # start keeps the real /proc/$PID liveness check but uses fake net/gadget trees.
  # Placeholders avoid sed re-matching paths it has just inserted.
  sed -e "s|BASE=/data/local/tmp/isodroid-smb|BASE=@BASE@|g" \
      -e "s|/proc/net/tcp6|@TCP6@|g" \
      -e "s|/proc/net/tcp|@TCP@|g" \
      -e "s|/sys/kernel/config/usb_gadget|@SYSKG@|g" \
      -e "s|/config/usb_gadget|@CFGG@|g" \
      -e "s|@BASE@|$BASE|g" \
      -e "s|@TCP6@|$PROC/net/tcp6|g" \
      -e "s|@TCP@|$PROC/net/tcp|g" \
      -e "s|@SYSKG@|$TMP/gadget/sys/usb_gadget|g" \
      -e "s|@CFGG@|$TMP/gadget/config/usb_gadget|g" \
      "$ROOT/app/src/main/assets/scripts/smb_start.sh" > "$TMP/smb_start.sh"
}

make_env() {
  if [ -n "${BASE:-}" ] && [ -f "$BASE/smbd.pid" ]; then
    kill "$(cat "$BASE/smbd.pid" 2>/dev/null)" 2>/dev/null || true
  fi
  if [ -n "${TMP:-}" ]; then ALL_TMPS="$ALL_TMPS $TMP"; fi
  TMP="$(mktemp -d)"
  MOCKBIN="$TMP/bin"; mkdir -p "$MOCKBIN"
  cat > "$MOCKBIN/losetup" <<'EOF'
#!/usr/bin/env sh
echo "losetup $*" >> "${MOCK_LOG:?}"
case "$1" in -f) echo "${FAKE_LOOP:-/dev/block/loop7}" ;; esac
exit ${LOSETUP_RC:-0}
EOF
  cat > "$MOCKBIN/mount" <<'EOF'
#!/usr/bin/env sh
echo "mount $*" >> "${MOCK_LOG:?}"
exit ${MOUNT_RC:-0}
EOF
  cat > "$MOCKBIN/umount" <<'EOF'
#!/usr/bin/env sh
echo "umount $*" >> "${MOCK_LOG:?}"
exit 0
EOF
  chmod +x "$MOCKBIN"/*
  MOCK_LOG="$TMP/mock.log"; : > "$MOCK_LOG"; export MOCK_LOG
  export LOSETUP_RC=0 MOUNT_RC=0
  export PATH="$MOCKBIN:$PATH"
  export ISODROID_NS=1 # exercise the script body, not the nsenter trampoline

  BASE="$TMP/base"; mkdir -p "$BASE" "$BASE/mnt"
  PROC="$TMP/proc"; mkdir -p "$PROC/net" "$PROC/999998" "$PROC/999999"
  : > "$PROC/net/tcp"; : > "$PROC/net/tcp6"; : > "$PROC/mounts"

  LIB="$TMP/lib"; mkdir -p "$LIB"
  cat > "$LIB/libisodroid_smbd.so" <<'EOF'
#!/usr/bin/env sh
echo "isodroid-smbd: listening" >&2
exec sleep 5
EOF
  chmod +x "$LIB/libisodroid_smbd.so"

  copy_scripts
}

make_job() { # <native-dir> <share-count> [n name path type ro]...
  local nativedir="$1" count="$2"; shift 2
  {
    echo "NATIVE_DIR='$nativedir'"
    echo "PORT='445'"
    echo "SMB_USER='isodroid'"
    echo "SMB_PASS='secret'"
    echo "SHARE_COUNT=$count"
    while [ "$#" -ge 5 ]; do
      local n="$1" name="$2" path="$3" type="$4" ro="$5"; shift 5
      echo "SHARE_${n}_NAME='$name'"
      echo "SHARE_${n}_PATH='$path'"
      echo "SHARE_${n}_TYPE='$type'"
      echo "SHARE_${n}_RO='$ro'"
    done
  } > "$TMP/job"
}

log "== smb_start.sh =="

make_env
run_cap out rc sh "$TMP/smb_start.sh" "$TMP/nope"
assert_eq "missing job rc" "1" "$rc"
assert_contains "missing job message" "$out" "Error: SMB job file missing"

make_env
mkdir -p "$TMP/empty"
make_job "$TMP/empty" 0
run_cap out rc sh "$TMP/smb_start.sh" "$TMP/job"
assert_eq "missing server binary rc" "1" "$rc"
assert_contains "missing server binary message" "$out" "SMB server binary not found"

make_env
make_job "$LIB" 1 1 Photos "$TMP/missing" folder 1
run_cap out rc sh "$TMP/smb_start.sh" "$TMP/job"
assert_eq "missing folder rc" "1" "$rc"
assert_file_contains "missing folder is logged" "$BASE/smbd.log" "skip share Photos: folder not found"
assert_contains "no usable shares status" "$out" "Error: No share could be set up"

make_env
: > "$TMP/disk.img"
mkdir -p "$TMP/gadget/config/usb_gadget/g1/functions/mass_storage.0/lun.0"
echo "$TMP/disk.img" > "$TMP/gadget/config/usb_gadget/g1/functions/mass_storage.0/lun.0/file"
make_job "$LIB" 1 1 Disk "$TMP/disk.img" image 1
run_cap out rc sh "$TMP/smb_start.sh" "$TMP/job"
assert_eq "image in use rc" "1" "$rc"
assert_file_contains "image in use is logged" "$BASE/smbd.log" "skip share Disk: image is in use over USB"
assert_not_contains "image in use skips losetup" "$(cat "$MOCK_LOG")" "losetup"

make_env
: > "$TMP/disk.img"
export MOUNT_RC=1
make_job "$LIB" 1 1 Disk "$TMP/disk.img" image 0
run_cap out rc sh "$TMP/smb_start.sh" "$TMP/job"
assert_eq "image mount failure rc" "1" "$rc"
assert_file_contains "mount failure is logged" "$BASE/smbd.log" "could not mount image"
assert_file_contains "loop device released" "$MOCK_LOG" "losetup -d /dev/block/loop7"

make_env
mkdir -p "$TMP/share"
echo "  0: 0100007F:01BD 00000000:0000 0A" > "$PROC/net/tcp"
make_job "$LIB" 1 1 Photos "$TMP/share" folder 1
run_cap out rc sh "$TMP/smb_start.sh" "$TMP/job"
assert_eq "folder share success rc" "0" "$rc"
assert_contains "folder share success status" "$out" "Success"
assert_file_contains "job has sanitized share" "$BASE/job.conf" "SHARE_1_NAME='Photos'"
assert_file_contains "job has share count" "$BASE/job.conf" "SHARE_COUNT=1"
assert_file_contains "daemon log captured" "$BASE/smbd.log" "isodroid-smbd: listening"
if [ -f "$BASE/smbd.pid" ]; then kill "$(cat "$BASE/smbd.pid" 2>/dev/null)" 2>/dev/null || true; fi

log "== smb_status.sh =="

make_env
run_cap out rc sh "$TMP/smb_status.sh"
assert_eq "stopped rc" "0" "$rc"
assert_contains "stopped output" "$out" "Stopped"

echo "  0: 0100007F:01BD 00000000:0000 0A" > "$PROC/net/tcp"
run_cap out rc sh "$TMP/smb_status.sh"
assert_contains "running by listening port" "$out" "Running"

: > "$PROC/net/tcp"
echo "999999" > "$BASE/smbd.pid"
echo "libisodroid_smbd.so" > "$PROC/999999/cmdline"
run_cap out rc sh "$TMP/smb_status.sh"
assert_contains "running by pidfile and cmdline" "$out" "Running"

echo "/system/bin/some other daemon" > "$PROC/999999/cmdline"
run_cap out rc sh "$TMP/smb_status.sh"
assert_contains "stale pidfile is ignored" "$out" "Stopped"

log "== smb_stop.sh =="

make_env
echo "999999" > "$BASE/smbd.pid"
echo "libisodroid_smbd.so" > "$PROC/999999/cmdline"
echo "isodroid_smbd" > "$PROC/999998/cmdline"
mkdir -p "$BASE/mnt/Photos"
echo "/dev/block/loop7 $BASE/mnt/Photos rw" > "$PROC/mounts"
echo "/dev/block/loop7 $BASE/mnt/Photos" > "$BASE/loops"
echo "SMB_PASS=secret" > "$BASE/job.conf"
run_cap out rc sh "$TMP/smb_stop.sh"
assert_eq "stop rc" "0" "$rc"
assert_contains "stop output" "$out" "Success"
assert_file_contains "share was unmounted" "$MOCK_LOG" "umount $BASE/mnt/Photos"
assert_file_contains "loop device released" "$MOCK_LOG" "losetup -d /dev/block/loop7"
assert_absent "pidfile removed" "$BASE/smbd.pid"
assert_absent "loops file removed" "$BASE/loops"
assert_absent "job file removed" "$BASE/job.conf"
assert_absent "mount dir removed" "$BASE/mnt/Photos"

run_cap out rc sh "$TMP/smb_stop.sh"
assert_eq "stop is idempotent" "0" "$rc"
assert_contains "second stop output" "$out" "Success"

log "== summary =="
log "passed=$PASS failed=$FAIL"
[ "$FAIL" -eq 0 ]
