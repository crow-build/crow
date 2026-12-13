"""summarize-trace.py <trace.pftrace> <variant> <scene> <session> <run> <cooling> <battery> : one JSON line of Raven's per-frame RenderThread and UI numbers.

Needs the `perfetto` Python package (pip install perfetto)."""
import json, sys
from perfetto.trace_processor import TraceProcessor

tp = TraceProcessor(trace=sys.argv[1])
PKG = 'build.crow.raven.crowperf'

def q(s):
    return list(tp.query(s))

def durs(name_like, main=False):
    thread = "t.tid = p.pid" if main else "t.name = 'RenderThread'"
    rows = q(f"""select s.dur/1e6 d from slice s join thread_track tt on s.track_id=tt.id join thread t using(utid)
        join process p using(upid) where p.name = '{PKG}' and s.dur > 0 and {thread} and s.name like '{name_like}' order by d""")
    return [r.d for r in rows]

def pct(ds, p):
    return round(ds[min(len(ds) - 1, int(len(ds) * p))], 2)

frames = durs('DrawFrames%')
n = len(frames)
def per_frame(name_like, main=False):
    return round(sum(durs(name_like, main)) / n, 2)
ops = len(durs('%OpsTask::onExecute%'))
doframe = durs('Choreographer#doFrame%', main=True)
# Keep original names (including dimensions) to separate the strips and single targets.
layers = q(f"""select s.name name, count(*) draws, sum(s.dur)/1e6 ms
    from slice s join thread_track tt on s.track_id=tt.id join thread t using(utid)
    join process p using(upid) where p.name = '{PKG}' and t.name = 'RenderThread'
    and s.dur > 0 and s.name like '%drawLayer%crow-glass%' group by s.name""")
print(json.dumps({
    "device": "2201116SG", "build": "release", "scene": sys.argv[3],
    "session": int(sys.argv[4]), "run": int(sys.argv[5]),
    "cpufreqCooling": int(sys.argv[6]), "batteryTenthsC": int(sys.argv[7]),
    "hitches25Ms": sum(d >= 25 for d in frames),
    "prepareTreeMsPerFrame": per_frame('%prepareTree%'),
    "glassLayersCountMsPerFrame": {r.name: [round(r.draws/n, 3), round(r.ms/n, 3)] for r in layers},
    "variant": sys.argv[2], "frames": n,
    "drawFramesP50Ms": pct(frames, .5), "drawFramesP90Ms": pct(frames, .9), "drawFramesP99Ms": pct(frames, .99),
    "renderLayersMsPerFrame": per_frame('renderLayersImpl'), "flushLayersMsPerFrame": per_frame('flush layers'),
    "opsTasksPerFrame": round(ops / n, 1),
    "doFrameP50Ms": pct(doframe, .5), "doFrameP90Ms": pct(doframe, .9),
    "syncAndDrawFrameMsPerFrame": per_frame('syncAndDrawFrame', main=True),
}))
