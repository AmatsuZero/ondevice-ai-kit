"""Measure activity-window presentation cadence separately from decoded source IDs."""
import argparse
from collections import Counter
import csv
import io
import json
import math
from pathlib import Path
import statistics
import subprocess

p=argparse.ArgumentParser(description=__doc__);p.add_argument("run",type=Path);p.add_argument("--tp",required=True);args=p.parse_args()
d=args.run; row=json.loads((d/"terminal.json").read_text()); stamps=row["timestamps"]
def query(sql):
    cmd=[args.tp,"query","--quiet","--no-agent","--format","csv","--max-rows","0",str(d/"display.pftrace"),sql]
    return list(csv.DictReader(io.StringIO(subprocess.check_output(cmd,text=True,timeout=45))))
def pct(values,q):
    if not values:return None
    return sorted(values)[max(0,math.ceil(q*len(values))-1)]
clocks=query("SELECT ts AS trace_ns,clock_value AS mono_ns FROM clock_snapshot WHERE clock_name='MONOTONIC' ORDER BY ts")
if not clocks:raise SystemExit("No MONOTONIC clock snapshot: do not align clocks.")
offsets=[int(v["trace_ns"])-int(v["mono_ns"]) for v in clocks]
if max(offsets)-min(offsets)>2_000_000:raise SystemExit("MONOTONIC-to-trace offset unstable; inspect suspend")
offset=round(statistics.median(offsets));base=stamps["baseNs"]+offset
q="""SELECT a.id AS aid, a.ts AS app_ts, a.dur AS app_dur, a.layer_name AS layer,
       a.surface_frame_token AS surface_token, a.display_frame_token AS display_token,
       a.present_type AS app_present, a.jank_type AS app_jank, s.present_type AS display_present,
       s.ts + s.dur AS display_present_ns
FROM actual_frame_timeline_slice a
JOIN process app ON a.upid=app.upid AND app.name='research.vsr.cadence'
LEFT JOIN actual_frame_timeline_slice s ON s.display_frame_token=a.display_frame_token
 AND s.layer_name IS NULL AND s.dur>=0 AND s.upid IN (SELECT upid FROM process WHERE name='/system/bin/surfaceflinger')
WHERE (a.layer_name GLOB 'TX - research.vsr.cadence/research.vsr.cadence.CadenceProbe#*'
 OR a.layer_name GLOB 'research.vsr.cadence/research.vsr.cadence.CadenceProbe#*')
ORDER BY a.ts"""
frames=query(q)
if not frames:raise SystemExit("No exact activity layer in trace; inspect layer_name and process before adapting.")
with (d/"frame-timeline-events.csv").open("w") as f:
    w=csv.DictWriter(f,fieldnames=frames[0]);w.writeheader();w.writerows(frames)
is_present={"On-time Present","Late Present","Early Present"}
paired=[f for f in frames if f["app_present"] in is_present and f["display_present"] in is_present and f["display_present_ns"]!="[NULL]"]
if not paired:raise SystemExit("No paired SurfaceFlinger display tokens")
displays=sorted({(int(f["display_present_ns"]),int(f["display_token"])) for f in paired})
steady=[(t,token) for t,token in displays if base+1_000_000_000<=t<base+29_000_000_000]
gaps=[(y[0]-x[0])/1e6 for x,y in zip(steady,steady[1:])]
markers=[k for k in row["releases"] if 1_000_000<=k["ptsUs"]<29_000_000]
lag=[(k["submitNs"]-k["targetNs"])/1e6 for k in markers]
out={"source":"android.surfaceflinger.frametimeline","package":"research.vsr.cadence","observedLayers":sorted({i["layer"] for i in frames}),
     "monotonicToTraceOffsetNs":offset,"clockSnapshots":len(clocks),"offsetSpanNs":max(offsets)-min(offsets),
     "window":"Source base+1.000s inclusive to base+29.000s exclusive. Subtracting 1s on each side of 30s source.",
     "pairedDisplayTokensWholeTrace":len(displays),"layerRecordsWholeTrace":len({f["aid"] for f in frames}),
     "appPresentTypesWholeTrace":Counter(f["app_present"] for f in {f["aid"]:f for f in frames}.values()),
     "sourceReleasesSteady":len(markers),"releaseMinusTargetMsP95":pct(lag,.95),
     "distinctAssociatedDisplayTokensSteady":len(steady),"associatedWindowPresentsPerSecondSteady":len(steady)/28,
     "gapMsMedian":statistics.median(gaps) if gaps else None,"gapMsP95":pct(gaps,.95),"gapMsMax":max(gaps,default=None),
     "scope":"Present time of SurfaceFlinger display tokens associated with the activity window; not source-frame-to-scanout, power, or per-frame enhancement latency. Never classify all missing source IDs as dropped."}
(d/"frame-timeline-summary.json").write_text(json.dumps(out,indent=2)+"\n");print({k:out[k] for k in ("sourceReleasesSteady","distinctAssociatedDisplayTokensSteady","associatedWindowPresentsPerSecondSteady","gapMsP95")})
