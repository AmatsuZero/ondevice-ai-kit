import tempfile
import unittest
from pathlib import Path

from tools.central_artifact_check import validate_staging


def write(path: Path, data: bytes = b"x") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


class CentralArtifactCheckTests(unittest.TestCase):
    def coordinate(self, root: Path, artifact: str = "kmp-core", version: str = "1.0.0") -> Path:
        path = root / "io" / "github" / "example" / artifact / version
        path.mkdir(parents=True, exist_ok=True)
        return path

    def deploy(self, coordinate: Path, artifact: str = "kmp-core", version: str = "1.0.0",
               main: str = ".jar", sign: bool = False) -> None:
        stem = f"{artifact}-{version}"
        files = [
            f"{stem}.pom",
            f"{stem}{main}",
            f"{stem}-sources.jar",
            f"{stem}-javadoc.jar",
        ]
        for name in files:
            write(coordinate / name)
            write(coordinate / f"{name}.md5")
            write(coordinate / f"{name}.sha1")
            if sign:
                write(coordinate / f"{name}.asc")

    def test_complete_coordinate_passes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate)
            failures, coordinates, total = validate_staging(root, require_signature=False)
            self.assertEqual([], failures)
            self.assertEqual(1, coordinates)
            self.assertEqual(12, total)

    def test_missing_javadoc_is_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate)
            (coordinate / "kmp-core-1.0.0-javadoc.jar").unlink()
            failures, _, _ = validate_staging(root, require_signature=False)
            self.assertTrue(any("missing -javadoc.jar" in item for item in failures))

    def test_missing_sources_is_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate)
            (coordinate / "kmp-core-1.0.0-sources.jar").unlink()
            failures, _, _ = validate_staging(root, require_signature=False)
            self.assertTrue(any("missing -sources.jar" in item for item in failures))

    def test_missing_checksum_is_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate)
            (coordinate / "kmp-core-1.0.0.pom.md5").unlink()
            failures, _, _ = validate_staging(root, require_signature=False)
            self.assertTrue(any("missing .md5 checksum" in item for item in failures))

    def test_requiring_signatures_reports_missing_asc(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate)
            failures, _, _ = validate_staging(root, require_signature=True)
            self.assertTrue(any("missing .asc signature" in item for item in failures))

    def test_signed_coordinate_passes_signature_mode(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate, sign=True)
            failures, _, _ = validate_staging(root, require_signature=True)
            self.assertEqual([], failures)

    def test_klib_coordinate_uses_klib_main_artifact(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            artifact = "kmp-core-iosarm64"
            coordinate = self.coordinate(root, artifact=artifact)
            self.deploy(coordinate, artifact=artifact, main=".klib")
            failures, _, _ = validate_staging(root, require_signature=False)
            self.assertEqual([], failures)

    def test_aar_coordinate_without_main_artifact_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            artifact = "sdk-core"
            coordinate = self.coordinate(root, artifact=artifact)
            self.deploy(coordinate, artifact=artifact, main=".aar")
            (coordinate / f"{artifact}-1.0.0.aar").unlink()
            failures, _, _ = validate_staging(root, require_signature=False)
            self.assertTrue(any("no main artifact" in item for item in failures))

    def test_ignored_metadata_files_do_not_require_signatures(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            coordinate = self.coordinate(root)
            self.deploy(coordinate, sign=True)
            for name in ("maven-metadata-local.xml", "_remote.repositories", ".locks"):
                write(coordinate / name)
            failures, coordinates, _ = validate_staging(root, require_signature=True)
            self.assertEqual([], failures)
            self.assertEqual(1, coordinates)

    def test_empty_staging_is_rejected_by_cli(self):
        with tempfile.TemporaryDirectory() as directory:
            failures, coordinates, total = validate_staging(Path(directory), require_signature=False)
            self.assertEqual([], failures)
            self.assertEqual(0, coordinates)
            self.assertEqual(0, total)


if __name__ == "__main__":
    unittest.main()
