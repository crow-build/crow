"""Coding-agent stand-in: holds N MiB resident (default 300), the upper middle of the 150-350 MiB a
CLI coding agent uses (AGENTIC-CLOUD.md §5.4), and touches it every few seconds so it stays hot
instead of being swapped out for free."""

import sys
import time

mib = int(sys.argv[1]) if len(sys.argv) > 1 else 300
page = 4096
buf = bytearray(mib * 1024 * 1024)
while True:
    for i in range(0, len(buf), page):
        buf[i] = (buf[i] + 1) & 0xFF
    time.sleep(5)
