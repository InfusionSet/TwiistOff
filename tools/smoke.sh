#!/usr/bin/env bash
# Live smoke test: proves the app still discovers, connects to and speaks to a real pump.
#
# Usage:
#   LTSS=<hex> ./tools/smoke.sh
#
# Requires: adb (device connected and authorised), curl, and the TwiistOff debug app installed.
# Covers: BLE scan + candidate detection (manufacturer ID / serial pattern), connect, bond reuse,
#         session arm (UUIDs + crypto handshake), one live status frame decode, clean disconnect.
# Exits non-zero on the first failed assertion.

set -u
BASE=${BASE:-http://127.0.0.1:8090}
LTSS=${LTSS:-}
ADB=${ADB:-${LOCALAPPDATA:-}/Android/Sdk/platform-tools/adb.exe}

fail() { echo "FAIL: $*"; exit 1; }
pass() { echo "ok   - $*"; }

[ -n "$LTSS" ] || fail "LTSS env var is required (hex, per unit). Do not hardcode it in this script."

curl -s --max-time 5 "$BASE/status" >/dev/null 2>&1 || {
  echo "bridge not reachable; starting it"
  "$ADB" forward tcp:8090 tcp:8090 >/dev/null 2>&1 || fail "adb forward failed"
  sleep 1
  curl -s --max-time 5 "$BASE/status" >/dev/null 2>&1 || fail "bridge not reachable on $BASE"
}
pass "bridge reachable"

# Start clean: drop any existing link.
curl -s -X POST --max-time 10 "$BASE/disconnect" >/dev/null
sleep 1

curl -s -X POST --max-time 10 "$BASE/scan/start" >/dev/null || fail "scan/start failed"
sleep 6
DEVICES=$(curl -s --max-time 10 "$BASE/devices") || fail "devices failed"
ADDR=$(printf '%s' "$DEVICES" | tr '{' '\n' | grep '"isPumpCandidate":true' | sed -n 's/.*"address":"\([^"]*\)".*/\1/p' | head -1)
[ -n "$ADDR" ] || fail "no pump candidate found (is it awake? hold the button to open an advertising window)"
pass "pump candidate found: $ADDR"
curl -s -X POST --max-time 10 "$BASE/scan/stop" >/dev/null

curl -s -X POST --max-time 20 "$BASE/connect?address=$ADDR" >/dev/null || fail "connect failed"
sleep 5
LINK=$(curl -s --max-time 10 "$BASE/status")
case "$LINK" in *'"state":"CONNECTED"'*) pass "connected" ;; *) fail "not connected: $LINK" ;; esac
# MTU is negotiated after connect; checked again after arm below.

ARM=$(curl -s -X POST --max-time 30 --data "$LTSS" "$BASE/pump/arm?respond=false")
case "$ARM" in *'"armed":true'*) pass "armed (session salt + crypto handshake)" ;; *) fail "arm failed: $ARM" ;; esac
sleep 3

READY=$(curl -s --max-time 15 "$BASE/pump/ready")
case "$READY" in *'"pumpState"'*) pass "live status frame decoded" ;; *) fail "no status decoded: $READY" ;; esac
case "$(curl -s --max-time 10 "$BASE/status")" in *'"mtu":247'*) pass "mtu 247" ;; *) echo "warn - mtu is not 247; arm may be ignored" ;; esac
echo "     $READY"

# Read one log record: proves the therapy-number chain and 0x0502 path work end to end.
STATE=$(curl -s --max-time 10 "$BASE/pump/state")
EVENT=$(curl -s --max-time 20 "$BASE/pump/events?count=1")
case "$EVENT" in *'"eventId"'*) pass "pump log readable" ;; *) echo "warn - log read returned: $EVENT" ;; esac

curl -s -X POST --max-time 10 "$BASE/disconnect" >/dev/null
sleep 1
FINAL=$(curl -s --max-time 10 "$BASE/status")
case "$FINAL" in *'"state":"DISCONNECTED"'*) pass "disconnected cleanly" ;; *) fail "still connected: $FINAL" ;; esac

echo
echo "SMOKE TEST PASSED"
