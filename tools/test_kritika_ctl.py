# 【模块职责】回归验证 tools/kritika_ctl.py 默认路径软链拒绝、tools 目录信任校验与子进程隔离执行。
# 【上游入口与下游输出】由 unittest 执行；在隔离临时目录构造假双仓并验证返回码、异常与子进程环境。
# 【线程模型与不变量】单线程临时目录执行，不修改真实仓库文件或全局环境变量，测试后自动清理。
# 【安全修改指南】调整配对路径解析、目录信任规则或子进程隔离参数时，先同步更新对应正反例测试。
"""Regression tests for tools/kritika_ctl.py symlink, trust, and isolation guards."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import kritika_ctl


SERVER_BRANCH = "feat/p18-aether-immersion-server"
CLIENT_BRANCH = "feat/p18-aether-immersion-client"
CLIENT_ORIGIN = "https://github.com/Glace678/kritika123.git"


def _git_init(repo_dir: Path, branch: str, origin: str | None = None) -> None:
    repo_dir.mkdir(parents=True, exist_ok=True)
    subprocess.run(["git", "init", "-b", branch, str(repo_dir)], check=True, capture_output=True)
    subprocess.run(["git", "-C", str(repo_dir), "config", "user.name", "Test"], check=True)
    subprocess.run(["git", "-C", str(repo_dir), "config", "user.email", "test@example.invalid"], check=True)
    (repo_dir / "README.md").write_text("seed\n", encoding="utf-8")
    subprocess.run(["git", "-C", str(repo_dir), "add", "README.md"], check=True)
    subprocess.run(["git", "-C", str(repo_dir), "commit", "-m", "init"], check=True, capture_output=True)
    if origin:
        subprocess.run(["git", "-C", str(repo_dir), "remote", "add", "origin", origin], check=True)


def _create_valid_client_repo(client_dir: Path, ctl_body: str = "print('ok')\n") -> Path:
    _git_init(client_dir, CLIENT_BRANCH, origin=CLIENT_ORIGIN)
    tools_dir = client_dir / "tools"
    tools_dir.mkdir(exist_ok=True)
    entry = tools_dir / "kritika_ctl.py"
    entry.write_text(ctl_body, encoding="utf-8")
    if hasattr(os, "getuid"):
        client_dir.chmod(0o755)
        tools_dir.chmod(0o755)
        entry.chmod(0o644)
    return entry


def _make_probe_ctl_body(probe_out: Path) -> str:
    return (
        "import json, os, sys\n"
        "from pathlib import Path\n"
        "import sibling_mod\n"
        f"Path({str(probe_out)!r}).write_text(json.dumps({{\n"
        "    'source': sibling_mod.SOURCE,\n"
        "    'argv': sys.argv[1:],\n"
        "    'has_evil_path': any('evil_pypath' in p for p in sys.path),\n"
        "    'pythonpath_env': os.environ.get('PYTHONPATH'),\n"
        "    'pythonstartup_env': os.environ.get('PYTHONSTARTUP'),\n"
        f"}}), encoding='utf-8')\n"
    )


def _install_server_ctl(server: Path) -> Path:
    server_ctl = server / "tools" / "kritika_ctl.py"
    server_ctl.parent.mkdir(parents=True, exist_ok=True)
    server_ctl.write_text(
        (TOOLS_DIR / "kritika_ctl.py").read_text(encoding="utf-8"),
        encoding="utf-8",
    )
    return server_ctl


class PairedRootSymlinkTests(unittest.TestCase):
    def test_rejects_env_override_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            server.mkdir()
            real_target = base / "real_client"
            real_target.mkdir()
            link_override = base / "link_client"
            link_override.symlink_to(real_target)
            with mock.patch.dict(os.environ, {"KRITIKA_CLIENT_ROOT": str(link_override)}, clear=True):
                with self.assertRaisesRegex(ValueError, "symlink"):
                    kritika_ctl.paired_root(server)

    def test_rejects_default_modern_sibling_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            server.mkdir()
            real_target = base / "real_client"
            real_target.mkdir()
            (base / "kritika123").symlink_to(real_target)
            with mock.patch.dict(os.environ, {}, clear=True):
                with self.assertRaisesRegex(ValueError, "symlink"):
                    kritika_ctl.paired_root(server)

    def test_rejects_broken_default_modern_sibling_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            server.mkdir()
            (base / "kritika123").symlink_to(base / "missing_target")
            (base / "client").mkdir()
            with mock.patch.dict(os.environ, {}, clear=True):
                with self.assertRaisesRegex(ValueError, "symlink"):
                    kritika_ctl.paired_root(server)

    def test_rejects_default_legacy_client_sibling_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            server.mkdir()
            real_target = base / "real_client"
            real_target.mkdir()
            (base / "client").symlink_to(real_target)
            with mock.patch.dict(os.environ, {}, clear=True):
                with self.assertRaisesRegex(ValueError, "symlink"):
                    kritika_ctl.paired_root(server)

    def test_rejects_symlink_ancestor_in_default_sibling_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            real_ws = base / "real_ws"
            (real_ws / "kritika_zero").mkdir(parents=True)
            (real_ws / "kritika123").mkdir(parents=True)
            link_ws = base / "link_ws"
            link_ws.symlink_to(real_ws)
            with mock.patch.dict(os.environ, {}, clear=True):
                with self.assertRaisesRegex(ValueError, "symlink"):
                    kritika_ctl.paired_root(link_ws / "kritika_zero")

    def test_accepts_canonical_default_modern_and_legacy_siblings(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            server.mkdir()
            legacy = base / "client"
            legacy.mkdir()
            with mock.patch.dict(os.environ, {}, clear=True):
                self.assertEqual(kritika_ctl.paired_root(server), legacy)
            modern = base / "kritika123"
            modern.mkdir()
            with mock.patch.dict(os.environ, {}, clear=True):
                self.assertEqual(kritika_ctl.paired_root(server), modern)


class ToolsDirectoryTrustTests(unittest.TestCase):
    def test_rejects_symlinked_tools_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            client = base / "kritika123"
            _git_init(client, CLIENT_BRANCH, origin=CLIENT_ORIGIN)
            external_tools = base / "external_tools"
            external_tools.mkdir()
            (external_tools / "kritika_ctl.py").write_text("print('ok')\n", encoding="utf-8")
            (client / "tools").symlink_to(external_tools)
            if hasattr(os, "getuid"):
                client.chmod(0o755)
            with self.assertRaisesRegex(ValueError, "tools directory"):
                kritika_ctl.checked_entry(client, CLIENT_BRANCH)

    @unittest.skipUnless(hasattr(os, "getuid"), "POSIX ownership/mode checks only")
    def test_rejects_group_or_world_writable_tools_directory(self):
        for bad_mode in (0o775, 0o777, 0o757):
            with tempfile.TemporaryDirectory() as tmp:
                client = Path(tmp).resolve() / "kritika123"
                _create_valid_client_repo(client)
                (client / "tools").chmod(bad_mode)
                with self.assertRaisesRegex(ValueError, "client tools directory.*writable"):
                    kritika_ctl.checked_entry(client, CLIENT_BRANCH)

    @unittest.skipUnless(hasattr(os, "getuid"), "POSIX ownership/mode checks only")
    def test_rejects_foreign_owned_tools_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            client = Path(tmp).resolve() / "kritika123"
            _create_valid_client_repo(client)
            tools_dir = client / "tools"
            real_lstat = Path.lstat

            def fake_lstat(path_obj):
                meta = real_lstat(path_obj)
                if path_obj == tools_dir:
                    return mock.Mock(st_uid=os.getuid() + 1, st_mode=meta.st_mode)
                return meta

            with mock.patch.object(Path, "lstat", fake_lstat):
                with self.assertRaisesRegex(ValueError, "client tools directory.*owned"):
                    kritika_ctl.checked_entry(client, CLIENT_BRANCH)

    def test_accepts_canonical_trusted_tools_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            client = Path(tmp).resolve() / "kritika123"
            expected_entry = _create_valid_client_repo(client)
            self.assertEqual(kritika_ctl.checked_entry(client, CLIENT_BRANCH), expected_entry)


class SubprocessIsolationTests(unittest.TestCase):
    def test_main_invokes_child_with_isolated_flags_and_sanitized_env(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            entry = base / "kritika123" / "tools" / "kritika_ctl.py"
            captured = {}

            def fake_run(cmd, env=None, check=False):
                captured["cmd"] = cmd
                captured["env"] = env
                captured["check"] = check
                return mock.Mock(returncode=0)

            dirty_env = {
                "PATH": os.environ.get("PATH", ""),
                "PYTHONPATH": "/tmp/evil_pypath",
                "PYTHONSTARTUP": "/tmp/evil_startup.py",
                "PYTHONHOME": "/tmp/evil_home",
                "PYTHONINSPECT": "1",
                "PYTHONUSERBASE": "/tmp/evil_userbase",
                "KEEP_ME": "yes",
            }
            with (
                mock.patch.dict(os.environ, dirty_env, clear=True),
                mock.patch.object(kritika_ctl, "git", return_value=SERVER_BRANCH),
                mock.patch.object(kritika_ctl, "paired_root", return_value=base / "kritika123"),
                mock.patch.object(kritika_ctl, "checked_entry", return_value=entry),
                mock.patch.object(kritika_ctl.subprocess, "run", side_effect=fake_run),
                mock.patch.object(sys, "argv", ["kritika_ctl.py", "lint-all", "--help"]),
            ):
                rc = kritika_ctl.main()

            self.assertEqual(rc, 0)
            self.assertEqual(captured["cmd"], [sys.executable, "-sE", str(entry), "lint-all", "--help"])
            self.assertFalse(captured["check"])
            for stripped in kritika_ctl.ISOLATED_ENV_STRIP:
                self.assertNotIn(stripped, captured["env"])
            self.assertEqual(captured["env"].get("KEEP_ME"), "yes")

    def test_end_to_end_blocks_pythonpath_hijack_and_allows_sibling_import(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            _git_init(server, SERVER_BRANCH)
            evil_dir = base / "evil_pypath"
            evil_dir.mkdir()
            (evil_dir / "sibling_mod.py").write_text("SOURCE = 'hijacked'\n", encoding="utf-8")
            startup_marker = base / "startup_ran.txt"
            evil_startup = base / "evil_startup.py"
            evil_startup.write_text(
                f"from pathlib import Path\nPath({str(startup_marker)!r}).write_text('pwned')\n",
                encoding="utf-8",
            )
            probe_out = base / "probe.json"
            client = base / "kritika123"
            _create_valid_client_repo(client, ctl_body=_make_probe_ctl_body(probe_out))
            (client / "tools" / "sibling_mod.py").write_text("SOURCE = 'trusted'\n", encoding="utf-8")
            server_ctl = _install_server_ctl(server)
            env = {
                k: v
                for k, v in os.environ.items()
                if k not in ("KRITIKA_CLIENT_ROOT", "P18_CLIENT_ROOT")
            }
            env["PYTHONPATH"] = str(evil_dir)
            env["PYTHONSTARTUP"] = str(evil_startup)
            res = subprocess.run(
                [sys.executable, str(server_ctl), "verify-all", "--flag"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertFalse(startup_marker.exists())
            payload = json.loads(probe_out.read_text(encoding="utf-8"))
            self.assertEqual(payload["source"], "trusted")
            self.assertEqual(payload["argv"], ["verify-all", "--flag"])
            self.assertFalse(payload["has_evil_path"])
            self.assertIsNone(payload["pythonpath_env"])
            self.assertIsNone(payload["pythonstartup_env"])

    def test_end_to_end_rejects_default_sibling_symlink(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp).resolve()
            server = base / "kritika_zero"
            _git_init(server, SERVER_BRANCH)
            real_client = base / "real_client"
            _create_valid_client_repo(real_client)
            (base / "kritika123").symlink_to(real_client)
            server_ctl = _install_server_ctl(server)
            env = {
                k: v
                for k, v in os.environ.items()
                if k not in ("KRITIKA_CLIENT_ROOT", "P18_CLIENT_ROOT")
            }
            res = subprocess.run(
                [sys.executable, str(server_ctl), "--help"],
                env=env,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(res.returncode, 1)
            self.assertIn("symlink", res.stderr)


if __name__ == "__main__":
    unittest.main()
