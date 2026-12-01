"""One isolated debug playback per invocation. The caller owns device reservation and module provisioning."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET

PKG = "research.vsr.cadence"
def main():
    p=argparse.ArgumentParser(description=__doc__)
    for flag in ("serial","expect-model","apk","mode","out"):
        p.add_argument("--"+flag,required=True)
    p.add_argument("--adb",default="adb")
    p.add_argument("--size",help="screenrecord encoder size; omit for trace-only, e.g. 1616x720")
    p.add_argument("--skip-install",action="store_true",help="check installed APK SHA-256 before reuse")
    a=p.parse_args()
    if a.mode not in ("original","upscale"): p.error("unknown mode")
    out=Path(a.out); out.mkdir(parents=True,exist_ok=False)
    adb=[a.adb,"-s",a.serial]
    def cmd(*args,timeout=15,check=True,data=None):
        c=subprocess.run(adb+list(map(str,args)),input=data,capture_output=True,timeout=timeout)
        if check and c.returncode: raise RuntimeError((c.stdout+c.stderr)[:1400].decode(errors="replace"))
        return c.stdout
    def save(name,data): (out/name).write_text(json.dumps(data,indent=2)+"\n")
    def rd(name,seconds):
        end=time.monotonic()+seconds
        while time.monotonic()<end:
            try:
                b=cmd("exec-out","run-as",PKG,"cat","files/"+name,timeout=5,check=False)
                if b and b[:1] in (b"{",b"\x89"):return b
            except subprocess.TimeoutExpired:pass
            time.sleep(.3)
        raise TimeoutError("Recover same runId file: "+name)
    model=cmd("shell","getprop","ro.product.model").decode().strip()
    if model!=a.expect_model:raise SystemExit("Unexpected model "+model)
    sha=hashlib.sha256(Path(a.apk).read_bytes()).hexdigest()
    if not a.skip_install:
        assert b"Success" in cmd("install","-r","-t",a.apk,timeout=75)
    installed=cmd("shell","pm","path",PKG).decode().strip()
    if not installed.startswith("package:") or "\n" in installed:raise RuntimeError("expected isolated single APK")
    assert cmd("shell","sha256sum",installed[8:]).decode().split()[0]==sha
    rid=uuid.uuid4().hex
    remote="/data/local/tmp/vsr-"+rid
    trace_path="/data/misc/perfetto-traces/vsr-"+rid+".pftrace"
    h={"runId":rid,"model":model,"requested":a.mode,"apkSha256":sha,"screenrecordSize":a.size,"traceDurationMs":39000}
    save("host.json",h)
    cmd("shell","am","force-stop",PKG)
    outstart=cmd("shell","am","start","-n",PKG+"/.CadenceProbe","--es","runId",rid,"--es","mode",a.mode)
    if b"Error" in outstart:raise RuntimeError(outstart)
    ready=json.loads(rd(rid+".ready.json",35));assert ready["runId"]==rid
    save("ready.json",ready)
    # A fresh Android image may cover the barcode with SystemUI's first fullscreen tip.
    # Only dismiss this exact non-binding tip on the explicitly selected research device.
    ui_path=remote+".xml"
    def tip():
        cmd("shell","uiautomator","dump",ui_path,timeout=8)
        tree=ET.fromstring(cmd("exec-out","cat",ui_path))
        ids={n.get("resource-id"):n for n in tree.iter("node") if n.get("package")=="com.android.systemui"}
        if "com.android.systemui:id/immersive_cling_title" not in ids:return None
        b=ids.get("com.android.systemui:id/ok")
        if b is None or not b.get("bounds"):raise RuntimeError("Unexpected fullscreen tip; inspect research device")
        m=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",b.get("bounds"))
        if not m:raise RuntimeError("Unknown bounds")
        x1,y1,x2,y2=map(int,m.groups());return str((x1+x2)//2),str((y1+y2)//2)
    time.sleep(.65)
    button=tip()
    if button:
        cmd("shell","input","tap",*button);time.sleep(.35)
        if tip():raise RuntimeError("Tip still visible")
    h["dismissedFullscreenTip"]=bool(button);save("host.json",h)
    cfg="""buffers { size_kb: 24576 fill_policy: RING_BUFFER }
data_sources { config { name: "android.surfaceflinger.frametimeline" } }
data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
duration_ms: 39000
"""
    (out/"trace.pbtxt").write_text(cfg)
    trace_start=time.monotonic()
    perf=cmd("shell","perfetto","--background-wait","--txt","-c","-","-o",trace_path,data=cfg.encode(),timeout=10)
    (out/"perfetto-launch.txt").write_bytes(perf)
    recorder=None
    try:
        with (out/"screenrecord.log").open("wb") as log:
            if a.size:
                recorder=subprocess.Popen(adb+["shell","screenrecord","--verbose","--size",a.size,"--bit-rate","8M","--time-limit","37",remote+".mp4"],stdout=log,stderr=log)
                time.sleep(.8)
                if recorder.poll() is not None:raise RuntimeError("recorder exited before go; see screenrecord.log")
            cmd("shell","run-as",PKG,"touch","files/"+rid+".go")
            row=json.loads(rd(rid+".json",65));assert row["runId"]==rid
            save("terminal.json",row)
            if row.get("finalBitmap",{}).get("saved"):
                png=rd(rid+".png",15);assert png.startswith(b"\x89PNG") and png.endswith(bytes.fromhex("49454e44ae426082"));(out/"terminal.png").write_bytes(png)
            if recorder is not None:
                if recorder.wait(timeout=45)!=0:raise RuntimeError("screenrecord exit: see screenrecord.log")
                cmd("pull",remote+".mp4",out/"screen.mp4",timeout=90)
            time.sleep(max(0,trace_start+40-time.monotonic()))
            cmd("pull",trace_path,out/"display.pftrace",timeout=45)
            assert (out/"display.pftrace").stat().st_size>128
            h.update(actualRoute=row.get("actualRoute"),counters=row.get("counters"),errors=row.get("errors"),
                     files={f.name:{"bytes":f.stat().st_size,"sha256":hashlib.sha256(f.read_bytes()).hexdigest()} for f in sorted(out.iterdir()) if f.is_file() and f.name!="host.json"})
            save("host.json",h);print(rid,h["actualRoute"],h["counters"],h["errors"],flush=True)
    finally:
        if recorder and recorder.poll() is None:
            # Remote process has its own 37s deadline, only wait on our exact handle.
            try: recorder.wait(timeout=40)
            except subprocess.TimeoutExpired: recorder.terminate()

if __name__=="__main__":main()
