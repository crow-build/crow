"""Samples whole-machine memory every 100 ms and writes each step's peak as a JSON line.

The step name comes from a file bench.sh rewrites; a change closes the previous step's record.
Used memory is MemTotal - MemAvailable (/proc/meminfo), so it covers every process plus
non-reclaimable kernel memory on the VM; swap is SwapTotal - SwapFree."""

import json
import os
import sys
import time

step_file, out_file = sys.argv[1], sys.argv[2]


def meminfo():
    vals = {}
    with open("/proc/meminfo") as f:
        for line in f:
            k, v = line.split(":", 1)
            vals[k] = int(v.split()[0]) // 1024
    return vals["MemTotal"] - vals["MemAvailable"], vals.get("SwapTotal", 0) - vals.get("SwapFree", 0)


def current_step():
    try:
        with open(step_file) as f:
            return f.read().strip()
    except OSError:
        return ""


step, peak_mem, peak_swap, start = None, 0, 0, time.time()
while True:
    s = current_step()
    used, swap = meminfo()
    if s != step:
        if step:
            with open(out_file, "a") as f:
                f.write(json.dumps({"kind": "mem", "step": step, "peak_used_mib": peak_mem,
                                    "peak_swap_mib": peak_swap,
                                    "seconds": round(time.time() - start, 1)}) + "\n")
        if s == "__exit__":
            break
        step, peak_mem, peak_swap, start = s, used, swap, time.time()
    peak_mem, peak_swap = max(peak_mem, used), max(peak_swap, swap)
    time.sleep(0.1)
