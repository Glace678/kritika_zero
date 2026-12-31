# 【模块职责】验证本地日志轮转脚本的路径对齐、压缩、硬上限清理、防穿越与并发锁。
# 【上游入口与下游输出】检查 tools/rotate-local-log.ps1 与 rotate-logs.cmd 的字节契约及实时执行结果。
# 【线程模型与不变量】所有测试在独立临时目录构造合成日志，不触碰仓库真实日志或线上服务。
# 【安全修改指南】不得放宽路径穿越、符号链接拒绝、归档硬上限或 .rotate.lock 释放断言。

from __future__ import annotations

import collections
import gzip
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
PS1_PATH = ROOT / "tools" / "rotate-local-log.ps1"
CMD_PATH = ROOT / "rotate-logs.cmd"


def find_powershell() -> str | None:
    return shutil.which("pwsh") or shutil.which("powershell.exe") or shutil.which("powershell")


def ps_env() -> dict[str, str]:
    env = os.environ.copy()
    env.setdefault("DOTNET_ROLL_FORWARD", "Major")
    return env


def stage_script(staging_root: Path) -> Path:
    tools_dir = staging_root / "tools"
    tools_dir.mkdir(parents=True, exist_ok=True)
    target = tools_dir / "rotate-local-log.ps1"
    shutil.copy2(PS1_PATH, target)
    return target


def run_rotate(ps_bin: str, script_path: Path, *args: str) -> subprocess.CompletedProcess[str]:
    cmd = [
        ps_bin,
        "-NoProfile",
        "-NonInteractive",
        "-File",
        str(script_path),
        *args,
    ]
    return subprocess.run(cmd, capture_output=True, text=True, timeout=30, env=ps_env())


class RotateScriptContractTests(unittest.TestCase):
    def test_encoding_and_wrapper_contract(self) -> None:
        raw_ps1 = PS1_PATH.read_bytes()
        raw_cmd = CMD_PATH.read_bytes()
        self.assertTrue(raw_ps1.startswith(b"\xef\xbb\xbf"), "rotate-local-log.ps1 must have UTF-8 BOM")
        self.assertIsNone(re.search(rb"(?<!\r)\n|\r(?!\n)", raw_ps1), "rotate-local-log.ps1 must use CRLF")
        self.assertTrue(raw_cmd.isascii(), "rotate-logs.cmd must be ASCII")
        self.assertIsNone(re.search(rb"(?<!\r)\n|\r(?!\n)", raw_cmd), "rotate-logs.cmd must use CRLF")

        ps1_text = raw_ps1.decode("utf-8-sig")
        for token in (
            "$ServerRoot",
            "$LogDir",
            "$MaxBytes",
            "$MaxArchives",
            "$MaxTotalBytes",
            "$Compress",
            "server.log",
            "console.log",
            "console-error.log",
            ".rotate.lock",
            "GZipStream",
        ):
            self.assertIn(token, ps1_text)

        cmd_text = raw_cmd.decode("ascii")
        self.assertIn(r'tools\rotate-local-log.ps1" %*', cmd_text)

    def test_lock_truncation_reparse_and_archive_contracts(self) -> None:
        ps1_text = PS1_PATH.read_bytes().decode("utf-8-sig")

        # 1. Persistent lock file: must dispose handle without deleting lock file in finally
        self.assertIn("$lockStream.Dispose()", ps1_text)
        self.assertNotIn("[IO.File]::Delete($lockPath)", ps1_text)

        # 2. Copy-LockedLog must not swallow Clear-SourceLogContent result and must clean partial archives
        self.assertIsNone(re.search(r"Clear-SourceLogContent[^\r\n]*\|\s*Out-Null", ps1_text))
        copy_match = re.search(
            r"function Copy-LockedLog\b.*?\nfunction Invoke-RotateSingleLog\b",
            ps1_text,
            re.DOTALL,
        )
        self.assertIsNotNone(copy_match)
        copy_body = copy_match.group(0)
        self.assertIn("Clear-SourceLogContent $SourcePath", copy_body)
        self.assertIn("Remove-PartialArchive $DestinationPath", copy_body)
        self.assertIn("throw $copyError", copy_body)

        # 3. Assert-NotReparsePoint must walk ancestor directories up to volume root
        reparse_match = re.search(
            r"function Assert-NotReparsePoint\b.*?\nfunction Resolve-LogDirectory\b",
            ps1_text,
            re.DOTALL,
        )
        self.assertIsNotNone(reparse_match)
        reparse_body = reparse_match.group(0)
        self.assertIn("while", reparse_body)
        self.assertIn("[IO.Path]::GetPathRoot", reparse_body)
        self.assertIn("[IO.Path]::GetDirectoryName", reparse_body)
        self.assertIn("Test-IsReparsePoint $current", reparse_body)

        # 4. Clear-ExcessArchives must match only this script's archives and keep newest when keptCount == 0
        self.assertNotIn("GetFiles('*-*.log*')", ps1_text)
        pattern_match = re.search(r"\$archivePattern\s*=\s*'([^']+)'", ps1_text)
        self.assertIsNotNone(pattern_match, "Clear-ExcessArchives must define $archivePattern")
        archive_re = re.compile(pattern_match.group(1), re.IGNORECASE)
        self.assertIsNotNone(
            archive_re.match(f"server-20260101-000000-0000000-{0:032x}.log")
        )
        self.assertIsNotNone(
            archive_re.match(f"console-error-20260101-000000-0000000-{1:032x}.log.gz")
        )
        self.assertIsNone(archive_re.match("server.2026-04-15.0.log.gz"))
        self.assertIsNone(archive_re.match("server.2026-04-15.12.log.gz"))
        self.assertIn("($keptCount -gt 0)", ps1_text)

    def test_powershell_ast_readability(self) -> None:
        ps_bin = find_powershell()
        if not ps_bin:
            self.skipTest("PowerShell runtime not available")
        sys.path.insert(0, str(ROOT / "tools"))
        import readability_powershell

        results = {"tools/rotate-local-log.ps1": collections.defaultdict(list)}
        old_val = os.environ.get("DOTNET_ROLL_FORWARD")
        os.environ["DOTNET_ROLL_FORWARD"] = "Major"
        try:
            readability_powershell.inspect_powershell(
                [{"path": "tools/rotate-local-log.ps1", "code": PS1_PATH.read_bytes().decode("utf-8-sig")}],
                results,
            )
        finally:
            if old_val is None:
                os.environ.pop("DOTNET_ROLL_FORWARD", None)
            else:
                os.environ["DOTNET_ROLL_FORWARD"] = old_val

        for kind, lines in results["tools/rotate-local-log.ps1"].items():
            self.assertEqual(lines, [], f"PowerShell readability issue {kind}: {lines}")


