"""summarize-trace.py <trace.pftrace> <variant> <scene> <session> <run> <cooling> <battery> : one JSON line of Raven's per-frame RenderThread and UI numbers.

Needs the `perfetto` Python package (pip install perfetto)."""

import json
import sys

from perfetto.trace_processor import TraceProcessor

tp = TraceProcessor(trace=sys.argv[1])
PKG = "build.crow.raven.crowperf"


def q(s):
    return list(tp.query(s))


def durs(name_like, main=False):
    thread = "t.tid = p.pid" if main else "t.name = 'RenderThread'"
    rows = q(f"""select s.dur/1e6 d from slice s join thread_track tt on s.track_id=tt.id join thread t using(utid)
        join process p using(upid) where p.name = '{PKG}' and s.dur > 0 and {thread} and s.name like '{name_like}' order by d""")
    return [r.d for r in rows]


def pct(ds, p):
    return round(ds[min(len(ds) - 1, int(len(ds) * p))], 2)


frames = durs("DrawFrames%")
n = len(frames)


def per_frame(name_like, main=False):
    return round(sum(durs(name_like, main)) / n, 2)


ops = len(durs("%OpsTask::onExecute%"))
doframe = durs("Choreographer#doFrame%", main=True)
# Keep original names (including dimensions) to separate the strips and single targets.
layers = q(f"""select s.name name, count(*) draws, sum(s.dur)/1e6 ms
    from slice s join thread_track tt on s.track_id=tt.id join thread t using(utid)
    join process p using(upid) where p.name = '{PKG}' and t.name = 'RenderThread'
    and s.dur > 0 and s.name like '%drawLayer%crow-glass%' group by s.name""")


# Intersect scheduled intervals with DrawFrames. CPUs 0–5 are the little cluster on this phone.
def running_time():
    tracks = q(f"""select utid from thread join process using(upid)
        where process.name = '{PKG}' and thread.name = 'RenderThread'""")
    totals = [[0, 0], [0, 0]]
    for track in tracks:
        spans = q(f"""select ts, ts+dur end_ts, cpu from sched
            where utid={track.utid} and dur>0 order by ts""")
        i = 0
        for frame in q(f"""select s.ts ts, s.ts+s.dur end_ts, s.dur>=25000000 slow
            from slice s join thread_track tt on s.track_id=tt.id
            where tt.utid={track.utid} and s.name like 'DrawFrames%' and s.dur>0 order by s.ts"""):
            while i < len(spans) and spans[i].end_ts <= frame.ts:
                i += 1
            j = i
            while j < len(spans) and spans[j].ts < frame.end_ts:
                span = spans[j]
                totals[frame.slow][int(span.cpu >= 6)] += min(
                    frame.end_ts, span.end_ts
                ) - max(frame.ts, span.ts)
                j += 1
    return [[round(t / 1e6, 3) for t in pair] for pair in totals]


def shader_compiles():
    rows = q(f"""select s.id id, s.dur/1e6 ms,
        (s.ts - (select min(o.ts) from slice o where o.track_id=s.track_id
            and o.name like 'drawLayer [crow-overscroll]%'))/1e6 since_stretch
        from slice s
        join thread_track tt on s.track_id=tt.id join thread t using(utid)
        join process p using(upid) where p.name = '{PKG}' and t.name = 'RenderThread'
        and s.name = 'shader_compile' and s.dur > 0""")
    return [
        {
            "ms": round(r.ms, 3),
            "msAfterFirstStretchLayer": round(r.since_stretch, 3)
            if r.since_stretch is not None
            else None,
            "ancestors": [
                a.name for a in q(f"select name from ancestor_slice({r.id})")
            ],
        }
        for r in rows
    ]


# The fixed Run/Rest card can leave the viewport on a long swipe. Separate the frames
# that actually redrew its blur target from the whole-script distribution.
def card_frames():
    rows = q(f"""select distinct f.id, f.dur/1e6 ms
        from slice s join thread_track tt on s.track_id=tt.id join thread t using(utid)
        join process p using(upid) join ancestor_slice(s.id) f
        where p.name = '{PKG}' and t.name = 'RenderThread'
        and s.name = 'drawLayer [crow-glass-blur] 225.0 x 57.0'
        and f.name like 'DrawFrames%' and f.dur>0 order by ms""")
    ds = [r.ms for r in rows]
    if not ds:
        raise ValueError(
            "No Run/Rest blur layer found. Check the scene and device dimensions."
        )
    return {"frames": len(ds), "p50Ms": pct(ds, 0.5), "p90Ms": pct(ds, 0.9)}


print(
    json.dumps(
        {
            "runningMsLittleBigNormalThenHitch": running_time(),
            "shaderCompiles": shader_compiles(),
            **({"cardRedraw": card_frames()} if sys.argv[3] == "card" else {}),
            "flushCommandsMsPerFrame": per_frame("flush commands"),
            "device": "2201116SG",
            "build": "release",
            "scene": sys.argv[3],
            "session": int(sys.argv[4]),
            "run": int(sys.argv[5]),
            "cpufreqCooling": int(sys.argv[6]),
            "batteryTenthsC": int(sys.argv[7]),
            "hitches25Ms": sum(d >= 25 for d in frames),
            "prepareTreeMsPerFrame": per_frame("%prepareTree%"),
            "glassLayersCountMsPerFrame": {
                r.name: [round(r.draws / n, 3), round(r.ms / n, 3)] for r in layers
            },
            "variant": sys.argv[2],
            "frames": n,
            "drawFramesP50Ms": pct(frames, 0.5),
            "drawFramesP90Ms": pct(frames, 0.9),
            "drawFramesP99Ms": pct(frames, 0.99),
            "renderLayersMsPerFrame": per_frame("renderLayersImpl"),
            "flushLayersMsPerFrame": per_frame("flush layers"),
            "opsTasksPerFrame": round(ops / n, 1),
            "doFrameP50Ms": pct(doframe, 0.5),
            "doFrameP90Ms": pct(doframe, 0.9),
            "syncAndDrawFrameMsPerFrame": per_frame("syncAndDrawFrame", main=True),
        }
    )
)
