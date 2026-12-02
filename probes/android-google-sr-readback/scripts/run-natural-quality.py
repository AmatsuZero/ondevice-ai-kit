"""Collect a bounded A/B/A or fallback observation, never acquire or return a device."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
P = argparse.ArgumentParser(description=__doc__)
P.add_argument("--adb", default="adb")
P.add_argument("--serial", required=True)
P.add_argument("--expect-model", required=True)
P.add_argument("--out", required=True, type=Path)
P.add_argument("--provision-module", action="store_true")
P.add_argument("--session-timing", action="store_true",
               help="install the separately pinned beta09 APK with session creation timestamps")
P.add_argument("--modes", default="original,upscale,original")
P.add_argument("--clip", required=True, choices=["face", "motion", "detail"])
P.add_argument("--target-ms", required=True, type=int, choices=[1000, 2000])


class ReadbackInconclusive(RuntimeError):
    """The device run may be complete, but its host-side file readback is unproven."""


def read_remote_file(adb, pkg, name, seconds):
    """Read one app-private file through a device-side staging copy and adb pull.

    Large binary files must not travel through ``adb exec-out`` on a cloud device:
    that path can spend the whole observation window in a slow stdout stream while
    small JSON files still succeed.  The shell only performs the app-private copy;
    the binary transfer uses adb's sync/pull protocol and is size-checked.
    """
    if Path(name).name != name or name in ("", ".", ".."):
        raise ValueError("file name must be a single relative path component")
    if "/" in pkg or not pkg:
        raise ValueError("invalid package name")
    deadline = time.monotonic() + seconds
    remote = "/data/local/tmp/vsr-readback-" + uuid.uuid4().hex + ".bin"
    fd, local = tempfile.mkstemp(prefix="vsr-readback-")
    os.close(fd)

    def remaining(default):
        return max(0.01, min(default, deadline - time.monotonic()))

    def run(*args, timeout):
        return subprocess.run(
            list(adb) + list(args), capture_output=True, timeout=timeout
        )

    try:
        source = shlex.quote("files/" + name)
        target = shlex.quote(remote)
        while True:
            if time.monotonic() >= deadline:
                raise ReadbackInconclusive(
                    f"INCONCLUSIVE: timed out waiting for {name} to become available"
                )
            copy = run(
                "shell",
                "sh",
                "-c",
                shlex.quote(f"run-as {shlex.quote(pkg)} cat {source} > {target}"),
                timeout=remaining(10),
            )
            if copy.returncode == 0:
                break
            detail_bytes = (copy.stderr or copy.stdout)[:300]
            detail = detail_bytes.decode(errors="replace")
            if b"No such file or directory" not in detail_bytes:
                raise ReadbackInconclusive(
                    f"INCONCLUSIVE: device-side readback staging failed for {name}: {detail}"
                )
            time.sleep(min(0.25, max(0, deadline - time.monotonic())))

        size_probe = run(
            "shell",
            "sh",
            "-c",
            shlex.quote(f"stat -c %s {target}"),
            timeout=remaining(5),
        )
        if size_probe.returncode:
            detail = (size_probe.stderr or size_probe.stdout)[:300].decode(errors="replace")
            raise ReadbackInconclusive(
                f"INCONCLUSIVE: staged readback size unavailable for {name}: {detail}"
            )
        raw_size = size_probe.stdout.strip()
        if not raw_size.isdigit():
            raise ReadbackInconclusive(
                f"INCONCLUSIVE: malformed staged readback size for {name}: {raw_size!r}"
            )
        expected = int(raw_size)

        pulled = run("pull", remote, local, timeout=remaining(max(10, seconds)))
        if pulled.returncode:
            detail = (pulled.stderr or pulled.stdout)[:300].decode(errors="replace")
            raise ReadbackInconclusive(
                f"INCONCLUSIVE: adb pull failed for {name}: {detail}"
            )
        if not Path(local).is_file():
            raise ReadbackInconclusive(
                f"INCONCLUSIVE: adb pull produced no local file for {name}"
            )
        actual = Path(local).stat().st_size
        if actual != expected:
            raise ReadbackInconclusive(
                f"INCONCLUSIVE: partial readback for {name}: {actual} of {expected} bytes"
            )
        return Path(local).read_bytes()
    except subprocess.TimeoutExpired as exc:
        raise ReadbackInconclusive(
            f"INCONCLUSIVE: timed out reading {name} before the bounded readback window ended"
        ) from exc
    finally:
        try:
            subprocess.run(
                list(adb) + ["shell", "rm", "-f", remote],
                capture_output=True,
                timeout=2,
            )
        except (OSError, subprocess.SubprocessError):
            pass
        try:
            os.unlink(local)
        except FileNotFoundError:
            pass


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
        return read_remote_file(adb, pkg, name, seconds)
    def install(apk, receipt, key):
        h = hashlib.sha256(apk.read_bytes()).hexdigest()
        if h != json.loads(receipt.read_text())[key]:
            raise ValueError(f"APK SHA-256 does not match {receipt.name}: {apk.name}")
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
    apk, receipt = (("quality-beta09-session-timing-debug.apk", "session-timing-build.json")
                    if args.session_timing else ("quality-beta09-debug.apk", "build-receipt.json"))
    summary["surfaceApkSha256"]=install(folder/apk,folder/receipt,"apkSha256")
    for mode in modes:
        rid=uuid.uuid4().hex
        rec={"runId":rid,"requestedMode":mode,"clip":args.clip,"targetMs":args.target_ms};summary["runs"].append(rec);write(args.out/"host.json",summary)
        start(pkg,"SurfaceProbe",rid,"--es","mode",mode,"--es","clip",args.clip,"--ei","targetMs",str(args.target_ms))
        row=json.loads(readfile(pkg,rid+".json",65))
        assert row["runId"]==rid and row["request"]["requested_mode"]==mode and row["request"]["clip"]==args.clip and row["request"]["target_pts_us"]==args.target_ms*1000
        write(args.out/(rid+".json"),row)
        if args.session_timing and "session_creation_observation" not in row:
            raise RuntimeError("session timing receipt missing; cannot interpret this run")
        assert row["last_submitted_pts_us"]==args.target_ms*1000
        if not row["bitmap_sampling"]["is_null"]:
            try:
                b=readfile(pkg,rid+".png",25)
            except ReadbackInconclusive as exc:
                rec["pngReadbackStatus"]="INCONCLUSIVE"
                rec["pngReadbackError"]=str(exc)
                write(args.out/(rid+".readback.json"), {
                    "runId": rid,
                    "file": rid+".png",
                    "status": "INCONCLUSIVE",
                    "error": str(exc),
                })
                write(args.out/"host.json",summary)
                raise
            assert b.startswith(b"\x89PNG\r\n\x1a\n") and b.endswith(bytes.fromhex("49454e44ae426082"))
            (args.out/(rid+".png")).write_bytes(b)
            rec["pngSha256"]=hashlib.sha256(b).hexdigest()
            rec["pngReadbackStatus"]="VERIFIED"
        rec.update(actualRoute=row["actual_route"],submitted=len(row["source_pts_us"]),targetUs=row["last_submitted_pts_us"],beforeNs=row["bitmap_sampling"].get("direct_timestamp_before_ns",row["bitmap_sampling"]["timestamp_before_ns"]),afterNs=row["bitmap_sampling"].get("direct_timestamp_after_ns",row["bitmap_sampling"]["timestamp_after_ns"]),errors=row["stage_errors"],callbacks=len(row["callback_timestamps"]))
        print(mode,rec,flush=True);write(args.out/"host.json",summary)


if __name__ == "__main__": main()
