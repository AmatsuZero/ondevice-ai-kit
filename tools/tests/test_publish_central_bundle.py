import base64
import importlib.util
import io
import json
import tempfile
import unittest
import urllib.error
import zipfile
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[2] / "scripts" / "publish-central-bundle.py"
spec = importlib.util.spec_from_file_location("publish_central_bundle", SCRIPT)
bundle_publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bundle_publisher)

POM_TEMPLATE = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>{group}</groupId>
  <artifactId>{artifact}</artifactId>
  <version>{version}</version>
  <name>Test</name>
  <description>Test</description>
  <url>https://github.com/AmatsuZero/ondevice-ai-kit</url>
  <licenses><license><name>The Apache License, Version 2.0</name><url>https://www.apache.org/licenses/LICENSE-2.0.txt</url></license></licenses>
  <developers><developer><name>Test</name></developer></developers>
  <scm>
    <connection>scm:git:git://github.com/AmatsuZero/ondevice-ai-kit.git</connection>
    <developerConnection>scm:git:ssh://git@github.com/AmatsuZero/ondevice-ai-kit.git</developerConnection>
    <url>https://github.com/AmatsuZero/ondevice-ai-kit</url>
  </scm>
</project>
"""

DEPLOYMENT_ID = "28570f16-da32-4c14-bd2e-c1acc0782365"


def write(path: Path, data: bytes = b"x") -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


class FakeResponse(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


def http_error(code: int, body: bytes) -> urllib.error.HTTPError:
    return urllib.error.HTTPError("https://central.sonatype.com", code, "error", {}, io.BytesIO(body))


class PublishCentralBundleTests(unittest.TestCase):
    def make_staging(self, root: Path, version: str = "1.0.0", group: str = "io.github.amatsuzero") -> Path:
        staging = root / version
        coordinate = staging / Path(*group.split(".")) / "kmp-core" / version
        stem = f"kmp-core-{version}"
        files = [f"{stem}.pom", f"{stem}.jar", f"{stem}-sources.jar", f"{stem}-javadoc.jar"]
        for name in files:
            data = POM_TEMPLATE.format(group=group, artifact="kmp-core", version=version).encode() if name.endswith(".pom") else b"data"
            write(coordinate / name, data)
            write(coordinate / f"{name}.md5")
            write(coordinate / f"{name}.sha1")
            write(coordinate / f"{name}.asc")
            write(coordinate / f"{name}.sha256")
        tooling = coordinate / "kmp-core-1.0.0-kotlin-tooling-metadata.json"
        write(tooling)
        for suffix in (".md5", ".sha1", ".asc", ".sha256", ".asc.md5", ".asc.sha1", ".asc.sha256", ".asc.sha512"):
            write(coordinate / f"{tooling.name}{suffix}")
        write(staging / "staging-manifest.json")
        write(staging / "io" / "github" / "amatsuzero" / "maven-metadata.xml")
        write(coordinate / "maven-metadata-local.xml")
        write(coordinate / "_remote.repositories")
        write(coordinate / ".locks")
        write(coordinate / f"{stem}.jar.asc.md5")
        write(coordinate / f"{stem}.jar.asc.sha1")
        write(coordinate / f"{stem}.jar.asc.sha256")
        write(coordinate / f"{stem}.jar.asc.sha512")
        return staging

    def test_is_excluded(self):
        self.assertTrue(bundle_publisher.is_excluded("io/github/amatsuzero/maven-metadata.xml"))
        self.assertTrue(bundle_publisher.is_excluded("io/github/amatsuzero/maven-metadata.xml.sha1"))
        self.assertTrue(bundle_publisher.is_excluded("io/github/amatsuzero/maven-metadata-local.xml"))
        self.assertTrue(bundle_publisher.is_excluded("staging-manifest.json"))
        self.assertTrue(bundle_publisher.is_excluded("io/github/amatsuzero/_remote.repositories"))
        self.assertTrue(bundle_publisher.is_excluded("io/github/amatsuzero/.locks/foo"))
        self.assertTrue(bundle_publisher.is_excluded("foo.pom.asc.md5"))
        self.assertTrue(bundle_publisher.is_excluded("foo.pom.asc.sha512"))
        self.assertFalse(bundle_publisher.is_excluded("foo.pom"))
        self.assertFalse(bundle_publisher.is_excluded("foo.pom.asc"))
        self.assertFalse(bundle_publisher.is_excluded("foo.pom.sha256"))
        self.assertFalse(bundle_publisher.is_excluded("foo-kotlin-tooling-metadata.json"))

    def test_write_bundle_filters_and_uses_relative_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            staging = self.make_staging(root)
            bundle_out = root / "bundle.zip"
            count = bundle_publisher.write_bundle(staging, bundle_out)
            with zipfile.ZipFile(bundle_out) as archive:
                names = archive.namelist()
            self.assertEqual(count, len(names))
            self.assertEqual(names, sorted(names))
            self.assertIn("io/github/amatsuzero/kmp-core/1.0.0/kmp-core-1.0.0.pom.asc", names)
            self.assertIn("io/github/amatsuzero/kmp-core/1.0.0/kmp-core-1.0.0.jar.sha256", names)
            self.assertIn("io/github/amatsuzero/kmp-core/1.0.0/kmp-core-1.0.0-kotlin-tooling-metadata.json", names)
            self.assertFalse(any("maven-metadata" in name for name in names))
            self.assertFalse(any("staging-manifest" in name for name in names))
            self.assertFalse(any(".asc.sha" in name or ".asc.md5" in name for name in names))
            self.assertFalse(any("_remote.repositories" in name or ".locks" in name for name in names))

    def test_write_bundle_rejects_output_inside_staging(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            staging = self.make_staging(root)
            with self.assertRaises(bundle_publisher.PublishError):
                bundle_publisher.write_bundle(staging, staging / "bundle.zip")

    def test_check_staging_gate(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            staging = self.make_staging(root)
            self.assertEqual([], bundle_publisher.check_staging(staging))
            wrong_group = self.make_staging(root / "wrong-group", group="io.ondeviceai")
            self.assertTrue(any("unexpected groupId" in item for item in bundle_publisher.check_staging(wrong_group)))
            snapshot = self.make_staging(root / "snapshot", version="1.0.0-SNAPSHOT")
            self.assertTrue(any("SNAPSHOT" in item for item in bundle_publisher.check_staging(snapshot)))
            mismatched = self.make_staging(root / "mismatched", version="1.0.0")
            (mismatched / "io/github/amatsuzero/kmp-core/1.0.0/kmp-core-1.0.0-javadoc.jar").unlink()
            self.assertTrue(bundle_publisher.check_staging(mismatched))

    def test_bearer_token_and_multipart_headers(self):
        token = bundle_publisher.bearer_token("user", "pass")
        self.assertEqual(base64.b64encode(b"user:pass").decode(), token)
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / "central-bundle.zip"
            write(bundle, b"zip-bytes")
            body = bundle_publisher.multipart_body(bundle, "boundary123")
            self.assertIn(b"--boundary123\r\n", body)
            self.assertIn(b'name="bundle"; filename="central-bundle.zip"', body)
            self.assertIn(b"Content-Type: application/octet-stream", body)
            self.assertTrue(body.endswith(b"\r\n--boundary123--\r\n"))

    def test_api_error_is_sanitized_and_upload_is_not_retried(self):
        with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open",
                               side_effect=http_error(401, b'{"message": "nope"}')) as urlopen:
            with self.assertRaises(bundle_publisher.PublishError) as ctx:
                bundle_publisher.api_request("/upload?publishingType=USER_MANAGED", "secret-token", b"body")
        self.assertIn("HTTP 401", str(ctx.exception))
        self.assertNotIn("secret-token", str(ctx.exception))
        self.assertEqual(1, urlopen.call_count)

    def test_limits_success_and_error_response_bodies(self):
        with mock.patch.object(bundle_publisher, "MAX_API_RESPONSE_BYTES", 4):
            with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", return_value=FakeResponse(b"12345")):
                with self.assertRaisesRegex(bundle_publisher.PublishError, "response too large"):
                    bundle_publisher.api_request("/status", "test-token")
            with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", side_effect=http_error(500, b"12345")):
                with self.assertRaisesRegex(bundle_publisher.PublishError, "HTTP 500.*exceeds size limit"):
                    bundle_publisher.api_request("/status", "test-token")

    def test_parse_deployment_id(self):
        self.assertEqual(DEPLOYMENT_ID, bundle_publisher.parse_deployment_id(f'  "{DEPLOYMENT_ID}"\n'.encode()))
        with self.assertRaises(bundle_publisher.PublishError):
            bundle_publisher.parse_deployment_id(b"not-a-uuid")

    def test_upload_and_poll_user_managed(self):
        responses = [
            FakeResponse(DEPLOYMENT_ID.encode()),
            FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "PENDING"}).encode()),
            FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "VALIDATING"}).encode()),
            FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "VALIDATED"}).encode()),
        ]
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / "bundle.zip"
            write(bundle, b"zip-bytes")
            record_path = Path(directory) / "deployment.json"
            with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", side_effect=responses) as urlopen, \
                    mock.patch.object(bundle_publisher.time, "sleep"):
                deployment_id = bundle_publisher.upload_bundle(bundle, "token", "USER_MANAGED", "release")
                bundle_publisher.save_deployment(record_path, deployment_id, "USER_MANAGED")
                result = bundle_publisher.poll_deployment(deployment_id, "token", "USER_MANAGED", 0, 60)
                self.assertEqual(0, result)
                self.assertEqual(4, urlopen.call_count)
                self.assertIn("/upload?publishingType=USER_MANAGED&name=release", urlopen.call_args_list[0].args[0].full_url)
                self.assertIn(f"/status?id={DEPLOYMENT_ID}", urlopen.call_args_list[1].args[0].full_url)
                saved = json.loads(record_path.read_text(encoding="utf-8"))
                self.assertEqual({"deploymentId": DEPLOYMENT_ID, "publishingType": "USER_MANAGED"}, saved)
                self.assertNotIn("token", record_path.read_text(encoding="utf-8"))

    def test_poll_automatic_waits_for_published(self):
        responses = [
            FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "VALIDATED"}).encode()),
            FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "PUBLISHING"}).encode()),
            FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "PUBLISHED"}).encode()),
        ]
        with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", side_effect=responses), \
                mock.patch.object(bundle_publisher.time, "sleep"):
            self.assertEqual(0, bundle_publisher.poll_deployment(DEPLOYMENT_ID, "token", "AUTOMATIC", 0, 60))

    def test_poll_failed_and_timeout(self):
        failed = FakeResponse(json.dumps({
            "deploymentId": DEPLOYMENT_ID,
            "deploymentState": "FAILED",
            "errors": "No public key",
        }).encode())
        with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", return_value=failed), \
                mock.patch.object(bundle_publisher.time, "sleep"):
            with self.assertRaises(bundle_publisher.PublishError) as ctx:
                bundle_publisher.poll_deployment(DEPLOYMENT_ID, "token", "USER_MANAGED", 0, 60)
        self.assertIn("No public key", str(ctx.exception))

        pending = FakeResponse(json.dumps({"deploymentId": DEPLOYMENT_ID, "deploymentState": "PENDING"}).encode())
        with mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", return_value=pending), \
                mock.patch.object(bundle_publisher.time, "monotonic", side_effect=[0, 61]), \
                mock.patch.object(bundle_publisher.time, "sleep"):
            with self.assertRaises(bundle_publisher.PublishError) as ctx:
                bundle_publisher.poll_deployment(DEPLOYMENT_ID, "token", "USER_MANAGED", 0, 60)
        self.assertIn("did not finish", str(ctx.exception))

    def test_main_dry_run_does_not_require_credentials(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            staging = self.make_staging(root)
            bundle_out = root / "bundle.zip"
            with mock.patch.dict("os.environ", {"ODAI_CENTRAL_USERNAME": "", "ODAI_CENTRAL_PASSWORD": ""}), \
                    mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open") as urlopen:
                exit_code = bundle_publisher.main([str(staging), "--bundle-out", str(bundle_out), "--dry-run"])
            self.assertEqual(0, exit_code)
            self.assertTrue(bundle_out.is_file())
            urlopen.assert_not_called()

    def test_main_deployment_id_only_polls(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            staging = self.make_staging(root)
            bundle_out = root / "bundle.zip"
            status = FakeResponse(json.dumps({
                "deploymentId": DEPLOYMENT_ID,
                "deploymentState": "VALIDATED",
            }).encode())
            with mock.patch.dict("os.environ", {"ODAI_CENTRAL_USERNAME": "user", "ODAI_CENTRAL_PASSWORD": "pass"}), \
                    mock.patch.object(bundle_publisher.CENTRAL_OPENER, "open", return_value=status) as urlopen, \
                    mock.patch.object(bundle_publisher, "save_deployment"):
                exit_code = bundle_publisher.main([
                    str(staging), "--bundle-out", str(bundle_out),
                    "--deployment-id", DEPLOYMENT_ID, "--poll-interval", "0",
                ])
            self.assertEqual(0, exit_code)
            self.assertEqual(1, urlopen.call_count)
            self.assertIn(f"/status?id={DEPLOYMENT_ID}", urlopen.call_args.args[0].full_url)


if __name__ == "__main__":
    unittest.main()
