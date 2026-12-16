# 【模块职责】核对 SQLite 只读检查、日志长度诊断、缺编译器提示和 Windows 轮转入口。
# 【上游入口与下游输出】命令行运行，验证工具返回值与诊断，不启动线上服务。
# 【线程模型与不变量】每例只用独立临时库与合成日志；未运行的平台用例必须显式跳过。
# 【安全修改指南（供人类与轻量 AI 阅读）】缺失库不得被创建，保留预检错误提示与原件保护断言。
"""Offline diagnostics: use only temporary, synthetic log and SQLite fixtures."""

from contextlib import closing
from pathlib import Path
import hashlib
import os
import shutil
import sqlite3
import subprocess
import tempfile
import unittest

from jdk_discovery_probe import diagnostic

ROOT = Path(__file__).resolve().parents[2]


class OfflineTools(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.java = shutil.which("java")
        self.assertTrue(self.java)
        self.lib = os.pathsep.join(map(str, (ROOT / "app/lib").glob("*.jar")))

    def tool(self, name, *args):
        return subprocess.run(
            [self.java, "-cp", self.lib, str(ROOT / "tools" / name), *map(str, args)],
            capture_output=True,
            text=True,
            timeout=15,
            cwd=self.root,
        )

    def test_readonly_database(self):
        missing = self.root / "absent.sqlite"
        self.assertNotEqual(self.tool("DbInspect.java", missing).returncode, 0)
        self.assertFalse(missing.exists())
        for filename in ("space and % literal.sqlite", "中文 路径 % literal.sqlite"):
            db = self.root / filename
            with closing(sqlite3.connect(db)) as connection:
                with connection:
                    connection.execute("CREATE TABLE fixture(x INTEGER)")
            original = hashlib.sha256(db.read_bytes()).digest()
            command = self.tool("DbInspect.java", db)
            self.assertEqual(command.returncode, 0, command.stderr)
            self.assertIn("fixture", command.stdout)
            self.assertEqual(hashlib.sha256(db.read_bytes()).digest(), original)

    def test_log_length_diagnostics(self):
        log, uplink = self.root / "server.log", self.root / "uplink.jsonl"
        prefix = "2026-01-01 12:00:00.000 INFO [main] test.Fixture - 收帧 op=0x0001 len="
        log.write_text(prefix + "1 body=00\n" + prefix + "1 body=001\n", encoding="utf8")
        uplink.write_text(
            '{"op":"0x0001","len":1,"hex":"00"}\n'
            '{"op":"0x0001","len":1,"hex":"001"}\n'
            '{"op":"0x0001","len":999999999999,"hex":"00"}\n',
            encoding="utf8",
        )
        command = self.tool("TraceAnalyzer.java", log, uplink)
        self.assertEqual(command.returncode, 0, command.stderr)
        self.assertIn("badLen=1", command.stdout)
        self.assertIn("records=3 lengthMismatch=2", command.stdout)

    def test_missing_native_feature_compiler_message(self):
        kind, detail = diagnostic(self.root, "feature")
        self.assertEqual(kind, "ValueError")
        self.assertIn("JDK includes javac", detail)
        self.assertFalse((self.root / "test-classes").exists())

    def test_windows_rotate_logs_wrapper(self):
        if os.name != "nt":
            self.skipTest("Windows cmd/PowerShell 5.1 wrapper check")
        staging = self.root / "rot_test"
        (staging / "logs").mkdir(parents=True)
        (staging / "tools").mkdir(parents=True)
        shutil.copy2(ROOT / "rotate-logs.cmd", staging / "rotate-logs.cmd")
        shutil.copy2(ROOT / "tools" / "rotate-local-log.ps1", staging / "tools" / "rotate-local-log.ps1")
        log_file = staging / "logs" / "server.log"
        log_file.write_text("small-log", encoding="utf8")
        res = subprocess.run(
            ["cmd.exe", "/c", str(staging / "rotate-logs.cmd")],
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        self.assertTrue(log_file.exists())
        rot = subprocess.run(
            [
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                str(staging / "tools" / "rotate-local-log.ps1"),
                "-ServerRoot",
                str(staging),
                "-MaxBytes",
                "3",
            ],
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(rot.returncode, 0, rot.stderr + rot.stdout)
        self.assertFalse(log_file.exists())
        archived = list((staging / "logs" / "archive").glob("server-*.log"))
        self.assertEqual(len(archived), 1)


if __name__ == "__main__":
    unittest.main()
