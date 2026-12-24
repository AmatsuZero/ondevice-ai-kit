#!/usr/bin/env python3
"""Probe Google SR availability on an Android device; this does not confirm SR."""
import argparse
import json
import subprocess
import sys
import time
import uuid
from pathlib import Path

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from tools.probes.android_realtime_sr_device import (
    CMP_GOOGLE_APP_ID, CMP_GOOGLE_TEST_APP_ID, build_cmp_apks, find_aapt,
    playback_instrumentation_args, sha_file, single_apk, validate_cmp_apks,
)

PACKAGE = CMP_GOOGLE_APP_ID
TEST_PACKAGE = CMP_GOOGLE_TEST_APP_ID
PROBE_OK = {"MISSING_SERVICES", "MODULE_NOT_READY", "UNSUPPORTED", "UNVERIFIED"}

def run(args, timeout=15):
    p = subprocess.run(args, text=True, capture_output=True, timeout=timeout)
    return p.returncode, (p.stdout + p.stderr).strip()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", required=True, type=Path, help="New JSON output file")
    parser.add_argument("--project", type=Path, default=Path.cwd())
    parser.add_argument("--build", action="store_true", help="Assemble the opt-in CMP Google SR debug and test APKs")
    parser.add_argument("--apk", type=Path, help="Use this APK instead of the project debug APK")
    parser.add_argument("--test-apk", type=Path, help="Use this AndroidTest APK instead of the project androidTest APK")
    args = parser.parse_args()
    if args.build and (args.apk is not None or args.test_apk is not None):
        parser.error("--build cannot be combined with --apk or --test-apk")
    if args.out.exists():
        parser.error("--out must be a new file")
    record = {"serial": args.serial, "status": "ERROR"}
    exit_code = 1
    try:
        project = args.project.resolve()
        if args.build:
            build_cmp_apks(project, google=True)
        if args.apk is not None:
            apk = args.apk if args.apk.is_absolute() else project / args.apk
            apk = apk.resolve()
        else:
            apk = single_apk(project / "demo/androidApp/build/outputs/apk/debug", "debug")
        if args.test_apk is not None:
            test_apk = args.test_apk if args.test_apk.is_absolute() else project / args.test_apk
            test_apk = test_apk.resolve()
        else:
            test_apk = single_apk(project / "demo/androidApp/build/outputs/apk/androidTest/debug", "androidTest/debug")
        if not apk.is_file():
            raise RuntimeError("APK not found: " + str(apk))
        if not test_apk.is_file():
            raise RuntimeError("AndroidTest APK not found: " + str(test_apk))
        aapt = find_aapt()
        apk_identity = validate_cmp_apks(aapt, apk, test_apk, google=True)
        record["apkSha256"] = sha_file(apk)
        record["testApkSha256"] = sha_file(test_apk)
        record["apkIdentity"] = apk_identity
        adb = ["adb", "-s", args.serial]
        rc, output = run(adb + ["get-state"])
        if rc or output != "device":
            raise RuntimeError("Device is not available: " + output)
        rc, output = run(adb + ["shell", "getprop", "ro.build.version.sdk"])
        if rc:
            raise RuntimeError("Unable to read Android API level: " + output)
        record["apiLevel"] = output
        for install_apk in (apk, test_apk):
            rc, output = run(adb + ["install", "-r", "-t", str(install_apk)], timeout=120)
            if rc or "Success" not in output.splitlines():
                raise RuntimeError("APK install failed: " + output)
        run_id = uuid.uuid4().hex
        record["runId"] = run_id
        rc, output = run(adb + ["shell", "run-as", PACKAGE, "mkdir", "-p", "files/sr-google"])
        if rc:
            raise RuntimeError("Unable to prepare probe result directory: " + output)
        instrument_args = list(playback_instrumentation_args(TEST_PACKAGE, run_id, "google"))
        instrument_args[-1:-1] = ["-e", "enableGoogleSr", "true"]
        rc, output = run(adb + ["shell"] + instrument_args)
        if rc or "Error" in output:
            raise RuntimeError("Unable to launch PlaybackSessionInstrumentation: " + output)
        deadline = time.monotonic() + 25
        result_path = "files/sr-google/" + run_id + ".json"
        while time.monotonic() < deadline:
            rc, output = run(adb + ["exec-out", "run-as", PACKAGE, "cat", result_path], timeout=5)
            if rc == 0:
                try:
                    candidate = json.loads(output)
                except json.JSONDecodeError:
                    candidate = None
                if (isinstance(candidate, dict) and candidate.get("runId") == run_id
                        and candidate.get("width") == 1920 and candidate.get("height") == 1080
                        and isinstance(candidate.get("state"), str) and candidate["state"]):
                    record["snapshot"] = candidate
                    record["status"] = candidate["state"]
                    record["apiLevel"] = candidate.get("sdkInt", record["apiLevel"])
                    record["gmsVersion"] = candidate.get("gmsVersion")
                    exit_code = 0 if candidate["state"] in PROBE_OK else 1
                    break
            time.sleep(0.5)
        else:
            record["status"] = "TIMEOUT"
            record["error"] = "No matching 1920x1080 probe result within 25 seconds"
    except Exception as error:
        record["error"] = str(error)
    try:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        with args.out.open("x", encoding="utf-8") as output:
            json.dump(record, output, indent=2)
            output.write("\n")
    except Exception as error:
        print("ERROR: cannot write new output JSON: " + str(error), file=sys.stderr)
        return 1
    print(record["status"])
    return exit_code

if __name__ == "__main__":
    raise SystemExit(main())