class RotateScriptExecutionTests(unittest.TestCase):
    def setUp(self) -> None:
        self.ps_bin = find_powershell()
        if not self.ps_bin:
            self.skipTest("PowerShell runtime not available")
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def assert_lock_released(self, lock_file: Path) -> None:
        self.assertTrue(lock_file.exists(), "Persistent .rotate.lock should remain on disk")
        escaped = str(lock_file).replace("'", "''")
        probe = (
            f"$s = [IO.File]::Open('{escaped}', [IO.FileMode]::Open, "
            "[IO.FileAccess]::ReadWrite, [IO.FileShare]::None); $s.Dispose()"
        )
        res = subprocess.run(
            [self.ps_bin, "-NoProfile", "-NonInteractive", "-Command", probe],
            capture_output=True,
            text=True,
            timeout=15,
            env=ps_env(),
        )
        self.assertEqual(res.returncode, 0, f"Lock handle still held: {res.stderr}")

    def test_default_prefers_server_source_logs_and_falls_back(self) -> None:
        repo_a = self.root / "repo_preferred"
        script_a = stage_script(repo_a)
        preferred = repo_a / "server-source" / "logs"
        fallback = repo_a / "logs"
        preferred.mkdir(parents=True)
        fallback.mkdir(parents=True)
        for name in ("server.log", "console.log", "console-error.log"):
            (preferred / name).write_bytes(b"X" * 64)
        (fallback / "server.log").write_bytes(b"Y" * 64)

        res = run_rotate(self.ps_bin, script_a, "-MaxBytes", "10")
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        for name in ("server.log", "console.log", "console-error.log"):
            self.assertFalse((preferred / name).exists())
        archived = list((preferred / "archive").glob("*-*.log"))
        self.assertEqual(len(archived), 3)
        self.assertTrue((fallback / "server.log").exists())
        self.assert_lock_released(preferred / ".rotate.lock")

        repo_b = self.root / "repo_fallback"
        script_b = stage_script(repo_b)
        fb_logs = repo_b / "logs"
        fb_logs.mkdir(parents=True)
        (fb_logs / "server.log").write_bytes(b"Z" * 64)
        res_b = run_rotate(self.ps_bin, script_b, "-MaxBytes", "10")
        self.assertEqual(res_b.returncode, 0, res_b.stderr + res_b.stdout)
        self.assertFalse((fb_logs / "server.log").exists())
        self.assertEqual(len(list((fb_logs / "archive").glob("server-*.log"))), 1)

    def test_hard_caps_prune_oldest_and_clean_lock(self) -> None:
        repo = self.root / "repo_caps"
        script = stage_script(repo)
        logs = repo / "server-source" / "logs"
        archive = logs / "archive"
        archive.mkdir(parents=True)

        # Create 15 historical archives (each 200 KiB = 3 MiB total)
        base_mtime = 1700000000
        for idx in range(15):
            old_file = archive / f"server-20260101-0000{idx:02d}-0000000-{idx:032x}.log"
            old_file.write_bytes(b"A" * (200 * 1024))
            os.utime(old_file, (base_mtime + idx * 60, base_mtime + idx * 60))

        # Add oversized active server.log and console.log
        (logs / "server.log").write_bytes(b"S" * (100 * 1024))
        (logs / "console.log").write_bytes(b"C" * (100 * 1024))

        max_archives = 10
        max_total_bytes = 1048576  # 1 MiB
        res = run_rotate(
            self.ps_bin,
            script,
            "-MaxBytes",
            "1024",
            "-MaxArchives",
            str(max_archives),
            "-MaxTotalBytes",
            str(max_total_bytes),
        )
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)

        remaining = list(archive.glob("*-*.log*"))
        total_bytes = sum(item.stat().st_size for item in remaining)
        self.assertLessEqual(len(remaining), max_archives)
        self.assertLessEqual(total_bytes, max_total_bytes)
        self.assertGreaterEqual(len(remaining), 2)
        self.assert_lock_released(logs / ".rotate.lock")

        # Verify newest rotated files were kept and oldest historical file was removed
        oldest_name = f"server-20260101-000000-0000000-{0:032x}.log"
        self.assertFalse((archive / oldest_name).exists())

    def test_gzip_compression_and_explicit_log_dir(self) -> None:
        repo = self.root / "repo_gzip"
        script = stage_script(repo)
        custom_dir = self.root / "custom_logs"
        custom_dir.mkdir(parents=True)
        payload = b"kritika-zero-console-error-line\n" * 100
        (custom_dir / "console-error.log").write_bytes(payload)

        res = run_rotate(
            self.ps_bin,
            script,
            "-LogDir",
            str(custom_dir),
            "-MaxBytes",
            "32",
            "-Compress",
        )
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        self.assertFalse((custom_dir / "console-error.log").exists())
        gz_files = list((custom_dir / "archive").glob("console-error-*.log.gz"))
        self.assertEqual(len(gz_files), 1)
        self.assertEqual(gzip.decompress(gz_files[0].read_bytes()), payload)
        self.assert_lock_released(custom_dir / ".rotate.lock")

    def test_rejects_parent_traversal_and_symlinks(self) -> None:
        repo = self.root / "repo_security"
        script = stage_script(repo)

        res_trav_root = run_rotate(self.ps_bin, script, "-ServerRoot", str(repo / ".." / "escape"))
        self.assertNotEqual(res_trav_root.returncode, 0)
        self.assertIn("..", res_trav_root.stderr)

        res_trav_log = run_rotate(self.ps_bin, script, "-LogDir", "logs/../outside")
        self.assertNotEqual(res_trav_log.returncode, 0)
        self.assertIn("..", res_trav_log.stderr)

        real_dir = self.root / "real_target"
        real_dir.mkdir()
        (real_dir / "server.log").write_bytes(b"SECRET" * 10)
        link_dir = self.root / "symlink_logs"
        try:
            link_dir.symlink_to(real_dir, target_is_directory=True)
        except OSError:
            self.skipTest("Symlink creation not permitted in this environment")

        res_sym = run_rotate(self.ps_bin, script, "-LogDir", str(link_dir), "-MaxBytes", "4")
        self.assertNotEqual(res_sym.returncode, 0)
        self.assertTrue((real_dir / "server.log").exists())

        # Ancestor directory symlink must also be rejected even when leaf directory is real
        nested_real = real_dir / "nested_logs"
        nested_real.mkdir()
        (nested_real / "server.log").write_bytes(b"SECRET" * 10)
        res_anc = run_rotate(self.ps_bin, script, "-LogDir", str(link_dir / "nested_logs"), "-MaxBytes", "4")
        self.assertNotEqual(res_anc.returncode, 0)
        self.assertTrue((nested_real / "server.log").exists())

    def test_preserves_logback_archives_and_keeps_newest_oversized_archive(self) -> None:
        repo = self.root / "repo_logback"
        script = stage_script(repo)
        logs = repo / "server-source" / "logs"
        archive = logs / "archive"
        archive.mkdir(parents=True)

        logback_gz = archive / "server.2026-04-15.0.log.gz"
        logback_gz.write_bytes(b"LOGBACK" * 64)
        old_archive = archive / f"server-20260101-000000-0000000-{0:032x}.log"
        old_archive.write_bytes(b"OLD" * 64)
        os.utime(old_archive, (1700000000, 1700000000))

        # Active log exceeds MaxTotalBytes (1 MiB) on its own
        (logs / "server.log").write_bytes(b"N" * (1200 * 1024))
        res = run_rotate(
            self.ps_bin,
            script,
            "-MaxBytes",
            "1024",
            "-MaxArchives",
            "10",
            "-MaxTotalBytes",
            "1048576",
        )
        self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
        self.assertTrue(logback_gz.exists(), "Logback archive must not be deleted")
        self.assertFalse(old_archive.exists(), "Older script archive should be pruned")
        script_archives = list(archive.glob("server-*-*.log"))
        self.assertEqual(len(script_archives), 1, "Newest oversized archive must be retained")

    def test_locked_log_truncate_failure_exits_nonzero(self) -> None:
        repo = self.root / "repo_truncate_fail"
        script = stage_script(repo)
        logs = repo / "server-source" / "logs"
        logs.mkdir(parents=True)
        console_log = logs / "console.log"
        console_log.write_bytes(b"C" * 128)
        escaped = str(console_log).replace("'", "''")

        holder_code = (
            f"$s = [IO.File]::Open('{escaped}', [IO.FileMode]::Open, "
            "[IO.FileAccess]::Write, [IO.FileShare]::Read); "
            "Write-Output 'HELD'; [Console]::Out.Flush(); "
            "Start-Sleep -Seconds 15; $s.Dispose()"
        )
        with subprocess.Popen(
            [self.ps_bin, "-NoProfile", "-NonInteractive", "-Command", holder_code],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=ps_env(),
        ) as holder:
            try:
                ready = holder.stdout.readline().strip() if holder.stdout else ""
                self.assertEqual(ready, "HELD")
                res = run_rotate(self.ps_bin, script, "-MaxBytes", "10")
                self.assertNotEqual(res.returncode, 0, "Truncate failure must not report success")
                self.assertNotIn("Rotated (copytruncate)", res.stdout)
            finally:
                holder.terminate()
                holder.wait(timeout=10)

    def test_concurrent_lock_prevents_reentry_and_preserves_lockfile(self) -> None:
        repo = self.root / "repo_lock"
        script = stage_script(repo)
        logs = repo / "server-source" / "logs"
        logs.mkdir(parents=True)
        (logs / "server.log").write_bytes(b"L" * 64)
        lock_file = logs / ".rotate.lock"

        holder_code = (
            f"$s = [IO.File]::Open('{lock_file}', [IO.FileMode]::OpenOrCreate, "
            "[IO.FileAccess]::ReadWrite, [IO.FileShare]::None); "
            "Write-Output 'LOCKED'; [Console]::Out.Flush(); "
            "Start-Sleep -Seconds 15; $s.Dispose()"
        )
        with subprocess.Popen(
            [self.ps_bin, "-NoProfile", "-NonInteractive", "-Command", holder_code],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=ps_env(),
        ) as holder:
            try:
                ready = holder.stdout.readline().strip() if holder.stdout else ""
                self.assertEqual(ready, "LOCKED")
                res = run_rotate(self.ps_bin, script, "-MaxBytes", "10")
                self.assertNotEqual(res.returncode, 0)
                self.assertTrue(lock_file.exists(), "Contending run must not delete holder's .rotate.lock")
                self.assertTrue((logs / "server.log").exists())
            finally:
                holder.terminate()
                holder.wait(timeout=10)


if __name__ == "__main__":
    unittest.main()
