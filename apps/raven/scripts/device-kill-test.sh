#!/usr/bin/env bash
# Device verification for Raven R6b2: kill -9 resume vs am force-stop (`RAVEN-R6.md` §2).
#
# Usage:
#   ANDROID_SERIAL=<device-serial> ./apps/raven/scripts/device-kill-test.sh [--skip-build]
#
# What it verifies on a connected Android device or emulator:
#   1. Builds (unless --skip-build) and installs the Raven debug APK.
#   2. Case 1 (kill -9): drives an offline scripted two-step tool turn via FakeBackend
#      (`raven-debug://run?backend=fake&prompt=trigger:twostep+5000`), kills the process with
#      `kill -9` immediately after step 1 lands in `events.wal`, relaunches Raven, and verifies:
#      - run_1 resumed (`run_resumed` in `events.wal`) and finished (`run_finished`)
#      - step 1 executed exactly once (`tool_call_started` count == 1 for `step1_call`)
#      - step 2 completed (`memory/step2.txt` written)
#      - exactly ONE assistant bubble exists for `run_1` in `chat.cstore` (status Complete)
#   3. Case 2 (am force-stop): drives a second two-step tool turn (`run_2`), stops the app with
#      `adb shell am force-stop` after step 1 lands in `events.wal`, relaunches Raven, and verifies:
#      - run_2 ended with `run_stopped` and NEVER resumed (`run_resumed` count == 0)
#      - step 2 never ran for `run_2`
#      - the `run_2` bubble in `chat.cstore` stays `Stopped`

set -euo pipefail

PKG="build.crow.raven"
ACTIVITY="build.crow.raven/crow.raven.CrowMainActivity"
AGENT_ID="huginn"
WAL_REL="files/raven/ravens/agents/${AGENT_ID}/events.wal"
STEP2_REL="files/raven/ravens/agents/${AGENT_ID}/workspace/memory/step2.txt"
STORE_REL="files/raven/chat.cstore"
STORE_WAL_REL="files/raven/chat.cstore.wal"
APK_PATH="apps/raven/build/outputs/apk/debug/raven-debug.apk"

SKIP_BUILD=0
for arg in "$@"; do
  case "$arg" in
    --skip-build) SKIP_BUILD=1 ;;
    -h|--help)
      sed -n '2,22p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

if [[ -z "${ANDROID_SERIAL:-}" ]]; then
  echo "ERROR: ANDROID_SERIAL is not set. Example:" >&2
  echo "  ANDROID_SERIAL=<serial> $0" >&2
  exit 2
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
cd "$REPO_ROOT"

adb_s() {
  adb -s "$ANDROID_SERIAL" "$@"
}

# Dump binary events.wal from the device and parse it into JSON lines on stdout.
read_wal_json() {
  local tmp
  tmp="$(mktemp)"
  trap 'rm -f "$tmp"' RETURN
  if ! adb_s exec-out run-as "$PKG" cat "$WAL_REL" >"$tmp" 2>/dev/null; then
    echo "[]"
    return 0
  fi
  python3 - "$tmp" <<'PY'
import json, struct, sys
data = open(sys.argv[1], "rb").read()
events = []
if len(data) >= 8:
    off = 8
    while off + 16 <= len(data):
        seq, plen, _crc = struct.unpack(">QII", data[off:off+16])
        off += 16
        if off + plen > len(data):
            break
        raw = data[off:off+plen]
        off += plen
        try:
            ev = json.loads(raw.decode("utf-8"))
            ev["_seq"] = seq
            events.append(ev)
        except Exception:
            break
print(json.dumps(events))
PY
}

