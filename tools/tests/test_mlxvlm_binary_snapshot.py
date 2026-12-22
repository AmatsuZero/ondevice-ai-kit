import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.prepare_mlxvlm_binary_snapshot import snapshot


ROOT = Path(__file__).resolve().parents[2]


class MLXVLMBinarySnapshotTests(unittest.TestCase):
    def make_repo(self, directory: Path) -> tuple[Path, str]:
        repo = directory / "repo"
        repo.mkdir()
        subprocess.run(["git", "init", "-q", str(repo)], check=True)
        sources = {
            "native/apple/Package.swift": b"committed base manifest\n",
            "native/apple/Sources/Base.swift": b"committed base source\n",
            "native/apple-mlx/Package.swift": b"committed enhanced manifest\n",
            "native/apple-mlx/Sources/Enhanced.swift": b"committed enhanced source\n",
            "native/apple-mlx/Package.resolved": (ROOT / "native/apple-mlx/Package.resolved").read_bytes(),
        }
        for name, data in sources.items():
            path = repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        subprocess.run(["git", "-C", str(repo), "add", "native/apple", "native/apple-mlx"], check=True)
        subprocess.run([
            "git", "-C", str(repo), "-c", "user.name=Snapshot Test",
            "-c", "user.email=snapshot@example.invalid", "commit", "-qm", "fixture"
        ], check=True)
        commit = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
        return repo, commit

    def test_snapshot_uses_committed_bytes_and_excludes_untracked_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo, commit = self.make_repo(root)
            tracked = repo / "native/apple-mlx/Sources/Enhanced.swift"
            tracked.write_bytes(b"dirty enhanced source\n")
            untracked = repo / "native/apple-mlx/Sources/Untracked.swift"
            untracked.write_bytes(b"must not ship\n")
            output = root / "snapshot"
            self.assertEqual(snapshot(repo, commit, output), output)
            self.assertEqual((output / "packages/apple-mlx/Sources/Enhanced.swift").read_bytes(),
                             b"committed enhanced source\n")
            self.assertFalse((output / "packages/apple-mlx/Sources/Untracked.swift").exists())
            self.assertEqual(tracked.read_bytes(), b"dirty enhanced source\n")
            self.assertEqual(untracked.read_bytes(), b"must not ship\n")
            inventory = json.loads((output / "source-inventory.json").read_text())
            self.assertEqual(inventory["sourceCommit"], commit)
            self.assertIsNone(inventory["diagnosticPatchManifest"])
            self.assertEqual(inventory["lockSHA256"], hashlib.sha256(
                (output / "packages/apple-mlx/Package.resolved").read_bytes()
            ).hexdigest())
            self.assertEqual(len(inventory["files"]), 5)
            for entry in inventory["files"]:
                self.assertEqual(entry["sha256"], hashlib.sha256(
                    (output / entry["path"]).read_bytes()
                ).hexdigest())

    def test_lock_mismatch_is_rejected_before_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo, _ = self.make_repo(root)
            (repo / "native/apple-mlx/Package.resolved").write_bytes(b"wrong lock\n")
            subprocess.run(["git", "-C", str(repo), "add", "native/apple-mlx/Package.resolved"], check=True)
            subprocess.run([
                "git", "-C", str(repo), "-c", "user.name=Snapshot Test",
                "-c", "user.email=snapshot@example.invalid", "commit", "-qm", "wrong lock"
            ], check=True)
            commit = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
            output = root / "snapshot"
            with self.assertRaisesRegex(ValueError, "lock SHA-256"):
                snapshot(repo, commit, output)
            self.assertFalse(output.exists())

    def test_project_license_uses_committed_bytes_and_is_inventoried(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo, _ = self.make_repo(root)
            license_path = repo / "LICENSE"
            license_path.write_bytes(b"committed internal license\n")
            subprocess.run(["git", "-C", str(repo), "add", "LICENSE"], check=True)
            subprocess.run(["git", "-C", str(repo), "-c", "user.name=Snapshot Test",
                            "-c", "user.email=snapshot@example.invalid", "commit", "-qm", "license"], check=True)
            commit = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
            license_path.write_bytes(b"later uncommitted license\n")
            output = snapshot(repo, commit, root / "snapshot")
            self.assertTrue((output / "packages/LICENSE").is_file(), "committed project license must travel with snapshot")
            self.assertEqual((output / "packages/LICENSE").read_bytes(), b"committed internal license\n")
            inventory = json.loads((output / "source-inventory.json").read_text())
            entry = next(e for e in inventory["files"] if e["path"] == "packages/LICENSE")
            self.assertEqual(entry["sha256"], hashlib.sha256(b"committed internal license\n").hexdigest())
            self.assertEqual(license_path.read_bytes(), b"later uncommitted license\n")

    def test_existing_output_is_preserved(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            repo, commit = self.make_repo(root)
            output = root / "snapshot"
            output.mkdir()
            sentinel = output / "sentinel"
            sentinel.write_text("keep")
            with self.assertRaisesRegex(ValueError, "output"):
                snapshot(repo, commit, output)
            self.assertEqual(sentinel.read_text(), "keep")


if __name__ == "__main__":
    unittest.main()
