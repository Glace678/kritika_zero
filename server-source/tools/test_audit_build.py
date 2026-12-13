"""Regression for interrupted publication and removed resources, independent of game data."""

import importlib.util
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest import mock
import zipfile

SPEC = importlib.util.spec_from_file_location(
    "jfzr_build", Path(__file__).resolve().parents[1] / "build.py"
)
build = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(build)


class Packaging(unittest.TestCase):
    def test_only_current_inputs_and_atomic_replacement(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cls, res, jar = root / "classes", root / "resources", root / "output.jar"
            cls.mkdir()
            res.mkdir()
            (cls / "Unit.class").write_bytes(b"fixture-class")
            (cls / "removed.txt").write_text("stale resource")
            (res / "current.txt").write_text("a")
            build.publish_jar(cls, res, jar, None)
            before = jar.read_bytes()
            self.assertTrue(before)
            for backend in [None] + ([shutil.which("jar")] if shutil.which("jar") else []):
                with self.subTest(backend=backend):
                    (res / "current.txt").write_text("updated")
                    build.publish_jar(cls, res, jar, backend)
                    with zipfile.ZipFile(jar) as z:
                        self.assertEqual(z.read("Unit.class"), b"fixture-class")
                        self.assertEqual(z.read("current.txt"), b"updated")
                        self.assertNotIn("removed.txt", z.namelist())
                        self.assertIsNone(z.testzip())
            before = jar.read_bytes()
            with mock.patch.object(
                zipfile.ZipFile, "write", side_effect=OSError("simulated disk failure")
            ):
                with self.assertRaises(OSError):
                    build.publish_jar(cls, res, jar, None)
            self.assertEqual(jar.read_bytes(), before)
            self.assertFalse(list(root.glob(".jar-stage-*")))


if __name__ == "__main__":
    unittest.main()