# Replay chat.cstore + chat.cstore.wal from the device and print decoded messages as JSON.
read_store_messages_json() {
  local tmp_snap tmp_wal
  tmp_snap="$(mktemp)"
  tmp_wal="$(mktemp)"
  trap 'rm -f "$tmp_snap" "$tmp_wal"' RETURN
  adb_s exec-out run-as "$PKG" cat "$STORE_REL" >"$tmp_snap" 2>/dev/null || true
  adb_s exec-out run-as "$PKG" cat "$STORE_WAL_REL" >"$tmp_wal" 2>/dev/null || true
  python3 - "$tmp_snap" "$tmp_wal" <<'PY'
import json, sys, zlib

def unpack_fields(raw):
    # StoreCodecs.packFields: "<count>|" then "<len>:<text>" per field.
    out = []
    bar = raw.find("|")
    if bar <= 0:
        return out
    count = int(raw[:bar])
    pos = bar + 1
    n = len(raw)
    while pos < n and len(out) < count:
        colon = raw.find(":", pos)
        if colon <= pos:
            break
        length = int(raw[pos:colon])
        start = colon + 1
        end = start + length
        if end > n:
            break
        out.append(raw[start:end])
        pos = end
    return out

store = {}
snap_text = open(sys.argv[1], "r", encoding="utf-8", errors="replace").read()
header = "crow-store/v1\n"
if snap_text.startswith(header):
    pos = len(header)
    n = len(snap_text)
    while pos < n:
        kc = snap_text.find(":", pos)
        if kc <= pos:
            break
        kl = int(snap_text[pos:kc])
        ks = kc + 1
        ke = ks + kl
        if ke >= n:
            break
        k = snap_text[ks:ke]
        vc = snap_text.find(":", ke)
        if vc <= ke:
            break
        vl = int(snap_text[ke:vc])
        vs = vc + 1
        ve = vs + vl
        if ve > n:
            break
        store[k] = snap_text[vs:ve]
        pos = ve
        if pos < n and snap_text[pos] == "\n":
            pos += 1

wal_text = open(sys.argv[2], "r", encoding="utf-8", errors="replace").read()
pos = 0
n = len(wal_text)
while pos < n:
    if not wal_text.startswith("R|", pos):
        break
    c_start = pos + 2
    c_end = wal_text.find("|", c_start)
    if c_end <= c_start:
        break
    expected_crc = int(wal_text[c_start:c_end], 16)
    l_start = c_end + 1
    colon = wal_text.find(":", l_start)
    if colon <= l_start:
        break
    body_len = int(wal_text[l_start:colon])
    b_start = colon + 1
    b_end = b_start + body_len
    if b_end > n:
        break
    body = wal_text[b_start:b_end]
    if (zlib.crc32(body.encode("utf-8")) & 0xFFFFFFFF) != expected_crc:
        break
    fields = unpack_fields(body)
    if len(fields) >= 2:
        put_n = int(fields[0])
        rem_n = int(fields[1])
        idx = 2
        for _ in range(put_n):
            store[fields[idx]] = fields[idx + 1]
            idx += 2
        for _ in range(rem_n):
            store.pop(fields[idx], None)
            idx += 1
    pos = b_end
    if pos < n and wal_text[pos] == "\n":
        pos += 1

messages = []
for k, v in store.items():
    if not k.startswith("messages/") or k == "messages/__order__":
        continue
    f = unpack_fields(v)
    if len(f) < 9:
        continue
    messages.append({
        "id": f[0],
        "conversationId": f[1],
        "role": f[2],
        "text": f[3],
        "status": f[5],
        "runId": f[15] if len(f) > 15 and f[15] else None,  # MessageCodec field 15
    })
print(json.dumps(messages))
PY
}

# Poll until a Python predicate over events.wal returns exit code 0, with a deadline.
wait_for_wal_condition() {
  local description="$1"
  local timeout_sec="$2"
  local py_expr="$3"
  local start_ts now_ts
  start_ts="$(date +%s)"
  while true; do
    local events_json
    events_json="$(read_wal_json)"
    if python3 -c "import json,sys; events=json.loads(sys.argv[1]); sys.exit(0 if ($py_expr) else 1)" "$events_json"; then
      return 0
    fi
    now_ts="$(date +%s)"
    if (( now_ts - start_ts >= timeout_sec )); then
      echo "Timed out waiting for: $description" >&2
      echo "WAL events: $events_json" >&2
      return 1
    fi
    sleep 0.25
  done
}

# Poll until a Python predicate over chat.cstore messages returns exit code 0, with a deadline.
wait_for_store_condition() {
  local description="$1"
  local timeout_sec="$2"
  local py_expr="$3"
  local start_ts now_ts
  start_ts="$(date +%s)"
  while true; do
    local msgs_json
    msgs_json="$(read_store_messages_json)"
    if python3 -c "import json,sys; msgs=json.loads(sys.argv[1]); sys.exit(0 if ($py_expr) else 1)" "$msgs_json"; then
      return 0
    fi
    now_ts="$(date +%s)"
    if (( now_ts - start_ts >= timeout_sec )); then
      echo "Timed out waiting for: $description" >&2
      echo "Store messages: $msgs_json" >&2
      return 1
    fi
    sleep 0.25
  done
}

