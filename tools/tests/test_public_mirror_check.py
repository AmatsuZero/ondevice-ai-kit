import tempfile
import unittest
from pathlib import Path

from tools.public_mirror_check import forbidden_tokens, scan_files, scan_text


class PublicMirrorCheckTests(unittest.TestCase):
    def test_public_content_passes(self):
        text = "https://repo.maven.apache.org/maven2/\n8.8.8.8\n192.0.2.10\n"
        self.assertEqual([], scan_text("README.md", text, ["internal.example"]))

    def test_forbidden_host_reports_line_without_echoing_host(self):
        token = "nexus." + "internal.example"
        findings = scan_text("settings.gradle.kts", "first\n" + token + "\n", [token])
        self.assertEqual([("settings.gradle.kts", 2, "forbidden internal host")], findings)
        self.assertNotIn(token, findings[0][2])

    def test_private_ipv4_is_rejected(self):
        address = "192." + "168.10.20"
        findings = scan_text("internal.md", "prefix " + address, [])
        self.assertEqual([("internal.md", 1, "private IPv4 address")], findings)

    def test_scan_skips_binary_and_reads_utf8(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "safe.md").write_text("公开文档\n", encoding="utf-8")
            (root / "binary.dat").write_bytes(b"\0" + b"internal.example")
            findings = scan_files(root, ["safe.md", "binary.dat"], ["internal.example"])
            self.assertEqual([], findings)

    def test_forbidden_tokens_are_normalized_and_deduplicated(self):
        self.assertEqual(
            ["git.internal", "nexus.internal"],
            forbidden_tokens("Nexus.Internal, git.internal\nnexus.internal"),
        )


if __name__ == "__main__":
    unittest.main()
