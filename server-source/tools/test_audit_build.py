# 【模块职责】检查归档只包含当前输入，写入中断不能替换旧包或遗留半成品。
# 【上游入口与下游输出】直接运行本文件，核对归档成员、CRC、替换前后字节和暂存文件。
# 【线程模型与不变量】夹具只写独立临时目录；限制文件大小只对子进程生效。
# 【安全修改指南（供人类与轻量 AI 阅读）】保留过早时间戳、同名目录与实际写入超额三条失败路径。
"""Regression for interrupted publication and removed resources, independent of game data."""

import importlib.util
import errno
import os
import subprocess
import sys
from pathlib import Path
import shutil
import tempfile
import unittest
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
                    self.assert_only_current_jar(jar)
            before = jar.read_bytes()
            # The Python ZIP backend writes a manifest, then rejects a genuinely unrepresentable date.
            stale = res / "z-before-zip-era.txt"
            stale.write_bytes(b"source with original time")
            os.utime(stale, (250_000_000, 250_000_000))
            with self.assertRaisesRegex(ValueError, "1980"):
                build.publish_jar(cls, res, jar, None)
            self.assert_unchanged(root, jar, before)
            stale.unlink()
            # A path collision fails in the staging copy on every platform.
            (res / "pkg").write_bytes(b"not a directory")
            (cls / "pkg").mkdir()
            (cls / "pkg" / "Actual.class").write_bytes(b"conflict")
            with self.assertRaises(OSError):
                build.publish_jar(cls, res, jar, None)
            self.assert_unchanged(root, jar, before)

    def test_deep_output_can_publish_long_compiled_class_names(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes, resources = root / "classes", root / "resources"
            resources.mkdir()
            entry = "org/jfzr/feature/zenith/BossAvatarEncounterService$RoleCombatDefinition.class"
            leaf = classes / entry
            leaf.parent.mkdir(parents=True)
            leaf.write_bytes(b"deep package")
            # The final JAR is directly accessible; nesting the class tree below it was not.
            output = root / ("r" * max(1, 188 - len(str(root))))
            output.mkdir()
            jar = output / "server.jar"
            stamp = build.release_stamp("1735689600")
            build.publish_jar(classes, resources, jar, None, stamp)
            with zipfile.ZipFile(jar) as archive:
                self.assertEqual(archive.read(entry), b"deep package")
                self.assertIsNone(archive.testzip())
            self.assertFalse(list(output.glob(".jar-stage-*")))

    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux per-child file limit")
    def test_jar_write_exceeds_actual_file_budget(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = root / "classes"
            classes.mkdir()
            resources = root / "resources"
            resources.mkdir()
            (classes / "Ok.class").write_bytes(b"ok")
            jar = root / "output.jar"
            build.publish_jar(classes, resources, jar, None)
            before = jar.read_bytes()
            for n in range(96):
                (resources / f"item-{n}.txt").write_bytes(b"one entry")
            command = [sys.executable, "-I", "-B", str(Path(__file__).resolve()), "--limited-jar"]
            run = subprocess.run(command, cwd=root, capture_output=True, text=True, timeout=20)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(run.stdout.strip(), "candidate exceeded 4096 bytes")
            self.assert_unchanged(root, jar, before)

    def assert_only_current_jar(self, jar):
        with zipfile.ZipFile(jar) as archive:
            self.assertEqual(archive.read("Unit.class"), b"fixture-class")
            self.assertEqual(archive.read("current.txt"), b"updated")
            self.assertNotIn("removed.txt", archive.namelist())
            self.assertIsNone(archive.testzip())

    def assert_unchanged(self, root, jar, before):
        self.assertEqual(jar.read_bytes(), before)
        self.assertFalse(list(root.glob(".jar-stage-*")))


def limited_jar():
    import resource
    import signal

    # Affects only this short-lived test child. Every individual staging file is under 4096 bytes.
    signal.signal(signal.SIGXFSZ, signal.SIG_IGN)
    resource.setrlimit(resource.RLIMIT_FSIZE, (4096, 4096))
    try:
        build.publish_jar(Path("classes"), Path("resources"), Path("output.jar"), None)
    except OSError as error:
        if error.errno != errno.EFBIG:
            raise
        print("candidate exceeded 4096 bytes")
        return
    raise AssertionError("Unenforced file budget")


if __name__ == "__main__":
    if sys.argv[1:] == ["--limited-jar"]:
        limited_jar()
    else:
        unittest.main()