if [[ "$SKIP_BUILD" -eq 0 ]]; then
  echo "Building debug APK..."
  gradle :apps:raven:assembleDebug
fi

if [[ ! -f "$APK_PATH" ]]; then
  echo "ERROR: Debug APK not found at $APK_PATH" >&2
  exit 1
fi

echo "Installing $APK_PATH onto $ANDROID_SERIAL..."
adb_s install -r -t "$APK_PATH"
adb_s shell pm clear "$PKG" >/dev/null
# The first foreground reply asks for POST_NOTIFICATIONS (API 33+); its dialog would cover the
# activity and swallow the next deep link, so grant it up front (a no-op below API 33).
adb_s shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

FAILURES=0

# ------------------------------------------------------------------------------
# Case 1: kill -9 after step 1 lands in events.wal -> resumes with 1 bubble & 1 step-1 execution
# ------------------------------------------------------------------------------
echo "=== Case 1: kill -9 resume ==="
adb_s shell am start -W -n "$ACTIVITY" \
  -d "'raven-debug://run?backend=fake&prompt=trigger:twostep+5000'" >/dev/null

if ! wait_for_wal_condition "step1_call ToolResult in run_1" 30 \
  "any(e.get('type')=='tool_result' and e.get('runId')=='run_1' and e.get('callId')=='step1_call' for e in events)"; then
  echo "FAIL: Case 1 (kill -9) — step 1 never landed in events.wal"
  FAILURES=$((FAILURES + 1))
else
  PID="$(adb_s shell pidof -s "$PKG" | tr -d '\r\n')"
  if [[ -z "$PID" ]]; then
    echo "FAIL: Case 1 (kill -9) — could not find PID for $PKG"
    FAILURES=$((FAILURES + 1))
  else
    echo "Killing $PKG (PID $PID) with kill -9..."
    if ! adb_s shell run-as "$PKG" kill -9 "$PID" 2>/dev/null && ! adb_s shell kill -9 "$PID" 2>/dev/null; then
      # Some OEM builds (MIUI) hide the app's process from run-as and refuse a shell kill.
      # A shell-induced crash ends the process the same abrupt way and takes the same resume path.
      echo "kill -9 refused on this device; crashing the process with am crash instead"
      adb_s shell am crash "$PKG" >/dev/null
    fi
    sleep 1
    echo "Relaunching $PKG..."
    adb_s shell am start -W -n "$ACTIVITY" >/dev/null

    if wait_for_wal_condition "run_1 RunFinished" 30 \
         "any(e.get('type')=='run_finished' and e.get('runId')=='run_1' for e in events)" && \
       wait_for_store_condition "run_1 Complete in chat.cstore" 15 \
         "any(m.get('role')=='Assistant' and m.get('runId')=='run_1' and m.get('status')=='Complete' for m in msgs)"; then
      EVENTS_JSON="$(read_wal_json)"
      MSGS_JSON="$(read_store_messages_json)"
      STEP2_OK=0
      if adb_s shell run-as "$PKG" test -f "$STEP2_REL" 2>/dev/null; then
        STEP2_OK=1
      fi
      if python3 - "$EVENTS_JSON" "$MSGS_JSON" "$STEP2_OK" <<'PY'
import json, sys
events = json.loads(sys.argv[1])
msgs = json.loads(sys.argv[2])
step2_ok = sys.argv[3] == "1"

resumed = [e for e in events if e.get("type") == "run_resumed" and e.get("runId") == "run_1"]
step1_starts = [e for e in events if e.get("type") == "tool_call_started" and e.get("runId") == "run_1" and e.get("callId") == "step1_call"]
step2_results = [e for e in events if e.get("type") == "tool_result" and e.get("runId") == "run_1" and e.get("callId") == "step2_call"]
run1_bubbles = [m for m in msgs if m.get("role") == "Assistant" and m.get("runId") == "run_1"]

errors = []
if len(resumed) < 1:
    errors.append(f"expected run_resumed for run_1, got {len(resumed)}")
if len(step1_starts) != 1:
    errors.append(f"expected exactly 1 step1_call execution, got {len(step1_starts)}")
if len(step2_results) != 1 or not step2_ok:
    errors.append(f"expected step2_call completion and workspace file, got results={len(step2_results)} file={step2_ok}")
