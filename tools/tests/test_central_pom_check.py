import tempfile
import unittest
from pathlib import Path

from tools.central_pom_check import validate_pom, validate_staging

VALID_POM = """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>io.ondeviceai</groupId><artifactId>kmp-core</artifactId><version>1.0.0</version>
  <name>KMP Core</name><description>Public SDK</description><url>https://github.com/example/project</url>
  <licenses><license><name>Apache-2.0</name><url>https://www.apache.org/licenses/LICENSE-2.0.txt</url></license></licenses>
  <developers><developer><name>Contributors</name></developer></developers>
  <scm><connection>scm:git:git://github.com/example/project.git</connection>
    <developerConnection>scm:git:ssh://git@github.com/example/project.git</developerConnection>
    <url>https://github.com/example/project</url></scm>
</project>
"""


class CentralPomCheckTests(unittest.TestCase):
    def write_pom(self, root: Path, text: str) -> Path:
        path = root / "io" / "ondeviceai" / "kmp-core" / "1.0.0" / "kmp-core-1.0.0.pom"
        path.parent.mkdir(parents=True)
        path.write_text(text, encoding="utf-8")
        return path

    def test_valid_public_pom_passes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write_pom(root, VALID_POM)
            self.assertEqual([], validate_staging(root))

    def test_missing_central_metadata_is_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = self.write_pom(root, VALID_POM.replace("<url>https://github.com/example/project</url></scm>", "</scm>"))
            self.assertIn("SCM URL", validate_pom(path))

    def test_snapshot_is_not_a_public_release(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = self.write_pom(root, VALID_POM.replace("<version>1.0.0</version>", "<version>1.0.0-SNAPSHOT</version>"))
            self.assertIn("non-SNAPSHOT release version", validate_pom(path))

    def test_empty_staging_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(["no staged POM files found"], validate_staging(Path(directory)))


if __name__ == "__main__":
    unittest.main()
