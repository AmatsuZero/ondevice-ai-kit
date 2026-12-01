"""Decode a whole numbered MP4, keeping invalid frames and recorder timestamps. No display timing inference."""
import argparse
import csv
import json
import subprocess
from collections import Counter
from pathlib import Path

def bits_to_id(levels):
    lo,hi=levels[:2]; span=hi-lo
    if span<60:return None,"no_contrast"
    middle=(lo+hi)/2
    if any(abs(v-middle)<.10*span for v in levels):return None,"ambiguous_level"
    bits=[v>=middle for v in levels]
    if bits[:6]!=[0,1,1,1,0,1] or bits[-1]:return None,"guard_or_sync"
    if any(a==b for a,b in zip(bits[6:16],bits[16:26])):return None,"complement"
    n=sum(int(b)<<(9-i) for i,b in enumerate(bits[6:16]))
    return (n,"valid") if n<900 else (None,"out_of_range")

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("mp4",type=Path);p.add_argument("--out",type=Path,required=True)
    p.add_argument("--terminal",type=Path,help="If the file is a screen recording, terminal.json supplies screen/view geometry; if omitted, video must be 16:9.")
    args=p.parse_args()
    def ff(*cmd):return subprocess.check_output(cmd,timeout=120)
    info=json.loads(ff("ffprobe","-v","error","-select_streams","v:0","-show_frames","-show_streams","-show_entries","stream=width,height:stream_side_data=rotation:frame=best_effort_timestamp_time","-of","json",args.mp4))
    stream,=info["streams"];w,h=stream["width"],stream["height"]
    if any(int(s.get("rotation",0))%360 for s in stream.get("side_data_list",[])):raise SystemExit("Rotation not calibrated; inspect display mapping.")
    if args.terminal:
        g=json.loads(args.terminal.read_text())["geometry"];rw,rh=g["rootWidth"],g["rootHeight"]
        if abs((w/h)/(rw/rh)-1)>.015:raise SystemExit("Recorder/display aspect mismatch; do not guess crop.")
        x=round(g["viewX"]*w/rw);y=round(g["viewY"]*h/rh);vw=round(g["viewWidth"]*w/rw);vh=round(g["viewHeight"]*h/rh)
    else:x=y=0;vw=w;vh=h
    if abs((vw/vh)/(16/9)-1)>.012 or x<0 or y<0 or x+vw>w+1 or y+vh>h+1:raise SystemExit("View geometry outside calibrated domain.")
    # Sample the horizontal cell centers, from a thin central strip vertically.
    # A nearest neighbor output pixel at each cell center avoids compressor/scale edge ringing.
    x0=round(x+16*vw/960);y0=round(y+22*vh/540)
    sw=round(540*vw/960);sh=max(2,round(12*vh/540))
    filters=f"crop={sw}:{sh}:{x0}:{y0}:exact=1,scale=27:1:flags=neighbor,format=gray"
    raw=ff("ffmpeg","-v","error","-i",args.mp4,"-map","0:v:0","-vf",filters,"-fps_mode","passthrough","-enc_time_base","demux","-f","rawvideo","-pix_fmt","gray","-")
    times=[float(row["best_effort_timestamp_time"]) for row in info["frames"]]
    if len(raw)!=len(times)*27:raise RuntimeError("decoded frame/PTS count mismatch")
    args.out.mkdir(parents=True,exist_ok=True)
    rows=[]
    for k,pts in enumerate(times):
        levels=raw[k*27:(k+1)*27];n,reason=bits_to_id(levels)
        rows.append((k,pts,n,reason,min(levels),max(levels)))
    with (args.out/"recorded-ids.csv").open("w") as f:
        wr=csv.writer(f);wr.writerow(("recordIndex","recordPtsSeconds","sourceId","result","minLuma","maxLuma"));wr.writerows(rows)
    valid=[(ts,n) for _,ts,n,reason,*_ in rows if reason=="valid"]
    seen={n for _,n in valid};counts=Counter(r[3] for r in rows)
    gaps=sorted(set(range(900))-seen);regressions=sum(b[1]<a[1] for a,b in zip(valid,valid[1:]))
    out={"source":args.mp4.name,"encodedDims":[w,h],"viewRect":[x,y,vw,vh],"nRecorded":len(rows),"classification":counts,
         "uniqueSourceIds":len(seen),"missingSourceIds":gaps,"regressions":regressions,
         "firstValid":valid[0] if valid else None,"lastValid":valid[-1] if valid else None,
         "validIdsExactly0to899InOrder":[n for _,n in valid]==list(range(900)),
         "scope":"IDs visible in this decoded file only. Missing IDs in screenrecord do not prove physical drops. Recorder PTS is not the app monotonic clock."}
    (args.out/"recorded-ids.json").write_text(json.dumps(out,indent=2)+"\n")
    print({k:out[k] for k in ("nRecorded","classification","uniqueSourceIds","regressions","firstValid","lastValid")})

if __name__=="__main__":main()