if len(run1_bubbles) != 1:
    errors.append(f"expected exactly 1 assistant bubble for run_1, got {len(run1_bubbles)}: {run1_bubbles}")
elif run1_bubbles[0].get("status") != "Complete":
    errors.append(f"expected bubble status Complete, got {run1_bubbles[0].get('status')}")

if errors:
    for err in errors:
        print("  ERROR:", err, file=sys.stderr)
    sys.exit(1)
PY
      then
        echo "PASS: Case 1 (kill -9) — run_1 resumed with 1 bubble, 1 step-1 execution, and step 2 completed"
      else
        echo "FAIL: Case 1 (kill -9) — post-resume assertions failed"
        FAILURES=$((FAILURES + 1))
      fi
    else
      echo "FAIL: Case 1 (kill -9) — run_1 did not finish after relaunch"
      FAILURES=$((FAILURES + 1))
    fi
  fi
fi

# ------------------------------------------------------------------------------
# Case 2: am force-stop after step 1 lands in events.wal -> stays Stopped on relaunch
# ------------------------------------------------------------------------------
echo "=== Case 2: am force-stop stays Stopped ==="
adb_s shell am start -W -n "$ACTIVITY" \
  -d "'raven-debug://run?backend=fake&prompt=trigger:twostep+5000'" >/dev/null

if ! wait_for_wal_condition "step1_call ToolResult in run_2" 30 \
  "any(e.get('type')=='tool_result' and e.get('runId')=='run_2' and e.get('callId')=='step1_call' for e in events)"; then
  echo "FAIL: Case 2 (am force-stop) — step 1 for run_2 never landed in events.wal"
  FAILURES=$((FAILURES + 1))
else
  echo "Force-stopping $PKG via am force-stop..."
  adb_s shell am force-stop "$PKG"
  sleep 1
  echo "Relaunching $PKG..."
  adb_s shell am start -W -n "$ACTIVITY" >/dev/null

  if wait_for_wal_condition "run_2 RunStopped" 20 \
       "any(e.get('type')=='run_stopped' and e.get('runId')=='run_2' for e in events)" && \
     wait_for_store_condition "run_2 Stopped in chat.cstore" 15 \
       "any(m.get('role')=='Assistant' and m.get('runId')=='run_2' and m.get('status')=='Stopped' for m in msgs)"; then
    # Brief settle window to confirm run_2 does not resume after RunStopped.
    sleep 2
    EVENTS_JSON="$(read_wal_json)"
    MSGS_JSON="$(read_store_messages_json)"
    if python3 - "$EVENTS_JSON" "$MSGS_JSON" <<'PY'
import json, sys
events = json.loads(sys.argv[1])
msgs = json.loads(sys.argv[2])

stopped = [e for e in events if e.get("type") == "run_stopped" and e.get("runId") == "run_2"]
resumed = [e for e in events if e.get("type") == "run_resumed" and e.get("runId") == "run_2"]
step2 = [e for e in events if e.get("runId") == "run_2" and e.get("callId") == "step2_call"]
run2_bubbles = [m for m in msgs if m.get("role") == "Assistant" and m.get("runId") == "run_2"]

errors = []
if len(stopped) < 1:
    errors.append("expected run_stopped for run_2")
if resumed:
    errors.append(f"force-stopped run_2 must not resume, got {resumed}")
if step2:
    errors.append(f"force-stopped run_2 must not execute step2_call, got {step2}")
if len(run2_bubbles) != 1 or run2_bubbles[0].get("status") != "Stopped":
    errors.append(f"expected 1 Stopped bubble for run_2, got {run2_bubbles}")

if errors:
    for err in errors:
        print("  ERROR:", err, file=sys.stderr)
    sys.exit(1)
PY
    then
      echo "PASS: Case 2 (am force-stop) — run_2 stayed Stopped without resuming"
    else
      echo "FAIL: Case 2 (am force-stop) — assertions failed"
      FAILURES=$((FAILURES + 1))
    fi
  else
    echo "FAIL: Case 2 (am force-stop) — run_2 did not settle as Stopped"
    FAILURES=$((FAILURES + 1))
  fi
fi

if (( FAILURES > 0 )); then
  echo "RESULT: FAIL ($FAILURES case(s) failed)"
  exit 1
fi
echo "RESULT: ALL CASES PASSED"
