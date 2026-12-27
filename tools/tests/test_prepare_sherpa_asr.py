import hashlib
import tempfile
import unittest
from pathlib import Path

from tools.prepare_sherpa_asr import verified


class SherpaAsrVerifiedTests(unittest.TestCase):
    def test_verified_checks_size_and_sha256_per_file(self):
        with tempfile.TemporaryDirectory() as root:
            directory = Path(root)
            payloads = (("tokens.txt", b"pinned-asr-bytes" * 4),
                        ("model.bin", bytes(range(256)) * 2))
            for name, payload in payloads:
                path = directory / name
                path.write_bytes(payload)
                size = len(payload)
                digest = hashlib.sha256(payload).hexdigest()
                self.assertTrue(verified(path, size, digest))
                modified = bytes([payload[0] ^ 1]) + payload[1:]
                self.assertEqual(len(modified), size)
                path.write_bytes(modified)
                self.assertFalse(verified(path, size, digest))
                self.assertFalse(verified(path, size + 1, digest))
                path.write_bytes(payload[:-1])
                self.assertFalse(verified(path, size, digest))
