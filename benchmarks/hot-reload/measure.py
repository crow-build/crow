#!/usr/bin/env python3
"""Measures `crow dev` hot reload on a device: edit-to-UI time and whether local state survives.

Setup (docs/benchmarks/HOT-RELOAD.md): a crow dev build of the app running (`crow run`), a
`crow dev` session (which forwards 127.0.0.1:19876 to the app's dev agent), and the state to check
already on screen. Each run edits STRING in FILE to a new literal, polls the agent's UI tree every
10 ms until the new text shows, checks STATE_TEXT is still there, and pairs the run with the
`crow dev:` line the daemon logged for it (compile, dex, push and apply times). FILE is restored at
the end.

STRING is a literal, so its edits are instant: `crow dev` sends the new value without compiling. With
the label mode=compile, every other edit also puts parentheses around it, so each one changes the code
and has to be compiled.

usage: measure.py FILE STRING STATE_TEXT DAEMON_LOG OUT.jsonl RUNS [label=value ...]
"""
import json, re, socket, struct, sys, time

CMD_DUMP_TREE = 8
LINE = re.compile(r"crow dev: .*Reloaded (\d+) class\(es\) \((\d+) B delta DEX\) in (\d+) ms "
                  r"\(compile=(\d+)ms, diff=(\d+)ms, dex=(\d+)ms, push=(\d+)ms, apply=(\d+)ms\)")

INSTANT = re.compile(r"crow dev: .*Updated (\d+) values? in (\d+) ms \(no compile, push=(\d+)ms, apply=(\d+)ms\)")


def tree(port=19876):
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    s.sendall(struct.pack(">i", CMD_DUMP_TREE))
    head = b""
    while len(head) < 8:
        chunk = s.recv(8 - len(head))
        if not chunk:
            raise IOError("agent closed the connection")
        head += chunk
    _, n = struct.unpack(">ii", head)
    body = b""
    while len(body) < n:
        chunk = s.recv(n - len(body))
        if not chunk:
            break
        body += chunk
    s.close()
    return body.decode("utf-8", "replace")


def main():
    path, string, state, log, out, runs = sys.argv[1:7]
    labels = dict(a.split("=", 1) for a in sys.argv[7:])
    compiled = labels.get("mode") == "compile"
    source = open(path, encoding="utf-8").read()
    literal = '"%s"' % string
    assert source.count(literal) == 1, "STRING must appear exactly once in FILE"
    assert state in tree(), "STATE_TEXT isn't on screen: set the state up first"
    rows = []
    try:
        for i in range(1, int(runs) + 1):
            # Bracketed, so no run's text contains another's ("reload 1" is inside "reload 10").
            edited = "%s [reload %d]" % (string, i)
            seen_lines = len(open(log).read().splitlines())
            t0 = time.monotonic()
            open(path, "w", encoding="utf-8").write(source.replace(literal, ('("%s")' if compiled and i % 2 else '"%s"') % edited))
            ms, dump = None, ""
            while time.monotonic() - t0 < 30:
                try:
                    dump = tree()
                except OSError:
                    dump = ""
                if edited in dump:
                    ms = (time.monotonic() - t0) * 1000
                    break
                time.sleep(0.01)
            time.sleep(1.0)  # let the daemon finish logging and the remounted UI settle
            # The dump that first shows the edit can be mid-remount: on a phone, the header had
            # the new text while the lazy list hadn't yet put the state's item back. State is
            # judged on a settled dump; the first dump's answer is kept to show that gap.
            settled = tree()
            lines = open(log).read().splitlines()[seen_lines:]
            logged = [m for m in map(LINE.search, lines) if m]
            instant = [m for m in map(INSTANT.search, lines) if m]
            row = dict(labels, run=i, editToUiMs=round(ms, 1) if ms is not None else None,
                       statePreserved=state in settled, stateInFirstDump=state in dump)
            if logged:
                keys = ("classes", "deltaDexBytes", "reloadMs", "compileMs", "diffMs", "dexMs", "pushMs", "applyMs")
                row.update(zip(keys, map(int, logged[-1].groups())))
            elif instant:
                keys = ("values", "reloadMs", "pushMs", "applyMs")
                row.update(zip(keys, map(int, instant[-1].groups())))
            rows.append(row)
            print(json.dumps(row, ensure_ascii=False), flush=True)
            time.sleep(1.0)
    finally:
        open(path, "w", encoding="utf-8").write(source)
        # Wait for the restore to reach the app, so a following batch starts from the original
        # text instead of matching against this batch's last edit.
        t0 = time.monotonic()
        while time.monotonic() - t0 < 30 and "[reload " in tree():
            time.sleep(0.05)
    with open(out, "w") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    main()
