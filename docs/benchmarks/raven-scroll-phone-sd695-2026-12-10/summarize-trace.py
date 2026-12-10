"""summarize-trace.py <trace.pftrace> <variant> : one JSON line of Raven's per-frame RenderThread and UI numbers.

Needs the `perfetto` Python package (pip install perfetto)."""
import json, sys
from perfetto.trace_processor import TraceProcessor

tp = TraceProcessor(trace=sys.argv[1])
PKG = 'build.crow.raven'

def q(s):
    return list(tp.query(s))

def durs(name_like, main=False):
    thread = "t.tid = p.pid" if main else "t.name = 'RenderThread'"
    rows = q(f"""select s.dur/1e6 d from slice s join thread_track tt on s.track_id=tt.id join thread t using(utid)
        join process p using(upid) where p.name like '{PKG}%' and {thread} and s.name like '{name_like}' order by d""")
    return [r.d for r in rows]

def pct(ds, p):
    return round(ds[min(len(ds) - 1, int(len(ds) * p))], 2)

frames = durs('DrawFrames%')
n = len(frames)
def per_frame(name_like, main=False):
    return round(sum(durs(name_like, main)) / n, 2)
ops = len(durs('%OpsTask::onExecute%'))
doframe = durs('Choreographer#doFrame%', main=True)
print(json.dumps({
    "variant": sys.argv[2], "frames": n,
    "drawFramesP50Ms": pct(frames, .5), "drawFramesP90Ms": pct(frames, .9), "drawFramesP99Ms": pct(frames, .99),
    "renderLayersMsPerFrame": per_frame('renderLayersImpl'), "flushLayersMsPerFrame": per_frame('flush layers'),
    "opsTasksPerFrame": round(ops / n, 1),
    "doFrameP50Ms": pct(doframe, .5), "doFrameP90Ms": pct(doframe, .9),
    "syncAndDrawFrameMsPerFrame": per_frame('syncAndDrawFrame', main=True),
}))
