# 【模块职责】验证 Linux 本地部署计划拒绝越权参数与已有目录。
# 【上游入口与下游输出】对真实临时归档、空数据和只读文件验证输入边界；服务实跑另见 system_smoke.py。
# 【线程模型与不变量】只在独立临时目录写合成测试文件，不启动 JVM、不联网、不读取存档。
# 【安全修改指南】端口与数据库必须继续由内部模板固定，不能加透传选项。

import contextlib
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import zipfile

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
import local_service as service


def load_kritika_ctl():
    path = Path(__file__).resolve().parents[2] / "tools" / "kritika_ctl.py"
    spec = importlib.util.spec_from_file_location("kritika_ctl", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def init_fake_client_repo(root, branch, commit=True):
    root.mkdir(mode=0o700)
    root.chmod(0o700)
    subprocess.run(["git", "init", "-b", branch, str(root)], check=True, stdout=subprocess.DEVNULL)
    subprocess.run(
        ["git", "-C", str(root), "remote", "add", "origin", "https://github.com/Glace678/kritika123.git"],
        check=True,
    )
    tools_dir = root / "tools"
    tools_dir.mkdir(mode=0o700)
    entry = tools_dir / "kritika_ctl.py"
    entry.write_text("# test stub\n", encoding="utf-8")
    entry.chmod(0o600)
    if commit:
        env = {**os.environ, "GIT_AUTHOR_NAME": "test", "GIT_AUTHOR_EMAIL": "test@example.com",
               "GIT_COMMITTER_NAME": "test", "GIT_COMMITTER_EMAIL": "test@example.com"}
        subprocess.run(["git", "-C", str(root), "add", "tools/kritika_ctl.py"], check=True)
        subprocess.run(["git", "-C", str(root), "commit", "-m", "init"], check=True,
                       env=env, stdout=subprocess.DEVNULL)
    return entry


class PlanTests(unittest.TestCase):
    def test_unknown_configuration_and_paths_rejected(self):
        for flag in ("--db.path", "--bind", "--ja", "--config", "--jvm"):
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                with self.assertRaises(SystemExit):
                    service.main(["check", flag, "/tmp/fixture"])
        for path in ("game", "/a//b", "/a/../b", "/a/.", "/a:b", "/a/%n", "/a\nb"):
            with self.assertRaises(ValueError):
                service.clean_path(path)

    def test_ports_and_loopback_config(self):
        for values in ((21200, 21200, 21201), (65536, 21200, 21201), (80, 21200, 21201)):
            with self.assertRaises(ValueError):
                service.port_values(values)
        rendered = service.properties((21200, 21201, 21202), Path("/source/package"))
        value = dict(row.split("=", 1) for row in rendered.splitlines())
        self.assertEqual(value["bind.address"], "127.0.0.1")
        self.assertEqual(value["gateway.advertise.host"], "127.0.0.1")
        self.assertEqual(value["db.path"], "state/local.sqlite")
        self.assertEqual(value["resource.root"], "/source/package")
        self.assertEqual(value["frame.mode"], "framed")

    def test_refuses_existing_or_nested_work_directory(self):
        with self.assertRaisesRegex(ValueError, "must be new"):
            service.validate_workspace(Path("/tmp"), Path("/distribution"), Path("/jdk"))
        with self.assertRaisesRegex(ValueError, "independent"):
            service.validate_workspace(Path("/distribution/run"), Path("/distribution"), Path("/jdk"))

    def test_unit_stays_a_template(self):
        args = SimpleNamespace(bundle="/distribution", java_home="/jdk", work_root="/local/work",
                               worldstatus_port=21200, gateway_port=21201, game_port=21202,
                               jar="/fixture/build/server.jar", jar_sha256="a" * 64,
                               seed="/fixture/static-only.db", resources="/fixture/Resource")
        result = service.unit(args)
        self.assertIn("Restart=no", result)
        self.assertIn(" --seed /fixture/static-only.db", result)
        self.assertIn(" --work-root /local/work", result)
        self.assertIn(" --resources /fixture/Resource", result)
        self.assertNotIn("systemctl", result)
        self.assertNotIn("[Install]", result)

    def test_exec_does_not_inherit_jvm_or_control_environment(self):
        files = [Path(name) for name in ("/jdk/bin/java", "/dist", "/artifact/build/server.jar", "/runtime")]
        for mode in ("schema", "serve"):
            argv, environment = service.jvm_plan(mode, *files)
            self.assertEqual(argv.count("org.jfzr.ServerEntry"), 1)
            self.assertEqual(argv[argv.index("-cp") + 1].split(":")[0], "/artifact/build/server.jar")
            self.assertNotIn("/dist/app/server.jar", argv[argv.index("-cp") + 1])
            self.assertEqual("--schema-only" in argv, mode == "schema")
            self.assertEqual(set(environment), {"PATH", "LC_ALL", "HOME", "TMPDIR"})
            self.assertFalse(any("admin" in flag or "control" in flag for flag in argv))

    def test_source_build_jar_fingerprint_and_entrypoint(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            jar = root / "build/server.jar"
            jar.parent.mkdir()
            with zipfile.ZipFile(jar, "x") as archive:
                archive.writestr("META-INF/MANIFEST.MF", "Main-Class: org.jfzr.ServerEntry\n")
                archive.writestr("org/jfzr/Bootstrap.class", b"archive shape only")
            good = hashlib.sha256(jar.read_bytes()).hexdigest()
            service.verify_source_jar(jar, good)
            with self.assertRaisesRegex(ValueError, "mismatch"):
                service.verify_source_jar(jar, "0" * 64)
            with self.assertRaisesRegex(ValueError, "historical"):
                service.verify_source_jar(jar, service.HISTORICAL_JAR)
            moved = root / "app/server.jar"
            moved.parent.mkdir()
            jar.rename(moved)
            with self.assertRaisesRegex(ValueError, "source build"):
                service.verify_source_jar(moved, good)

    def test_catalog_constraints(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            path = root / "static-only.db"
            with self.assertRaisesRegex(ValueError, "static catalog"):
                service.read_seed(root / "jfzr.db")
            with path.open("xb") as handle:
                handle.truncate(service.CATALOG_BYTES)
            path.chmod(0o600)
            with self.assertRaisesRegex(ValueError, "read-only"):
                service.read_seed(path)
            path.chmod(0o400)
            (root / "static-only.db-wal").touch()
            with self.assertRaisesRegex(ValueError, "closed"):
                service.read_seed(path)
        floor = service.CATALOG_BYTES + (512 << 20)
        with self.assertRaisesRegex(ValueError, "space"):
            service.check_capacity(floor - 1)
        service.check_capacity(floor)

    def test_incomplete_resources_are_not_a_schema_seed(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve() / "Resource"
            root.mkdir()
            with self.assertRaisesRegex(ValueError, "independent"):
                service.verify_resources(root, root / "nested")
            with self.assertRaisesRegex(ValueError, "incomplete"):
                service.resource_paths(root)
            for i in range(89):
                (root / str(i)).mkdir()
            for i in range(1392):
                target = root / str(i % 89) / (str(i) + ".xml")
                target.touch(mode=0o400, exist_ok=False)
            self.assertEqual(len(service.resource_paths(root)), 1392)
            with self.assertRaisesRegex(ValueError, "digest"):
                service.verify_resources(root, root.parent / "outside")

    def test_catalog_short_or_corrupted(self):
        expected = b"ABCD"
        digest = hashlib.sha256(expected).hexdigest()
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            source = root / "source"
            for index, content in enumerate((b"ABC", b"ABCDx", b"XYZW")):
                source.write_bytes(content)
                with self.assertRaisesRegex(ValueError, "catalog"):
                    service.write_catalog(source, root / str(index), len(expected), digest)
            source.write_bytes(expected)
            destination = root / "verified"
            service.write_catalog(source, destination, len(expected), digest)
            self.assertEqual(destination.read_bytes(), expected)
            with self.assertRaises(FileExistsError):
                service.write_catalog(source, destination, len(expected), digest)
            self.assertEqual(destination.read_bytes(), expected)

    def test_launch_rolls_back_work_dir_on_seed_failure(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch).resolve()
            work = root / "work-run"
            plan = (
                Path("/jdk/bin/java"), Path("/dist"), Path("/artifact/build/server.jar"),
                work, (21200, 21201, 21202), Path("/fixture/static-only.db"), Path("/fixture/Resource"),
            )
            with mock.patch.object(service, "install_seed", side_effect=OSError("disk full")):
                with self.assertRaisesRegex(OSError, "disk full"):
                    service.launch("serve", plan)
            self.assertFalse(work.exists())

    def test_unit_restart_on_failure_options_and_bounds(self):
        base = dict(bundle="/distribution", java_home="/jdk", work_root="/local/work",
                    worldstatus_port=21200, gateway_port=21201, game_port=21202,
                    jar="/fixture/build/server.jar", jar_sha256="a" * 64,
                    seed="/fixture/static-only.db", resources="/fixture/Resource")
        default_unit = service.unit(SimpleNamespace(**base, restart_on_failure=False))
        self.assertIn("Restart=no", default_unit)
        self.assertNotIn("StartLimitBurst=", default_unit)

        enabled = service.unit(SimpleNamespace(
            **base, restart_on_failure=True, restart_sec=10,
            start_limit_burst=4, start_limit_interval_sec=120,
        ))
        self.assertIn("StartLimitIntervalSec=120", enabled)
        self.assertIn("StartLimitBurst=4", enabled)
        self.assertIn("Restart=on-failure", enabled)
        self.assertIn("RestartSec=10", enabled)

        for bad in ({"restart_sec": 0}, {"restart_sec": 61}, {"start_limit_burst": 0},
                    {"start_limit_burst": 21}, {"start_limit_interval_sec": 29},
                    {"start_limit_interval_sec": 3601}):
            with self.assertRaises(ValueError):
                service.unit(SimpleNamespace(**base, restart_on_failure=True, **bad))

    def test_unit_restart_on_failure_appends_reuse_managed_work_root(self):
        base = dict(bundle="/distribution", java_home="/jdk", work_root="/local/work",
                    worldstatus_port=21200, gateway_port=21201, game_port=21202,
                    jar="/fixture/build/server.jar", jar_sha256="a" * 64,
                    seed="/fixture/static-only.db", resources="/fixture/Resource")
        disabled = service.unit(SimpleNamespace(**base, restart_on_failure=False))
        self.assertNotIn("--reuse-managed-work-root", disabled)
        enabled = service.unit(SimpleNamespace(**base, restart_on_failure=True))
        self.assertIn("Restart=on-failure", enabled)
        self.assertIn(" --reuse-managed-work-root", enabled)

    def test_restart_on_failure_reuses_managed_work_root_across_two_launches(self):
        with tempfile.TemporaryDirectory() as scratch:
            parent = Path(scratch).resolve() / "parent"
            parent.mkdir(mode=0o700)
            parent.chmod(0o700)
            work = parent / "work-run"
            plan_first = (
                Path("/jdk/bin/java"), Path("/dist"), Path("/artifact/build/server.jar"),
                work, (21200, 21201, 21202), Path("/fixture/static-only.db"), Path("/fixture/Resource"),
            )
            plan_second = (
                Path("/jdk/bin/java"), Path("/dist"), Path("/artifact/build/server.jar"),
                work, (21210, 21211, 21212), Path("/fixture/static-only.db"), Path("/fixture/Resource"),
            )
            seeded = []
            exec_calls = []

            def fake_seed(_seed, destination):
                seeded.append(destination)
                destination.write_bytes(b"sqlite-payload")

            self.addCleanup(os.chdir, os.getcwd())
            with mock.patch.object(service, "install_seed", side_effect=fake_seed), \
                    mock.patch.object(service.os, "execve", side_effect=lambda *a: exec_calls.append(a)):
                self.assertFalse(service.validate_workspace(work, Path("/dist"), Path("/jdk"), reuse_managed=True))
                service.launch("serve", plan_first, reuse_managed=True)
                marker = work / service.MANAGED_MARKER
                self.assertEqual(stat.S_IMODE(marker.lstat().st_mode), 0o400)
                self.assertEqual(len(seeded), 1)
                self.assertEqual(len(exec_calls), 1)
                with self.assertRaisesRegex(ValueError, "must be new"):
                    service.validate_workspace(work, Path("/dist"), Path("/jdk"))
                self.assertTrue(service.validate_workspace(work, Path("/dist"), Path("/jdk"), reuse_managed=True))
                service.launch("serve", plan_second, reuse_managed=True)
                self.assertEqual(len(seeded), 1)
                self.assertEqual(len(exec_calls), 2)
                refreshed = (work / "local.properties").read_text(encoding="utf-8")
                self.assertIn("port.game=21212\n", refreshed)

    def test_reuse_managed_rejects_unmanaged_symlink_and_bad_permissions(self):
        with tempfile.TemporaryDirectory() as scratch:
            base = Path(scratch).resolve()
            parent = base / "parent"
            parent.mkdir(mode=0o700)
            parent.chmod(0o700)

            unmanaged = parent / "unmanaged"
            unmanaged.mkdir(mode=0o700)
            with self.assertRaisesRegex(ValueError, "marker missing"):
                service.validate_workspace(unmanaged, Path("/dist"), Path("/jdk"), reuse_managed=True)

            managed = parent / "managed"
            managed.mkdir(mode=0o700)
            marker = managed / service.MANAGED_MARKER
            marker.write_text(service.MARKER_CONTENT, encoding="utf-8")
            marker.chmod(0o400)
            self.assertTrue(service.validate_workspace(managed, Path("/dist"), Path("/jdk"), reuse_managed=True))

            managed.chmod(0o777)
            with self.assertRaisesRegex(ValueError, "private"):
                service.validate_workspace(managed, Path("/dist"), Path("/jdk"), reuse_managed=True)
            managed.chmod(0o700)

            work_link = parent / "work-link"
            work_link.symlink_to(managed)
            with self.assertRaisesRegex(ValueError, "symlink"):
                service.validate_workspace(work_link, Path("/dist"), Path("/jdk"), reuse_managed=True)

            parent_link = base / "parent-link"
            parent_link.symlink_to(parent)
            with self.assertRaisesRegex(ValueError, "symlink"):
                service.validate_workspace(parent_link / "managed", Path("/dist"), Path("/jdk"), reuse_managed=True)

            marker.chmod(0o600)
            with self.assertRaisesRegex(ValueError, "read-only"):
                service.validate_workspace(managed, Path("/dist"), Path("/jdk"), reuse_managed=True)
            marker.write_text("tampered\n", encoding="utf-8")
            marker.chmod(0o400)
            with self.assertRaisesRegex(ValueError, "digest mismatch"):
                service.validate_workspace(managed, Path("/dist"), Path("/jdk"), reuse_managed=True)
            marker.unlink()
            outside = base / "outside-marker"
            outside.write_text(service.MARKER_CONTENT, encoding="utf-8")
            outside.chmod(0o400)
            marker.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, "marker missing"):
                service.validate_workspace(managed, Path("/dist"), Path("/jdk"), reuse_managed=True)

    def test_launch_execve_oserror_rolls_back_new_dir_but_preserves_reused_dir(self):
        with tempfile.TemporaryDirectory() as scratch:
            parent = Path(scratch).resolve() / "parent"
            parent.mkdir(mode=0o700)
            parent.chmod(0o700)
            new_work = parent / "new-run"
            new_plan = (
                Path("/jdk/bin/java"), Path("/dist"), Path("/artifact/build/server.jar"),
                new_work, (21200, 21201, 21202), Path("/fixture/static-only.db"), Path("/fixture/Resource"),
            )

            def fake_seed(_seed, destination):
                destination.write_bytes(b"sqlite-payload")

            with mock.patch.object(service, "install_seed", side_effect=fake_seed), \
                    mock.patch.object(service.os, "execve", side_effect=OSError("exec failed")):
                with self.assertRaisesRegex(OSError, "exec failed"):
                    service.launch("serve", new_plan)
            self.assertFalse(new_work.exists())

            reused_work = parent / "reused-run"
            reused_plan = (
                Path("/jdk/bin/java"), Path("/dist"), Path("/artifact/build/server.jar"),
                reused_work, (21200, 21201, 21202), Path("/fixture/static-only.db"), Path("/fixture/Resource"),
            )
            saved_cwd = os.getcwd()
            try:
                with mock.patch.object(service, "install_seed", side_effect=fake_seed), \
                        mock.patch.object(service.os, "execve", return_value=None):
                    service.launch("serve", reused_plan, reuse_managed=True)
            finally:
                os.chdir(saved_cwd)
            with mock.patch.object(service.os, "execve", side_effect=OSError("exec failed again")):
                with self.assertRaisesRegex(OSError, "exec failed again"):
                    service.launch("serve", reused_plan, reuse_managed=True)
            self.assertTrue(reused_work.exists())
            self.assertTrue((reused_work / "state/local.sqlite").is_file())
            self.assertTrue((reused_work / service.MANAGED_MARKER).is_file())


class KritikaCtlTests(unittest.TestCase):
    def test_git_uses_safe_config_isolation_without_safe_directory_wildcard(self):
        ctl = load_kritika_ctl()
        with mock.patch.object(ctl.subprocess, "check_output", return_value="ok\n") as mocked:
            ctl.git(Path("/tmp/repo"), "branch", "--show-current")
        cmd = mocked.call_args[0][0]
        joined = " ".join(cmd)
        self.assertIn("-c core.fsmonitor=false", joined)
        self.assertIn("-c core.hooksPath=/dev/null", joined)
        self.assertIn("-c protocol.ext.allow=never", joined)
        self.assertNotIn("safe.directory=*", joined)

    def test_checked_entry_rejects_uncommitted_writable_and_nested_dirs(self):
        ctl = load_kritika_ctl()
        branch = "feat/p18-aether-immersion-client"
        with tempfile.TemporaryDirectory() as scratch:
            base = Path(scratch).resolve()
            empty_repo = base / "empty"
            init_fake_client_repo(empty_repo, branch, commit=False)
            with self.assertRaisesRegex(ValueError, "no commits"):
                ctl.checked_entry(empty_repo, branch)

            valid_repo = base / "valid"
            entry = init_fake_client_repo(valid_repo, branch, commit=True)
            self.assertEqual(ctl.checked_entry(valid_repo, branch), entry)

            nested = valid_repo / "sub"
            nested.mkdir(mode=0o700)
            with self.assertRaisesRegex(ValueError, "top-level"):
                ctl.checked_entry(nested, branch)

            valid_repo.chmod(0o770)
            with self.assertRaisesRegex(ValueError, "writable"):
                ctl.checked_entry(valid_repo, branch)
            valid_repo.chmod(0o777)
            with self.assertRaisesRegex(ValueError, "writable"):
                ctl.checked_entry(valid_repo, branch)
            valid_repo.chmod(0o700)

            entry.chmod(0o664)
            with self.assertRaisesRegex(ValueError, "writable"):
                ctl.checked_entry(valid_repo, branch)
            entry.chmod(0o600)

    def test_client_root_override_rejects_symlink_path(self):
        ctl = load_kritika_ctl()
        with tempfile.TemporaryDirectory() as scratch:
            base = Path(scratch).resolve()
            real_dir = base / "real"
            real_dir.mkdir(mode=0o700)
            link_dir = base / "link"
            link_dir.symlink_to(real_dir)
            with mock.patch.dict(os.environ, {"KRITIKA_CLIENT_ROOT": str(link_dir)}, clear=False):
                with self.assertRaisesRegex(ValueError, "symlink"):
                    ctl.paired_root(base / "server")


if __name__ == "__main__":
    unittest.main()
