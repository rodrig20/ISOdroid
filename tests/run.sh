#!/usr/bin/env bash
set -u
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FAIL=0

run() {
  echo ">> $1"
  if bash "$1"; then
    echo "OK: $1"
  else
    echo "FAILED: $1"
    FAIL=1
  fi
  echo
}

run "$DIR/test_gadget_common.sh"
run "$DIR/test_smb_scripts.sh"
run "$DIR/test_static_diagnostics.sh"

if [ "$FAIL" -ne 0 ]; then
  echo "One or more test groups failed."
  exit 1
fi
echo "All test groups passed."
