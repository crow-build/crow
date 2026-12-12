"""Measure four round trips on an already-open isolated debug screen. Emit JSONL on stdout."""

import argparse
import json
import subprocess
import time

PACKAGES = {
    "showcase": "crow.showcase.crowperf",
    "stack": "crow.showcase.crowperf",
    "raven": "build.crow.raven.crowperf",
    "raven-multi": "build.crow.raven.crowperf",
}
COLUMNS = ["IntendedVsync", "DrawStart", "SyncQueued", "FrameCompleted", "FrameDeadline"]


def frame_rows(dump):
    for block in dump.split("---PROFILEDATA---")[1::2]:
        lines = block.strip().splitlines()
        for row in lines[1:]:
            frame = dict(zip(lines[0].split(","), map(int, row.rstrip(",").split(","))))
            if frame["Flags"] == 0 and frame["IntendedVsync"] < frame["FrameCompleted"] < 2**62:
                yield [frame[name] for name in COLUMNS]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    parser.add_argument("screen", choices=PACKAGES)
    parser.add_argument("version", choices=["before", "after"])
    parser.add_argument("block", type=int)
    args = parser.parse_args()
    package = PACKAGES[args.screen]

    def shell(command):
        return subprocess.check_output(["adb", "-s", args.serial, "shell", command], text=True).strip()

    def check_focus():
        if package + "/" not in shell("dumpsys window | grep mCurrentFocus"):
            raise SystemExit(f"Open {package} first. Stopping without sending more gestures.")

    device = shell("getprop ro.product.model")
    a, b = (1630, 760) if args.screen == "showcase" else (760, 1630)
    if args.screen == "stack":
        # Start on the 3D Stack tab at depth 3 on a 1080 x 2400 display. Capture each
        # action separately so the second animation cannot evict the first from gfxinfo.
        groups = [
            ("stack-push", [("tap 310 2055", 1.0)]),
            ("stack-drag", [("swipe 530 610 530 1820 520", 1.0)]),
        ]
    else:
        actions = [(f"swipe 535 {start} 535 {end} 680", 0.55) for start, end in [(a, b), (b, a)]]
        groups = [(args.screen, actions)]
    for run in range(5):
        for screen, actions in groups:
            check_focus()
            if run:
                shell(f"dumpsys gfxinfo {package} reset > /dev/null")
            for action, pause in actions:
                check_focus()
                shell(f"input {action}")
                time.sleep(pause)
            check_focus()
            if run == 0:
                continue
            frames = list(frame_rows(shell(f"dumpsys gfxinfo {package} framestats")))
            if len(frames) <= 30:
                raise SystemExit("Too few completed frames. Check the selected screen.")
            sample = dict(screen=screen, build="debug", version=args.version, device=device,
                          block=args.block, run=run, columns=COLUMNS, frames=frames)
            print(json.dumps(sample, separators=(",", ":")), flush=True)


if __name__ == "__main__":
    main()
