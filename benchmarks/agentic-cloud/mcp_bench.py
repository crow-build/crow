"""Drives a headless session the way a coding agent does: through `crow mcp` over stdio.

Usage: mcp_bench.py <crow-binary> <project-dir> <out.jsonl> [sustain-seconds] [--resume-only | --cold]

Writes one JSON line per tool call ({"kind":"mcp","op",...,"ms","ok"}) and one summary line per
operation (median, p90, max). With sustain-seconds > 0 it then loops edit -> hot reload with a
screenshot -> press with a screenshot until the time is up, to expose shared-CPU throttling.
--resume-only measures just the first act after a host suspend; --cold starts a session in a
fresh container and takes the first screenshot."""

import base64
import glob
import json
import os
import statistics
import subprocess
import sys
import time

crow, proj, out_path = sys.argv[1], sys.argv[2], sys.argv[3]
sustain = int(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[4].isdigit() else 0
resume_only = "--resume-only" in sys.argv
cold = "--cold" in sys.argv
out = open(out_path, "a")
proc = subprocess.Popen([crow, "mcp"], cwd=proj, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                        stderr=subprocess.DEVNULL, text=True, bufsize=1)
seq = [0]


def rpc(method, params=None):
    seq[0] += 1
    msg = {"jsonrpc": "2.0", "id": seq[0], "method": method}
    if params is not None:
        msg["params"] = params
    proc.stdin.write(json.dumps(msg) + "\n")
    proc.stdin.flush()
    while True:
        line = proc.stdout.readline()
        if not line:
            raise SystemExit("crow mcp closed stdout")
        reply = json.loads(line)
        if reply.get("id") == seq[0]:
            return reply


timings = {}


def call(op, name, args):
    t0 = time.monotonic()
    reply = rpc("tools/call", {"name": name, "arguments": args})
    ms = round((time.monotonic() - t0) * 1000, 1)
    result = reply.get("result") or {}
    ok = reply.get("error") is None and not result.get("isError", False)
    image_bytes = sum(len(base64.b64decode(c["data"])) for c in result.get("content", [])
                      if c.get("type") == "image")
    text = " ".join(c.get("text", "") for c in result.get("content", []) if c.get("type") == "text")
    rec = {"kind": "mcp", "op": op, "ms": ms, "ok": ok, "t": round(time.time(), 1)}
    if image_bytes:
        rec["image_bytes"] = image_bytes
    if not ok:
        rec["error"] = (text or json.dumps(reply.get("error")))[:400]
    out.write(json.dumps(rec) + "\n")
    out.flush()
    timings.setdefault(op, []).append(ms)
    return ok, text


rpc("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                   "clientInfo": {"name": "phase0", "version": "1"}})
proc.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n")
proc.stdin.flush()

press = {"target": "headless", "steps": [{"action": "press", "target": "Increment"}]}

if resume_only:
    call("first_act_after_resume", "crow_act", dict(press, screenshot=True))
elif cold:
    call("cold_session_start", "crow_session", {"action": "start", "device": "phone"})
    call("cold_first_act_screenshot", "crow_act", dict(press, screenshot=True))
else:
    started, _ = call("session_start", "crow_session", {"action": "start", "device": "phone"})
    if not started:
        # Nothing below means anything without a session; record the failure and stop.
        sustain = -1
if not resume_only and not cold and sustain >= 0:
    for _ in range(10):
        call("snapshot", "crow_snapshot", {"target": "headless"})
    for _ in range(10):
        call("act", "crow_act", press)
    for _ in range(10):
        call("act_screenshot", "crow_act", dict(press, screenshot=True))
    for _ in range(10):
        call("screenshot", "crow_screenshot", {"target": "headless"})

    screen = next(iter(glob.glob(os.path.join(proj, "src/main/kotlin/**/HomeScreen.kt"),
                                 recursive=True)), None)
    original = open(screen).read() if screen else ""

    def edit(i):
        # The scaffold's title literal; each edit is a real Kotlin change the compiler must apply.
        with open(screen, "w") as f:
            f.write(original.replace("Welcome to", f"Edit {i} of"))

    for i in range(3):
        edit(i)
        ok, _ = call("hot_reload_screenshot", "crow_hot_reload",
                     {"target": "headless", "screenshot": True})
    ok, text = call("state_after_reload", "crow_snapshot", {"target": "headless"})
    call("config_dark", "crow_session", {"action": "config", "darkTheme": True})
    call("checkpoint", "crow_session", {"action": "checkpoint"})
    call("act_after_checkpoint", "crow_act", dict(press, screenshot=True))

    end = time.monotonic() + sustain
    i = 3
    failures = 0
    while time.monotonic() < end and failures < 3:
        edit(i)
        r_ok, _ = call("sustained_reload", "crow_hot_reload", {"target": "headless", "screenshot": True})
        a_ok, _ = call("sustained_act", "crow_act", dict(press, screenshot=True))
        failures = 0 if (r_ok and a_ok) else failures + 1
        i += 1
    if screen:
        with open(screen, "w") as f:
            f.write(original)

for op, ms in timings.items():
    ms_sorted = sorted(ms)
    p90 = ms_sorted[min(len(ms_sorted) - 1, int(round(0.9 * (len(ms_sorted) - 1))))]
    out.write(json.dumps({"kind": "mcp_summary", "op": op, "n": len(ms),
                          "median_ms": statistics.median(ms), "p90_ms": p90,
                          "max_ms": max(ms)}) + "\n")
out.close()
proc.stdin.close()
proc.wait(timeout=30)
