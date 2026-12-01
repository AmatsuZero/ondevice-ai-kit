import importlib.util
import os
from pathlib import Path
import stat
import tempfile
import textwrap
import unittest


SCRIPT = Path(__file__).with_name("run-natural-quality.py")
spec = importlib.util.spec_from_file_location("run_natural_quality", SCRIPT)
module = importlib.util.module_from_spec(spec)
assert spec.loader is not None
spec.loader.exec_module(module)


FAKE_ADB = r'''#!/usr/bin/env python3
import os
from pathlib import Path
import re
import shutil
import sys
import time

root = Path(os.environ["FAKE_ADB_ROOT"])
fixture = Path(os.environ["FAKE_ADB_FIXTURE"])
log = root / "calls.log"
args = sys.argv[1:]
log.open("a").write(" ".join(args) + "\n")
if args[:2] != ["-s", "test-serial"]:
    raise SystemExit("unexpected serial")
args = args[2:]
if args[:2] == ["shell", "sh"] and args[2] == "-c":
    command = args[3].strip("'")
    match = re.search(r"cat files/[^ ]+ > '?([^' ]+)'?$", command)
    if match:
        missing = int(os.environ.get("FAKE_ADB_STAGE_MISSING", "0"))
        count_path = root / "stage-count"
        count = int(count_path.read_text()) if count_path.exists() else 0
        if count < missing:
            count_path.write_text(str(count + 1))
            print("cat: No such file or directory", file=sys.stderr)
            raise SystemExit(1)
        remote = match.group(1)
        mapped = root / Path(remote).name
        shutil.copyfile(fixture, mapped)
        raise SystemExit(0)
    match = re.search(r"stat -c %s '?([^' ]+)'?$", command)
    if match:
        mapped = root / Path(match.group(1)).name
        print(mapped.stat().st_size)
        raise SystemExit(0)
    raise SystemExit("unexpected shell script: " + command)
if args and args[0] == "pull":
    remote, local = args[1:3]
    delay = float(os.environ.get("FAKE_ADB_PULL_DELAY", "0"))
    if delay:
        time.sleep(delay)
    source = (root / Path(remote).name).read_bytes()
    if os.environ.get("FAKE_ADB_TRUNCATE_PULL") == "1":
        source = source[:-1]
    Path(local).write_bytes(source)
    print("1 file pulled")
    raise SystemExit(0)
if args[:2] == ["shell", "rm"]:
    remote = args[3]
    (root / Path(remote).name).unlink(missing_ok=True)
    raise SystemExit(0)
raise SystemExit("unexpected adb invocation: " + " ".join(args))
'''


class TestReadback(unittest.TestCase):
    def make_fake_adb(self, root, fixture):
        adb = root / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(adb.stat().st_mode | stat.S_IXUSR)
        env = os.environ.copy()
        env.update(FAKE_ADB_ROOT=str(root), FAKE_ADB_FIXTURE=str(fixture))
        return adb, env

    def test_binary_readback_uses_pull_and_verifies_size(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = root / "fixture.bin"
            payload = b"\x89PNG\r\n\x1a\n" + bytes(range(256)) * 64
            fixture.write_bytes(payload)
            adb, env = self.make_fake_adb(root, fixture)
            old_env = os.environ.copy()
            os.environ.update(env)
            try:
                result = module.read_remote_file(
                    [str(adb), "-s", "test-serial"],
                    "research.vsr.quality",
                    "run.png",
                    2,
                )
            finally:
                os.environ.clear()
                os.environ.update(old_env)
            self.assertEqual(result, payload)
            calls = (root / "calls.log").read_text()
            self.assertNotIn("exec-out", calls)
            self.assertIn(" pull ", " " + calls)
            self.assertFalse(list(root.glob("vsr-readback-*")))

    def test_binary_readback_timeout_is_inconclusive(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = root / "fixture.bin"
            fixture.write_bytes(b"payload")
            adb, env = self.make_fake_adb(root, fixture)
            env["FAKE_ADB_PULL_DELAY"] = "0.5"
            old_env = os.environ.copy()
            os.environ.update(env)
            try:
                with self.assertRaises(module.ReadbackInconclusive) as caught:
                    module.read_remote_file(
                        [str(adb), "-s", "test-serial"],
                        "research.vsr.quality",
                        "run.png",
                        0.05,
                    )
            finally:
                os.environ.clear()
                os.environ.update(old_env)
            self.assertIn("INCONCLUSIVE", str(caught.exception))

    def test_binary_readback_rejects_partial_pull(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = root / "fixture.bin"
            fixture.write_bytes(b"payload")
            adb, env = self.make_fake_adb(root, fixture)
            env["FAKE_ADB_TRUNCATE_PULL"] = "1"
            old_env = os.environ.copy()
            os.environ.update(env)
            try:
                with self.assertRaises(module.ReadbackInconclusive) as caught:
                    module.read_remote_file(
                        [str(adb), "-s", "test-serial"],
                        "research.vsr.quality",
                        "run.png",
                        2,
                    )
            finally:
                os.environ.clear()
                os.environ.update(old_env)
            self.assertIn("partial readback", str(caught.exception))

    def test_binary_readback_waits_for_file_creation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = root / "fixture.bin"
            payload = b"created after the app finishes"
            fixture.write_bytes(payload)
            adb, env = self.make_fake_adb(root, fixture)
            env["FAKE_ADB_STAGE_MISSING"] = "2"
            old_env = os.environ.copy()
            os.environ.update(env)
            try:
                result = module.read_remote_file(
                    [str(adb), "-s", "test-serial"],
                    "research.vsr.quality",
                    "run.json",
                    2,
                )
            finally:
                os.environ.clear()
                os.environ.update(old_env)
            self.assertEqual(result, payload)


if __name__ == "__main__":
    unittest.main()
