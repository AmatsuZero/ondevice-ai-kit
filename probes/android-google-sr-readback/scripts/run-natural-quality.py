"""Collect a bounded A/B/A or fallback observation, never acquire or return a device."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
P = argparse.ArgumentParser(description=__doc__)
P.add_argument("--adb", default="adb")
P.add_argument("--serial", required=True)
P.add_argument("--expect-model", required=True)
P.add_argument("--out", required=True, type=Path)
P.add_argument("--provision-module", action="store_true")
P.add_argument("--modes", default="original,upscale,original")
P.add_argument("--clip", required=True, choices=["face", "motion", "detail"])
P.add_argument("--target-ms", required=True, type=int, choices=[1000, 2000])


def main():
    args = P.parse_args()
    modes = args.modes.split(",")
    assert all(m in ("original", "upscale") for m in modes)
    adb = [args.adb, "-s", args.serial]
    def run(*rest, timeout=12):
        return subprocess.run(adb + list(map(str,rest)), capture_output=True, timeout=timeout)
    def checked(*rest, timeout=12):
        proc = run(*rest, timeout=timeout)
        if proc.returncode: raise RuntimeError((proc.stdout + proc.stderr).decode(errors="replace"))
        return proc.stdout
    model = checked("shell", "getprop", "ro.product.model").decode().strip()
    if model != args.expect_model: raise SystemExit("Unexpected model: " + model)
    args.out.mkdir(parents=True, exist_ok=False)
    def write(path, obj):
        path.write_text(json.dumps(obj, ensure_ascii=False, indent=2)+"\n")
    def start(pkg, activity, rid, *extras):
        checked("shell", "am", "force-stop", pkg)
        o = checked("shell","am","start","-n",pkg+"/."+activity,"--es","runId",rid,*extras)
        if b"Error" in o or b"Exception" in o: raise RuntimeError(o)
    def readfile(pkg, name, seconds):
        end = time.monotonic()+seconds
        last = ""
        while time.monotonic()<end:
            try:
                proc = run("exec-out","run-as",pkg,"cat","files/"+name,timeout=min(10,max(1,end-time.monotonic())))
                if proc.returncode==0 and proc.stdout and not proc.stdout.startswith((b"cat:",b"run-as:")): return proc.stdout
                last = (proc.stderr or proc.stdout)[:300].decode(errors="replace")
            except subprocess.TimeoutExpired: last="ADB read timed out"
            time.sleep(.5)
        raise RuntimeError(f"Readback timed out for {pkg} {name}; recover same runId. Last: {last}")
    def install(apk, receipt, key):
        h = hashlib.sha256(apk.read_bytes()).hexdigest()
        assert h == json.loads(receipt.read_text())[key]
        assert b"Success" in checked("install","-r","-t",apk,timeout=60)
        return h
    summary = {"model":model,"sdk":checked("shell","getprop","ro.build.version.sdk").decode().strip(),"clip":args.clip,"targetMs":args.target_ms,"runs":[]}
    write(args.out/"host.json",summary)
    if args.provision_module:
        folder=ROOT/"poc/google-module-install"; pkg="research.vsr.probe"
        summary["moduleProbeSha256"]=install(folder/"module-probe-beta09-debug.apk",folder/"build-receipt.json","sha256")
        rid=uuid.uuid4().hex; summary["moduleRunId"]=rid; write(args.out/"host.json",summary)
        start(pkg,"InstallProbe",rid,"--ez","install","true")
        term=json.loads(readfile(pkg,rid+".terminal.json",140));write(args.out/"module-terminal.json",term)
        (args.out/"module-events.jsonl").write_bytes(readfile(pkg,rid+".jsonl",16))
        assert term["runId"]==rid and term["state"]=="MODULE_READY",term
    folder=ROOT/"poc/quality-app";pkg="research.vsr.quality"
    summary["surfaceApkSha256"]=install(folder/"quality-beta09-debug.apk",folder/"build-receipt.json","apkSha256")
    for mode in modes:
        rid=uuid.uuid4().hex
        rec={"runId":rid,"requestedMode":mode,"clip":args.clip,"targetMs":args.target_ms};summary["runs"].append(rec);write(args.out/"host.json",summary)
        start(pkg,"SurfaceProbe",rid,"--es","mode",mode,"--es","clip",args.clip,"--ei","targetMs",str(args.target_ms))
        row=json.loads(readfile(pkg,rid+".json",65))
        assert row["runId"]==rid and row["request"]["requested_mode"]==mode and row["request"]["clip"]==args.clip and row["request"]["target_pts_us"]==args.target_ms*1000 and row["last_submitted_pts_us"]==args.target_ms*1000
        write(args.out/(rid+".json"),row)
        if not row["bitmap_sampling"]["is_null"]:
            b=readfile(pkg,rid+".png",25)
            assert b.startswith(b"\x89PNG\r\n\x1a\n") and b.endswith(bytes.fromhex("49454e44ae426082"))
            (args.out/(rid+".png")).write_bytes(b)
            rec["pngSha256"]=hashlib.sha256(b).hexdigest()
        rec.update(actualRoute=row["actual_route"],submitted=len(row["source_pts_us"]),targetUs=row["last_submitted_pts_us"],beforeNs=row["bitmap_sampling"].get("direct_timestamp_before_ns",row["bitmap_sampling"]["timestamp_before_ns"]),afterNs=row["bitmap_sampling"].get("direct_timestamp_after_ns",row["bitmap_sampling"]["timestamp_after_ns"]),errors=row["stage_errors"],callbacks=len(row["callback_timestamps"]))
        print(mode,rec,flush=True);write(args.out/"host.json",summary)


if __name__ == "__main__": main()
